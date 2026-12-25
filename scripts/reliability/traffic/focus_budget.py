"""Offline comparison for #307. Only synthetic counters. A lower bound on exclusions, not an invoice."""
import json
import math
from pathlib import Path
from statistics import median
import sys

DAYS = 31
LIMIT = 4_500_000_000
DAILY = 145_000_000
# 100-person batches per day per live.py month(...,True,0,0,10800,36)
LIVE = dict(entry=1, busy=36, badge=38, friends=40, history=12, empty=24, renew=11, rejoin=3)
# Extra checks only. The regular badge, socket and SSE allowances stay separate.
EXTRA = dict(badge=(400,36), consent=(500,30))


def batch(rows, phase, side, n, endpoint=False):
    filtered = [r for r in rows if r['phase']==phase]
    expected = [1,2,3] if n==3 else [0] if phase=='entry' else [1]
    if sorted(r['run'] for r in filtered) != expected:
        raise ValueError('Incomplete or duplicate samples for '+phase)
    values = []
    for r in filtered:
        if endpoint:
            if r['requests']!=EXTRA[phase][0]:
                raise ValueError('Fallback volume changed')
            web = r['body'] + r['fields'] + r['toDb']
        else:
            if (r['count']!=100 or r['http']!=(600 if phase in ('busy','entry') else 100)
                    or r['messages']!=(400 if phase=='busy' else 0)):
                raise ValueError('Chat volume changed')
            web = r['toDb'] + r['body'] + r['responseFields'] + r['ws']
        if min(r['toDb'],r['fromDb'])<=0:
            raise ValueError('Invalid counters')
        values.append((web,r['fromDb'])[side])
    return median(values)


def assess(s):
    if (s['profile'] != [5339310704,5251019620] or s['v4'] != 471211005
            or s['profileAssets']!=317717 or s['beforeAssets']!=318503
            or not 0<s['brotli']<s['gzip'] or not __debug__):
        raise ValueError('Check the baseline, V4 transfer and static asset inputs')
    if not all(len(s['fallback'][k])==6 and all(
            r['upgraded']==(k!='before') and (r['body']==0)==(k=='same')
            for r in s['fallback'][k]) for k in ('before','changed','same')):
        raise ValueError('Do not mix 200 and 204 samples')
    if s['panelCheck']!=[dict(samples=1270,viewers=100,referenceRequests=8,errors=0,dates=1)]:
        raise ValueError('Panel cross-check failed')
    if sorted((r['spread'],r['round']) for r in s['panels'] if r['errors']==0 and
              r['requests']==200 and r['people']==100)!=[(n,i) for n in (0,1000,5000) for i in (1,2,3)]:
        raise ValueError('Panel samples missing')
    before = [s['profile'][0]+3100*(s['beforeAssets']-s['profileAssets']),s['profile'][1]]
    result = dict(synthetic=True,productionValidated=False,days=DAYS,
                  priorProfile=s['profile'],before=before,credit={},cases=[])
    for side, key in enumerate(('sent','received')):
        def rate(variant):
            r = s['idle'][variant]
            if not 89000 <= r['elapsedMs'] <= 92000 or r[key]<=0:
                raise ValueError('Expected a 90s TLS run')
            return r[key]/r['elapsedMs']
        credit = dict(idle=math.floor(21*3600000*DAYS*(rate('before')-rate('after'))))
        for phase, times in LIVE.items():
            n = 1 if phase in ('entry','renew','rejoin') else 3
            old,new = [batch(s['live'][k],phase,side,n) for k in ('before','after')]
            # Single shots may add cost but earn no saving.
            credit[phase] = times*DAYS*(min(0,old-new) if n==1 else old-new)
        for phase, (_, times) in EXTRA.items():
            old = batch(s['fallback']['before'],phase,side,3,True)
            for variant in ('same','changed'):
                new = batch(s['fallback'][variant],phase,side,3,True)
                credit[phase+'_'+variant] = (old-new)*times*DAYS
        result['credit'][('render','supabase')[side]] = credit

    def estimate(br, changed, edits=36, idle=21, cached=0):
        totals = []
        for side, c in enumerate(result['credit'].values()):
            cost = before[side]-sum(c[p] for p in LIVE)-math.floor(c['idle']*idle/21)
            for p in EXTRA:
                cost -= ((100-changed)*c[p+'_same'] + changed*c[p+'_changed'])//100
            if side==0:
                assets = br*s['brotli'] + (100-br)*s['gzip']
                cost += math.ceil(DAYS*(100-cached)*assets/100)-3100*s['beforeAssets']
            else:
                cost += DAYS*(edits-36)*(167021-14861)
            totals.append(cost)
        return dict(br=br,changed=changed,pcEdits=edits,idleHours=idle,assetCache=cached,
                    monthly=totals,daily=[math.ceil(x/DAYS) for x in totals],
                    remaining=[LIMIT-x for x in totals],withinMonth=max(totals)<=LIMIT,
                    withinDayMean=max(totals)<=DAILY*DAYS)
    result['cases'] = [estimate(br,pct) for br in (0,50,80,100) for pct in (0,50,100)]
    result['stress'] = dict(pc90=estimate(80,100,90),noIdleCredit=estimate(80,100,idle=0),
                            gzipCache20=estimate(0,100,cached=20))
    result['minBrPctAll200'] = next((b for b in range(101) if estimate(b,100)['withinMonth']),None)
    result['entry'] = {str(delay):[max(x['paths95us'].values()) for x in s['panels']
                                 if x['spread']==delay] for delay in (0,1000,5000)}
    result['chat'] = {k:{f:[r[f] for r in v if r['phase']=='busy']
                    for f in ('api95us','save95us','delivery95us','delivery99us')}
                    for k,v in s['live'].items()}
    return result


if __name__=='__main__':
    data=json.loads(Path(sys.argv[1]).read_text(encoding='utf-8-sig'))
    print(json.dumps(assess(data),indent=2))
