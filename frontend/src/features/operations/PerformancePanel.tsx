import { useCallback, useState } from 'react';
import { withTimeout } from '../../shared/api/session';
import { readTeamJson, TeamApiError } from '../../shared/api/http';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';
import './performance.css';

type ReturnRow = { offsetDays: number; firstSignup: string; lastSignup: string; eligible: number; retained: number };
type Acquisition = { channel: string; visitors: number; sessions: number; signups: number; retention: ReturnRow[] };
type Report = {
  viewerId: string; asOf: string; startedAt: string; lastFailure: string | null;
  accountSignups: number; dau: number; wau: number; mau: number; repeatWeekly: number;
  conversion: { startedAt: string; sessions: number; signups: number };
  retention: ReturnRow[];
  channelStartedAt: string;
  acquisitions: Acquisition[];
  days: { date: string; active: number; entries: number }[];
  sources: { channel: string; entries: number }[];
};
const labels: Record<string,string> = {
  GOOGLE: 'Google', NAVER: '네이버', BING: 'Bing', CHATGPT: 'ChatGPT', GEMINI: 'Gemini',
  PERPLEXITY: 'Perplexity', COPILOT: 'Copilot', CLAUDE: 'Claude', GITHUB: 'GitHub',
  DISCORD: '디스코드', SOCIAL: '소셜 미디어', INVITE: '팀 초대', ANDROID: 'Android', GUIDE: '서비스 소개',
  OTHER: '기타 외부 사이트', DIRECT: '직접 방문 · 미상',
};
const count = (n: number) => n.toLocaleString('ko-KR');
const stamp = (s: string) => new Date(s).toLocaleString('ko-KR', {
  timeZone: 'Asia/Seoul', month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit',
});
const percent = (n: number, total: number) => total ? (100 * n / total).toFixed(1) + '%' : '—';

function ChannelPerformance({ data, all }: { data: Report; all: boolean }) {
  return <section className="perf-acquisition" aria-labelledby="channel-heading">
    <h3 id="channel-heading">유입 경로별 성과</h3>
    <p className="team-meta">{stamp(data.channelStartedAt)}부터 수집 · {all ? '가입과 진입은 전체 기간, 고유 방문자는 식별자 보관 기간인 최근 30일만 표시해요.' : '선택 기간의 고유 방문자와 신규 가입을 비교해요. D1·D7·D30은 어제까지 최근 4주 기준이에요.'}</p>
    {data.acquisitions.length === 0 ? <p className="team-meta">아직 집계된 경로별 성과가 없어요.</p> :
    <table aria-label="경로별 방문, 가입과 리텐션">
      <thead><tr>{['경로',all ? '방문자(30일)' : '방문자','비로그인 진입','신규 가입','가입 전환율','D1','D7','D30'].map(title =>
        <th key={title} scope="col">{title}</th>)}</tr></thead>
      <tbody>{data.acquisitions.map(row => <tr key={row.channel}>
        <th scope="row">{labels[row.channel] ?? '기타'}</th>
        <td data-title={all ? '방문자(30일)' : '방문자'}>{count(row.visitors)}명</td>
        <td data-title="비로그인 진입">{count(row.sessions)}회</td>
        <td data-title="신규 가입">{count(row.signups)}명</td>
        <td data-title="가입 전환율"><strong>{percent(row.signups, row.sessions)}</strong></td>
        {row.retention.map(r => <td key={r.offsetDays} data-title={'D' + r.offsetDays}>
          {r.eligible ? <><strong>{percent(r.retained, r.eligible)}</strong>
            <small>{count(r.retained)} / {count(r.eligible)}명</small></>
            : r.firstSignup > r.lastSignup ? '관찰 중' : '대상 없음'}
        </td>)}
      </tr>)}</tbody>
    </table>}
    <p className="team-meta">앱에서 분석을 허용한 브라우저를 경로별로 한 번씩 세요. 소개 사이트만 방문한 경우는 제외해요. 가입 전환율은 신규 가입 수를 비로그인 진입 세션 수로 나눈 값이에요. 가입은 30분 동안 처음 들어온 경로에 반영해요.</p>
    <details><summary>경로별 리텐션 계산 기준</summary>
      <p className="team-meta">{all ? '집계 시작부터 어제까지' : '어제까지 4주간'} 가입 후 해당 날짜를 맞은 계정 중 그날 활동한 비율이에요. 아래 숫자는 활동 인원과 대상 인원이에요. 가입 경로가 기록된 계정만 반영해요. {all ? '집계가 끝난 후 탈퇴한 계정은 이전 합계에 포함돼요.' : '탈퇴한 계정은 제외해요.'}</p>
      {data.acquisitions[0]?.retention.map(r => <p key={r.offsetDays} className="team-meta">
        D{r.offsetDays} · {r.firstSignup > r.lastSignup ? '관찰 중' : r.firstSignup + ' ~ ' + r.lastSignup + ' 가입자'}
      </p>)}
    </details>
  </section>;
}

function activityChart(days: Report['days']) {
  // Bound the number of bars on a phone without adding together distinct daily users.
  const precision = days.length > 1826 ? 4 : days.length > 45 ? 7 : 10;
  const peaks = new Map<string, number>();
  for (const day of days) {
    const date = day.date.slice(0, precision);
    peaks.set(date, Math.max(day.active, peaks.get(date) ?? 0));
  }
  return {
    bars: Array.from(peaks, ([date, active]) => ({date, active})),
    caption: precision === 4 ? '연도별 하루 최대치' : precision === 7 ? '월별 하루 최대치' : '일별 활성 계정',
  };
}

type Timing = {kind:'FCP'|'PLANNER'|'TODAY'|'RETURN'; mobile:boolean; count:number; p50:number; p75:number; p95:number};
function BrowserTimes({accountId,active,checkSession}: {accountId:string;active:boolean;checkSession:()=>void}) {
  const read = useCallback((signal:AbortSignal)=>readTeamJson<Timing[]>('/api/operator/performance/browser',signal,accountId),[accountId]);
  const {result,reload}=useTeamQuery(read,active,checkSession);
  return <section><h3>브라우저 체감 시간</h3>
    <p>통계에 동의한 로그인 사용자 · 서버 재시작 이후 · 10ms 단위 올림</p>
    <button type="button" onClick={reload}>다시 조회</button>
    {result.kind==='ready'? <div style={{overflowX:'auto'}}><table><thead><tr><th>화면</th><th>표본</th><th>중앙값</th><th>P75</th><th>P95</th></tr></thead>
      <tbody>{result.data.map(t=><tr key={t.kind+String(t.mobile)}>
        <th>{t.mobile?'모바일':'웹'} {{FCP:'첫 표시',PLANNER:'일정 요약',TODAY:'오늘',RETURN:'복귀 메뉴'}[t.kind]}</th>
        <td>{t.count}</td>{[t.p50,t.p75,t.p95].map((v,i)=><td key={i}>{t.count?v+'ms':'–'}</td>)}
      </tr>)}</tbody></table></div>:<p>{result.kind==='error'?'집계를 불러오지 못했어요.':'확인 중…'}</p>}
  </section>
}

export function PerformancePanel({ accountId, active, checkSession }: {
  accountId: string; active: boolean; checkSession: () => void;
}) {
  const [range, setRange] = useState(7);
  return <section aria-label="서비스 성과" className="performance">
    <PerformanceData key={range} {...{ accountId, active, checkSession, range, setRange }} />
  </section>;
}

function PerformanceData({ accountId, active, checkSession, range, setRange }: {
  accountId: string; active: boolean; checkSession: () => void; range: number; setRange: (n: number) => void;
}) {
  const read = useCallback(async (signal: AbortSignal) => {
    const data = await withTimeout(signal, 10000, timeout => readTeamJson<Report>('/api/operator/performance?days=' + range, timeout));
    if (data.viewerId !== accountId) throw new TeamApiError(401, 'AUTH_REQUIRED');
    return data;
  }, [accountId, range]);
  const query = useTeamQuery(read, active, checkSession);
  const data = active && !query.loading && query.result.kind === 'ready' ? query.result.data : null;
  const total = data?.sources.reduce((sum, row) => sum + row.entries, 0) ?? 0;
  const { bars, caption } = activityChart(data?.days ?? []);
  const peak = Math.max(1, ...bars.map(bar => bar.active));
  const showDate = (date: string) => range === 0 ? date : date.slice(5);
  return <>
    <div className="ops-heading"><h2>서비스 성과</h2>
      <button type="button" className="team-secondary" onClick={query.reload} disabled={query.checking || !active}>새로고침</button>
    </div>
    {query.loading && <p role="status">성과를 집계하고 있어요.</p>}
    {query.result.kind === 'error' && <RequestError error={query.result.error} />}
    {data && <>
      <p className="team-meta">서울 기준 {stamp(data.asOf)} · 오늘 집계 중 · 수집 시작 {stamp(data.startedAt)}</p>
      {data.lastFailure && <p role="alert">현재 서버에서 {stamp(data.lastFailure)}에 수집 오류가 발생해 일부 기록이 빠졌을 수 있어요.</p>}
      {Date.parse(data.asOf) - Date.parse(data.startedAt) < 30 * 86400000 &&
        <p className="perf-note">수집한 지 30일이 되지 않아 시작 시점 이후의 기록만 표시해요.</p>}
      <dl className="perf-cards">
        {([['DAU', '오늘', data.dau], ['WAU', '최근 7일', data.wau], ['MAU', '최근 30일', data.mau]] as const)
          .map(([metric, period, value]) => <div key={metric}><dt>{metric} <span>{period}</span></dt>
            <dd>{count(value)}<small>명</small></dd></div>)}
      </dl>
      <p className="perf-summary">주 2일 이상 활동 <strong>{count(data.repeatWeekly)}명</strong> · DAU/MAU <strong>{percent(data.dau, data.mau)}</strong></p>
      <p className="team-meta">일정·할 일·회고 저장, 준비 담기, 회차 마무리에 성공한 계정을 기간별로 한 번씩 세요. 단순 조회와 로그인은 제외해요.</p>
      <div className="ops-heading perf-range">
        <h3>가입·성과 조회 기간</h3>
        <div className="ops-range" role="group" aria-label="가입 전환과 유입 기간">
          {[1, 7, 30, 0].map(n => <button type="button" key={n} aria-pressed={range === n}
            onClick={() => setRange(n)}>{n === 0 ? '전체 기간' : n === 1 ? '오늘' : n + '일'}</button>)}
        </div>
      </div>
      <section className="perf-retention" aria-labelledby="retention-title">
        <h3 id="retention-title">가입 후 리텐션</h3>
        <p className="team-meta">{range === 0 ? '수집 시작부터 어제까지' : '어제까지 최근 4주 동안'} 가입 후 1·7·30일째를 맞은 계정 중, 해당 날짜에 위 활동을 한 비율이에요. {range === 0 ? '익명 집계가 끝난 후 탈퇴한 계정은 이전 합계에 포함돼요.' : '탈퇴 계정은 제외해요.'}</p>
        <table>
          <thead><tr><th>시점</th><th>가입일 범위</th><th>활동 / 대상</th><th>리텐션</th></tr></thead>
          <tbody>{data.retention.map(row => {
            const pending = row.firstSignup > row.lastSignup;
            const dates = row.firstSignup === row.lastSignup ? showDate(row.firstSignup)
              : showDate(row.firstSignup) + ' ~ ' + showDate(row.lastSignup);
            return <tr key={row.offsetDays}>
              <th scope="row">D{row.offsetDays}</th>
              <td>{pending ? '—' : dates}</td>
              <td>{row.eligible ? count(row.retained) + ' / ' + count(row.eligible) + '명' : '—'}</td>
              <td><strong>{pending ? '관찰 중' : row.eligible ? percent(row.retained, row.eligible) : '대상 없음'}</strong></td>
            </tr>;
          })}</tbody>
        </table>
      </section>
      <section className="perf-conversion">
        <p>가입 계정 <strong>{count(data.accountSignups)}명</strong> · {range === 0 ? '서비스 시작부터 전체 가입 기록' : '선택 기간에 가입한 계정'} (탈퇴 포함)</p>
        {range === 0 && <p className="team-meta">이용 통계는 각 수집 시작 이후의 기록이에요. 기존에 삭제된 자료는 복구되지 않으며 보관 기간이 지난 활동은 익명 합계로 집계해요.</p>}
        <h3>가입 전환율</h3>
        <div className="perf-funnel">
          <strong>{percent(data.conversion.signups, data.conversion.sessions)}</strong>
          <span>비로그인 진입 {count(data.conversion.sessions)}회 → 신규 가입 {count(data.conversion.signups)}명</span>
        </div>
        <p className="team-meta">앱에 로그인하지 않고 들어온 세션 중 30분 안에 처음 가입한 비율이에요. 진입일에 집계하며 새로고침은 한 번만 세요. 최근 30분은 집계 중이에요.</p>
        <p className="team-meta">{stamp(data.conversion.startedAt)}부터 수집 ·
          {' '}<a target="_blank" rel="noopener noreferrer" href="https://analytics.google.com/analytics/web/#/p569667159/reports/intelligenthome">공개 가이드 GA4 보기 ↗</a></p>
      </section>
      <ChannelPerformance data={data} all={range === 0} />
      <div className="perf-grid">
        <section className="team-card"><h3>활성 계정 추이</h3>
          {data.days.some(day => day.active > 0) ? <>
            <p className="team-meta">{caption} · 최대 {count(peak)}명</p>
            <div className="perf-bars" aria-hidden="true">{bars.map(day =>
              <div key={day.date} title={day.date + ' · ' + day.active + '명'} style={{ height: day.active / peak * 100 + '%' }}/>)}</div>
            <div className="ops-chart-labels"><span>{data.days[0]?.date}</span>{data.days.length > 1 && <span>{data.days.at(-1)?.date}</span>}</div>
          </> : <p className="team-meta">이 기간에 기록된 활동이 없어요.</p>}
          <details><summary>날짜별 수치 보기</summary>
            <table><thead><tr><th>날짜</th><th>활성 계정</th><th>앱 진입</th></tr></thead>
              <tbody>{[...data.days].reverse().map(day => <tr key={day.date}>
                <td>{showDate(day.date)}</td><td>{count(day.active)}명</td><td>{count(day.entries)}회</td>
              </tr>)}</tbody></table>
          </details>
        </section>
        <section className="team-card"><h3>유입 경로 · 앱 진입 {count(total)}회</h3>
          {data.sources.length === 0 && <p className="team-meta">아직 집계된 유입이 없어요.</p>}
          {data.sources.map(row => <div className="perf-source" key={row.channel}>
            <span>{labels[row.channel] ?? '기타'}</span><span>{count(row.entries)}회 · {percent(row.entries, total)}</span>
            <progress aria-label={labels[row.channel]} value={row.entries} max={total || 1}/>
          </div>)}
        </section>
      </div>
      <p className="team-meta">홈·오늘·초대 주소를 연 횟수로 새로고침을 포함해요. 소개만 읽고 떠난 경우는 제외해요.
        초대 주소, 캠페인 표시, 이전 사이트 순으로 분류하며 출처가 전달되지 않으면 직접 방문으로 표시해요.</p>
    </>}
  </>;
}
