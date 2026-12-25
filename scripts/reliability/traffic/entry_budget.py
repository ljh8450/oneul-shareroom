"""Replay #284 local measurements against #308. No provider, credentials or application logs required."""
from copy import deepcopy
import json
from math import ceil
from pathlib import Path
import runpy
from statistics import median

ROOT = Path(__file__).resolve().parent
model = runpy.run_path(str(ROOT / 'focus_budget.py'))
DAYS, LIMIT, DAILY = (model[key] for key in ('DAYS', 'LIMIT', 'DAILY'))
PATHS = {'/api/me', '/api/today/panels?date=DATE'}
GROUPS = [(10, 0), (30, 0), (50, 0), (100, 0), (100, 1000), (100, 5000)]


def panel_summary(runs):
    if len(runs) != 2:
        raise ValueError('Expected two separate desktop runs')
    expected = sorted([(n, ms, i) for n, ms in GROUPS for i in (1, 2, 3)] + [(100, 0, 0)])
    for run in runs:
        if run['check'] != [dict(samples=1270, viewers=100, referenceRequests=8, errors=0, dates=1)]:
            raise ValueError('Unverified panels')
        if sorted((r['people'], r['spread'], r['round']) for r in run['panels']
                  if r['variant'] == 'panels' and r['requests'] == 2*r['people'] and not r['errors']
                  and set(r['paths95us']) == PATHS and min(*r['paths95us'].values(), r['journey95us'],
                                                           r['toDb'], r['fromDb'], r['body'], r['fields']) > 0
                  ) != expected or len(run['panels']) != len(expected):
            raise ValueError('Invalid desktop cohort')
    out = {}
    for n, ms in GROUPS + [(100, -1)]:
        rows = [r for run in runs for r in run['panels']
                if r['people'] == n and (r['spread'] if r['round'] else -1) == ms]
        api = [max(r['paths95us'].values()) for r in rows]
        whole = [r['journey95us'] for r in rows]
        out[f'{n}/{ms}'] = dict(api=api, journey=whole, apiMedian=median(api), journeyMedian=median(whole),
                                apiPass=sum(us <= 300000 for us in api),
                                journeyPass=sum(us <= 300000 for us in whole),
                                calls=median(r['db']['calls'] for r in rows),
                                bytes=[median(r['toDb']+r['fields']+r['body'] for r in rows),
                                       median(r['fromDb'] for r in rows)])
    return out


def evaluate(sample):
    original = json.loads((ROOT / 'focus-sample.json').read_text(encoding='utf-8'))
    previous = model['assess'](original)
    result = {}
    for key in ('control', 'candidate'):
        runs = sample[key]
        summary = panel_summary(runs)
        combined, = [r for r in runs if 'live' in r]
        admissions = combined['admission']
        if sorted(a['count'] for a in admissions) != [10, 30, 50, 100]:
            raise ValueError('Incomplete admissions')
        updated = deepcopy(original)
        updated['live']['after'] = combined['live']
        updated['fallback'].update(same=combined['same'], changed=combined['changed'])
        updated['panels'] = [r for r in combined['panels'] if r['round'] and r['people'] == 100]
        updated['panelCheck'] = combined['check']
        fresh = model['assess'](updated)
        result[key] = dict(desktop=summary, admission=admissions, chat=fresh['chat']['after'],
                           liveEntry=next(r['api95us'] for r in combined['live'] if r['phase'] == 'entry'),
                           model=fresh['cases'][8]['monthly'], checks=2*1270)
    # Reprice the identical 31-day workload. Do not claim new savings from a
    # noisy rerun of the control, or subtract desktop traffic already in the model.
    a, b = result['control'], result['candidate']
    allowance = []
    for i in range(2):
        desktop = max(0, b['desktop']['100/0']['bytes'][i] - a['desktop']['100/0']['bytes'][i])
        allowance.append(ceil(max(0, b['model'][i]-a['model'][i],
                                  b['model'][i]-previous['cases'][8]['monthly'][i]) + DAYS*desktop))

    def estimate(case):
        total = [x+y for x, y in zip(case['monthly'], allowance)]
        return dict(monthly=total, dailyMean=[ceil(x/DAYS) for x in total],
                    remaining=[LIMIT-x for x in total],
                    monthOK=max(total) <= LIMIT, dailyMeanOK=max(total) <= DAILY*DAYS)

    result['budget'] = dict(original=previous['cases'][8]['monthly'], added=allowance,
                            standard=estimate(previous['cases'][8]), gzip=estimate(previous['cases'][2]),
                            pc90=estimate(previous['stress']['pc90']),
                            noIdle=estimate(previous['stress']['noIdleCredit']))
    return result


if __name__ == '__main__':
    print(json.dumps(evaluate(json.loads((ROOT / 'entry-sample.json').read_text(encoding='utf-8'))),
                     indent=2))
