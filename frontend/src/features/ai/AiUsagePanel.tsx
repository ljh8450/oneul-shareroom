import { useCallback, useState } from 'react';
import { RequestError } from '../../shared/ui/RequestError';
import { useTeamQuery } from '../../shared/api/useTeamRequests';
import { getUsage, kinds } from './aiApi';

export function AiUsagePanel({ active, checkSession }: { active: boolean; checkSession: () => void }) {
  const [date, setDate] = useState('');
  const read = useCallback((signal: AbortSignal) => getUsage(date, signal), [date]);
  const query = useTeamQuery(read, active, checkSession);
  const data = query.result.kind === 'ready' ? query.result.data : null;
  return <section className="team-card catalog-panel" aria-label="AI 호출 통계">
    <h2>AI 호출 통계</h2>
    <div className="meeting-fields"><label>조회일 (서울 기준) <input type="date" value={date || data?.day || ''}
      onChange={e => setDate(e.target.value)} /></label></div>
    <button className="team-text-button" disabled={query.checking} onClick={query.reload}>통계 새로고침</button>
    {query.result.kind === 'error' && <RequestError error={query.result.error} />}
    {data && <><p><strong>{data.day} · 총 {data.total}회</strong> · 현재 하루 한도 {data.currentDailyLimit}회</p>
      <p>전사와 초안 생성은 각각 1회입니다. 공급자 오류가 난 호출도 집계합니다.</p>
      {data.features.length ? <ul className="meeting-preparations catalog-items">{data.features.map(row =>
        <li key={row.feature + row.operation}><strong>{kinds[row.feature]} · {row.operation === 'GENERATION' ? '초안 생성' : '음성 전사'}</strong>
          <div><progress aria-label={kinds[row.feature] + ' 호출 비중'} value={row.calls} max={data.total} /> {row.calls}회</div>
        </li>)}</ul> : <p>이 날짜에 집계된 호출이 없어요.</p>}</>}
  </section>;
}
