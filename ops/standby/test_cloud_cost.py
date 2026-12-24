"""Repeat metered small changes under a virtual minute clock. No network or wall-clock claims."""
BASE, EXTRA, NORMAL, AI = 16384, 98304, 262144, 1048576
DAILY = 32 * 1024**2


def simulate(small, large, *, groups=13, jobs=0, burst=10, legacy=False):
    # A changed minute replaces a normal pulse. Round out the day with quiet ticks.
    # Each block normally contains ten concentrated changes following 85 quiet ticks.
    # Job minutes replace the first quiet minute of distinct blocks.
    changed = {112*i + 85 + j for i in range(groups) for j in range(burst)}
    ai = {112*i for i in range(jobs)}
    if changed & ai or max(changed | ai) >= 1440:
        raise AssertionError('schedule')
    requested = BASE * 1440 + len(changed)*(small-BASE) + len(ai)*(large-BASE)
    balance, committed, held, last, longest = DAILY, 0, False, -1, 0
    for minute in range(1440):
        cap = AI if minute in ai else NORMAL if minute in changed else 0
        cost = large if minute in ai else small if cap else BASE
        assert BASE <= cost <= BASE + (EXTRA + cap if cap else 0)
        if not held and balance >= BASE:
            if cap and balance < BASE + EXTRA + cap:
                balance -= BASE
                if not legacy and balance >= EXTRA:
                    balance -= EXTRA
                held = True
            else:
                balance -= cost
                committed += 1
                longest = max(longest, minute-last)
                last = minute
        assert balance >= 0
    # Include the interval to the following window's first successful tick.
    return dict(requested=requested, committed=committed, left=balance,
                toNextWindowSeconds=max(longest, 1440-last)*60, small=len(changed), ai=len(ai))


def exercise(meter, small_copy_bytes):
    def require(ok):
        if not ok:
            raise AssertionError('cloud budget')
    by_run = {row['run']: row for row in meter}
    require(len(by_run)==6 and all(row['chargedBytes'] >= row['totalBytes'] for row in meter))
    small, large = by_run[3]['chargedBytes'], by_run[4]['chargedBytes']
    require(by_run[2]['chargedBytes']==BASE and BASE < small < BASE + EXTRA)
    require(by_run[6]['chargedBytes'] < BASE + EXTRA)
    require(large > BASE+EXTRA+448*1024 and large <= BASE+EXTRA+AI)
    # The previous implementation charged all 96 KiB, plus this fixture's exact COPY bytes.
    before = simulate(BASE+EXTRA+small_copy_bytes,large,legacy=True)
    after = simulate(small,large)
    skew = simulate(small,large,jobs=3)
    extreme = simulate(small,large,groups=12,jobs=12,burst=20)
    require(before['requested']>DAILY and before['committed']<1440)
    require(after['left']>=AI+EXTRA and after['committed']==skew['committed']==1440)
    require(extreme['committed']<1440 and extreme['toNextWindowSeconds']>300)
    return dict(before=before, after=after, mixed=skew, overload=extreme)
