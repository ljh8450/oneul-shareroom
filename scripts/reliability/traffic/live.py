"""Offline, no credentials. Decimal GB. Logs in, counters and scenarios out."""
import gzip
import hashlib
import json
from pathlib import Path
import re
from statistics import median
import sys

FIELDS = ('http','messages','toDb','fromDb','body','responseFields','ws',
          'api95us','save95us','delivery95us','delivery99us')
BUSY = {'busy','spread'}
PHASES = {'friends','stages','badge','history','empty','busy'}
DAYS=31
SUPABASE_BASE = 590_000_000+DAYS*(1440*3467+720*35842+1525409+12*1038075)
RENDER_BASE = 938_778_500


def parse(filename,live):
    data=Path(filename).read_bytes()
    log=data.decode('utf8')
    assert 'BUILD SUCCESSFUL' in log and 'BUILD FAILED' not in log
    rows=[json.loads(line.strip()[4:]) for line in log.splitlines() if line.strip().startswith('DAU ')]
    expected={(n,p,r) for n in (10,30,50,100) for p in PHASES for r in range(1,4)}
    expected.update((n,'entry',0) for n in (10,30,50,100))
    expected.update([(100,'spread',1),(100,'renew',1)])
    if live:
        expected.add((100,'rejoin',1))
        expected.update((100,p,r) for p in ('timedFriends','timedBadge','timedStages') for r in (1,2,3))
    for row in rows:
        assert set(row)=={'count','phase','run',*FIELDS}
        p,n=row['phase'],row['count']
        expected.remove((n,p,row['run']))
        assert all(type(row[k]) is int and row[k]>=0 for k in FIELDS)
        assert min(row['fromDb'],row['toDb'],row['api95us'])>0
        factor=(6 if live else 36) if p in BUSY else (6 if live else 4) if p=='entry' else 1
        assert row['http']==n*factor
        assert row['messages']==n*(4 if p in BUSY else 0)
        if p in BUSY:
            assert row['delivery99us']>=row['delivery95us']>0 and row['save95us']>0
            assert bool(row['ws'])==live
    assert not expected
    result=dict(sha256=hashlib.sha256(data).hexdigest(),samples=rows)
    if live:
        result['dayGrowth']=int(re.search(r'GROWTH (\d+)',log)[1])
        result['fullCopyMin']=int(re.search(r'FALLBACK (\d+)',log)[1])
        assert result['fullCopyMin']==4097*172 and result['dayGrowth']>0
    return result


def summarize(rows,n):
    return {p:{f:median(r[f] for r in rows if r['count']==n and r['phase']==p) for f in FIELDS}
            for p in sorted({r['phase'] for r in rows if r['count']==n})}


def poll(seconds,first,ceiling):
    count=0
    while seconds>0:
        count+=1
        seconds-=first
        first=min(first*2,ceiling)
    return count


def month(m,live,assets,today,chat,bursts,push=False):
    # All byte samples represent 100 clients. Fixed overhead from issue #280 is held constant.
    weights=dict(entry=1,busy=bursts,badge=poll(10800,60,300 if live else 180),
                 friends=poll(10800-today,12,300 if live else 60),stages=poll(today,10,120 if live else 60))
    if live:
        # Charge the shortest possible interval in the one-second timer window.
        for name,seconds,delay,ceiling in [('badge',10800,60,300),('friends',10800-today,12,300),
                                            ('stages',today,10,120)]:
            weights[name]=0
            while seconds>0:
                weights[name]+=1
                seconds-=delay-1
                delay=min(delay*2,ceiling)
    if push:
        weights['badge']+=4*bursts
    if live:
        # Charge all scheduled refreshes, even on active days when timers might restart.
        weights.update(history=chat//900,empty=chat//300-chat//900,
                       renew=11,rejoin=chat//3600)
    else:
        # Baseline floor: ignore post-burst extra fast polls, apply the observed three-hour quiet mix.
        ratio=(chat-bursts*20)/10800
        weights.update(history=150*ratio,empty=303*ratio)
    totals={k:round(sum(m[p][k]*w for p,w in weights.items())) for k in FIELDS[:7]}
    # Conservative allowances for WS response headers/frames/pulses and reloading serialized
    # session attributes on eight 20-minute cache renewals. Not metered network bytes.
    renewals=8*100 if live else 0
    sockets=(100*(1+weights['rejoin'])*1024 + 100*(chat//45+1)*8 + totals['messages']*2*8) if live else 0
    web=RENDER_BASE+DAYS*(100*assets+sum(totals[k] for k in ('body','responseFields','toDb','ws'))+sockets+renewals*1024)
    db=SUPABASE_BASE+DAYS*(totals['fromDb']+renewals*10240)
    return dict(weights=weights,daily=totals,render=web,supabase=db,
                remainingToTarget=dict(render=4_500_000_000-web,supabase=4_500_000_000-db))


def assess(runs):
    out={}
    for variant in ('before','after'):
        run=runs[variant]
        summary={str(n):summarize(run['samples'],n) for n in (10,30,50,100)}
        assets=sum(x['gzip'] for x in run['assets'].values())
        scenarios={name:month(summary['100'],variant=='after',assets,*args) for name,args in
                   [('mixed',(7200,1800,3)),('focus',(0,10800,36)),('pushReads',(0,10800,36,True))]}
        out[variant]=dict(summary=summary,monthly=scenarios)
    for n in ('10','30','50','100'):
        a,b=[out[v]['summary'][n]['busy'] for v in ('before','after')]
        assert all(b[f]<a[f] for f in ('http','toDb','fromDb'))
    monthly=out['after']['monthly']['focus']
    # These are stresses, not guaranteed to run. Never discount traffic just because a backup
    # would have failed, and never assume that pg_dump transfer is the stored file size.
    lower=(108+40+172)*14400
    out['sensitivity']=dict(minDailyCopyFields=lower,fullDailyArchiveFields=lower*sum(range(1,32)),
        fullArchivePlusFocus=monthly['supabase']+lower*sum(range(1,32)),
        files100KiBPerDayPerPerson=100*102400*31,
        dbGrowth31Days=runs['after']['dayGrowth']*31,
        messageTextBytes=14400*40*31)
    return out


def assets(folder):
    items={}
    for f in Path(folder).glob('*'):
        if f.suffix not in ('.js','.css'): continue
        blob=f.read_bytes()
        items[f.name]=dict(sha256=hashlib.sha256(blob).hexdigest(),gzip=len(gzip.compress(blob,compresslevel=6,mtime=0)))
    assert len(items)>=2
    return items


if __name__=='__main__':
    if len(sys.argv)==2:
        doc=json.loads(Path(sys.argv[1]).read_text(encoding='utf8'))
        assert doc['result']==assess(doc['runs'])
        print('Verified offline projections')
    else:
        before,after,old,new=sys.argv[1:]
        runs={'before':dict(**parse(before,False),assets=assets(old)),
              'after':dict(**parse(after,True),assets=assets(new))}
        print(json.dumps(dict(runs=runs,result=assess(runs)),ensure_ascii=True,indent=2))
