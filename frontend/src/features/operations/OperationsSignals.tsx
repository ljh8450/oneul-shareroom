import { useEffect, useState } from 'react';

export type Automation = {
  serviceWide: boolean; pending: number; overdue: number; sending: number; unknown: number; failed: number;
};
type Minute = { at: string; requests: number; clientErrors: number; serverErrors: number; totalMillis: number };
export type Traffic = { startedAt: string; minutes: Minute[]; lifetime?: Minute };

const clock = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', hourCycle: 'h23', hour: '2-digit', minute: '2-digit' });
const stamp = (date: string) => clock.format(new Date(date));
const number = (count: number) => count.toLocaleString('ko-KR');

export function useOperationsPulse(active: boolean) {
  const [automatic, setAutomatic] = useState(true);
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    if (!active || !automatic) return;
    const refresh = () => { if (!document.hidden) setRevision(value => value + 1); };
    const timer = window.setInterval(refresh, 30000);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [active, automatic]);
  return { revision, automatic, toggle() {
    if (!automatic) setRevision(value => value + 1);
    setAutomatic(!automatic);
  }};
}

export function RefreshControls({ pulse, reload, busy, label }: {
  pulse: ReturnType<typeof useOperationsPulse>; reload: () => void; busy: boolean; label: string;
}) {
  return <div className="ops-refresh">
    <button type="button" aria-pressed={pulse.automatic} onClick={pulse.toggle}>
      <span aria-hidden="true" />{pulse.automatic ? '30초 자동 갱신' : '자동 갱신 꺼짐'}
    </button>
    <button type="button" aria-label={label} onClick={reload} disabled={busy}>
      <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
        <path d="M20 11a8 8 0 1 0-2 7M20 4v7h-7" strokeLinejoin="round" strokeLinecap="round"/>
      </svg>새로고침
    </button>
  </div>;
}

export function AutomationSummary({ stats, permitted, open }: {
  stats: Automation; permitted: boolean; open: (filter: string) => void;
}) {
  return <section className="team-card ops-block" aria-label="발송 자동화">
    <div className="ops-heading">
      <h3>발송 자동화</h3><span>{stats.serviceWide ? '서비스 전체' : '담당 팀'}</span>
    </div>
    <dl className="ops-totals">
      {([['발송 대기',stats.pending],['발송 중',stats.sending],['응답 미확인',stats.unknown],['발송 실패',stats.failed]] as const)
        .map(([name,count],i) => <div key={name} className={i>=2 && count>0 ? 'ops-warn' : ''}>
          <dt>{name}</dt><dd>{number(count)}<small>건</small></dd>
        </div>)}
    </dl>
    <div className="ops-foot">
      <span>{stats.overdue ? '예약 시각이 지난 대기 ' + number(stats.overdue) + '건' : '예약 시각을 넘긴 대기가 없어요.'}</span>
      {permitted && <div className="ops-links">
        <button type="button" onClick={() => open('FAILED')}>담당 팀 실패 보기</button>
        <button type="button" onClick={() => open('WAITING_LEADER')}>팀장 확인 대기</button>
      </div>}
    </div>
    {!permitted && <p className="team-meta">작업별 이력과 재시도는 담당 팀 운영자에게만 표시됩니다.</p>}
  </section>;
}

export function TrafficChart({ report }: { report: Traffic }) {
  const [range, setRange] = useState(15);
  const all = range === 0;
  const rows = all ? report.lifetime ? [report.lifetime] : [] : report.minutes.slice(-range);
  const total = (key: keyof Omit<Minute,'at'>) => rows.reduce((sum, r) => sum + r[key], 0);
  const requests = total('requests');
  const peak = Math.max(1,...rows.map(r => r.requests));
  const values = [
    ['요청', number(requests), '건'], ['평균 응답', requests ? number(Math.round(total('totalMillis') / requests)) : '—', requests ? 'ms' : ''],
    ['4xx', number(total('clientErrors')), '건'], ['5xx', number(total('serverErrors')), '건'],
  ];
  return <section className="team-card ops-block" aria-label="API 트래픽">
    <div className="ops-heading">
      <h3>API 트래픽</h3>
      <div className="ops-range" role="group" aria-label="집계 기간">
        {[15,60,0].map(n => <button type="button" key={n} aria-pressed={range===n}
          onClick={() => setRange(n)}>{n ? n+'분' : '전체 기간'}</button>)}
      </div>
    </div>
    <dl className="ops-totals">
      {values.map(([label,value,unit],i) => <div className={i===3 && total('serverErrors') ? 'ops-warn' : ''} key={label}>
        <dt>{label}</dt><dd>{value}<small>{unit}</small></dd>
      </div>)}
    </dl>
    {all ? <p className="team-meta">{report.lifetime
      ? '서울 기준 ' + new Date(report.lifetime.at).toLocaleString('ko-KR',{timeZone:'Asia/Seoul'}) + '부터 누적했어요. 운영 API와 실시간 연결은 제외해요. 비정상 종료 시 마지막 저장 이후 약 10초의 요청이 빠질 수 있어요.'
      : '누적 집계를 아직 불러올 수 없어요.'}</p> : <>
    {requests && rows.length ? <>
      <div className="ops-chart-labels"><span>분당 요청 · 최대 {number(peak)}건</span><span>하단 주황색은 5xx</span></div>
      <div className="ops-bars" aria-hidden="true">
        {rows.map(r => <div key={r.at} title={stamp(r.at)+' · 요청 '+r.requests+'건 · 5xx '+r.serverErrors+'건'}>
          <i style={{ height: (100*r.requests/peak)+'%' }} />
          <b style={{ height: (100*r.serverErrors/peak)+'%' }} />
        </div>)}
      </div>
      <div className="ops-chart-labels"><span>{stamp(rows[0].at)}</span><span>{stamp(rows[rows.length-1].at)} 서울</span></div>
    </> : <p className="ops-no-data">이 시간대에 완료된 API 요청이 없어요.</p>}
    <p className="team-meta">현재 서버에서 {stamp(report.startedAt)}부터 1분 단위로 집계합니다. {requests > 0 && '마지막 막대는 집계 중입니다.'}{' '}
      운영 API와 실시간 연결은 제외하며 서버가 재시작되면 초기화됩니다.</p>
    {!!rows.length && <details><summary>분별 요청과 오류 보기</summary>
      <div className="ops-table"><table><thead><tr><th>서울</th><th>요청</th><th>4xx</th><th>5xx</th><th>평균(ms)</th></tr></thead>
        <tbody>{rows.slice().reverse().map(r=><tr key={r.at}><th scope="row">{stamp(r.at)}</th><td>{number(r.requests)}</td>
          <td>{r.clientErrors}</td><td>{r.serverErrors}</td><td>{r.requests ? Math.round(r.totalMillis/r.requests) : '—'}</td></tr>)}</tbody>
      </table></div>
    </details>}
    </>}
  </section>;
}
