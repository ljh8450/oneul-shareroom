"""Validate the synthetic evidence. Never echo application logs or exception bodies."""
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET


def require(condition, reason):
    if not condition:
        raise SystemExit(reason)


def exact(record, fields):
    return all(type(record.get(k)) is type(v) and record[k] == v for k, v in fields.items())


def evidence(lines, prefix, count):
    records = [json.loads(line.removeprefix(prefix + ' ')) for line in lines if line.startswith(prefix + ' ')]
    require(len(records) == count, 'Missing or duplicated ' + prefix)
    return records


def publish(prefix, row):
    print(prefix, json.dumps(row, separators=(',', ':')))


# Internal objectives agreed before the scored rehearsal. These do not establish a production SLO.
RTO_US = 30 * 60 * 1_000_000
RPO_US = 5 * 60 * 1_000_000


def objective(t):
    # The last retained transaction committed between request start and its 201 response.
    low = t['outage'] - t['keptAck']
    high = t['outage'] - t['keptStart']
    write = t['newAck'] - t['detected']
    read = t['readBack'] - t['detected']
    require(0 <= low <= high and 0 <= write <= read, 'Inconsistent recovery times')
    return dict(scope='synthetic-markers', production='unassessed', targetWriteUs=RTO_US,
                targetLossUs=RPO_US, writeUs=write, readBackUs=read, lowUs=low, highUs=high,
                writeWithin=write <= RTO_US, readWithin=read <= RTO_US,
                window='outside' if low > RPO_US else 'within' if high <= RPO_US else 'uncertain')


def cohort(lines, blocks):
    # These workload fingerprints come from the two reference restores with seed 20261221.
    profile = {1: ('restore-daily', 90, '04d05f529c6d550ab5b291e839a48319'),
               10: ('restore-aged', 365, '016706f680133f61c1c36b55d15f0f02')}
    mode, days, fingerprint = profile[blocks]
    expected = (f'COHORT seed=20261221 mode={mode} days={days} fingerprint={fingerprint} '
                'smallRollback=eccce32e62d07a5a0840e0c74fd7a853')
    require([line for line in lines if line.startswith('COHORT ')] == [expected], 'Unexpected restore cohort')
    return expected


def restore(lines, blocks):
    print(cohort(lines, blocks))
    [row] = evidence(lines, 'RECOVERY_BOUNDARY', 1)
    fixed = dict(schema=1, blocks=blocks, days=90 if blocks == 1 else 365, storage='separate-container',
                 detector='jdbc-55000', targets='unassessed', confirmed=2, retained=1, missing=1, freshRows=1,
                 session=401, revoked=404, authenticated=200, retainedRead=200, replay=200, newWrite=201,
                 readBack=200, acceptedStillPending=0)
    require(exact(row, fixed), 'Restore invariants')
    steps = ('keptStart keptAck dumpStart dumpReady lostStart lostAck outage detected dbReady ledgerReady '
             'authenticated newAck readBack').split()
    ticks = [row['elapsedUs'][s] for s in steps]
    require(all(type(t) is int for t in ticks) and ticks == sorted(ticks) and ticks[0] == 0 and ticks[-1] > 0,
            'Invalid monotonic times')
    require(all(re.fullmatch(r'\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z', row['utc'][s])
                for s in steps), 'Missing UTC observation')
    publish('RECOVERY_BOUNDARY', {**fixed, **{key: {s: row[key][s] for s in steps} for key in ['elapsedUs', 'utc']}})
    result = objective(row['elapsedUs'])
    publish('RECOVERY_OBJECTIVE', result)
    require(result['writeWithin'] and result['readWithin'] and result['window'] == 'within',
            'Synthetic marker interval exceeds or crosses an internal objective')


def calls(lines, browser):
    checks = evidence(lines, 'CALL_LEASE', 3)
    for delta in [-1, 0, 1]:
        expected = dict(elapsedUs=20_000_000 + delta, active=delta < 0, sameKeyReused=delta < 0,
                        oldSignalRejected=True, oldGrantRejected=True, leaveIsolated=True)
        require(any(exact(item, expected) for item in checks), 'Lease expiry mismatch')
        publish('CALL_LEASE', expected)
    [sample] = evidence(browser, 'CALL_RECOVERY', 1)
    fixed = dict(tabs=2, sessions=2, screenWinners=1, oldSync=404, oldSignal=404, offlineRejoined=True,
                 revokedJoin=404, revokedSignal=404, newMembership=True, oldScreenReleased=True)
    require(exact(sample, fixed), 'Browser recovery mismatch')
    for key in ['replacementMs', 'offlineStopMs', 'revokeStopMs', 'observerRemovedMs']:
        require(type(sample[key]) is int and sample[key] >= 0, 'Browser timing missing')
        fixed[key] = sample[key]
    publish('CALL_RECOVERY', fixed)


def check_completed(drill, passed):
    if drill != 'calls':
        require(len(passed) == 1, 'Wrong number of completed JUnit tests')
        return
    lease = 'com.oneul.shareroom.meeting.live.application.MeetingMediaLeaseBoundaryTest'
    login = 'com.oneul.shareroom.auth.OidcSessionIntegrationTest'
    expected = {
        (lease, 'beforeTwentySeconds()'),
        (lease, 'exactlyTwentySeconds()'),
        (lease, 'afterTwentySeconds()'),
        (lease, 'threePublishersKeepIndependentScreenSlotsAcrossExpiryAndHandoff()'),
        (login, 'runsTeamAcceptanceInChromeWithMockOidcAndPostgres()'),
    }
    require(len(passed) == len(expected) and set(passed) == expected,
            'Expected the three lease boundaries, screen handoff and Chrome recovery exactly once')


def main(drill, path):
    browser = path.read_text(encoding='utf8').splitlines() if drill == 'calls' and path.is_file() else []
    for line in browser:
        if re.fullmatch(r'CALL_FAILED \{"step":"[a-z]{1,20}"\}', line):
            print(line)
    lines = []
    passed = []
    for file in Path('backend/build/test-results/test').glob('TEST-*.xml'):
        suite = ET.parse(file).getroot()
        for case in suite.iter('testcase'):
            for failure in list(case.findall('failure')) + list(case.findall('error')):
                for hit in re.findall(r'(?:\w+Test|IsolatedRecovery|RecoveryTimeline)\.java:\d+', failure.text or '')[:3]:
                    print('Failed assertion near', hit)
                for state in re.findall(r'SQL State\s*:\s*([A-Z0-9]{5})\b', failure.text or '')[:1]:
                    print('SQLSTATE', state)
                raise SystemExit('JUnit did not complete')
            if case.find('skipped') is None:
                passed.append((case.get('classname'), case.get('name')))
        lines.extend((suite.findtext('system-out') or '').splitlines())
    check_completed(drill, passed)
    if drill == 'calls':
        calls(lines, browser)
    elif drill == 'usage':
        marker = 'USAGE_WINDOW days=7 bins=28 empty=24 unknown=1 readOnly=true'
        require(lines.count(marker) == 1, 'Missing usage window')
        print(marker)
    else:
        restore(lines, {'restore-daily': 1, 'restore-aged': 10}[drill])


if __name__ == '__main__':
    main(sys.argv[1], Path(sys.argv[2]))
