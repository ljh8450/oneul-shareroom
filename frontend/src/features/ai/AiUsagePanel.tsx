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
      <p className="team-meta">출처 · 내부 호출 원장과 공급자 응답 · 집계 {new Date(data.asOf).toLocaleString('ko-KR', { timeZone: 'Asia/Seoul' })} (서울)</p>
      <p className="team-meta">대조 구간 (UTC) · {data.fromUtc} 이상 {data.untilUtc} 미만</p>
      <p>성공은 공급자의 응답 수신 기준입니다. 사용량은 응답에 포함된 값만 합산하며 실제 청구액은 프로젝트에서 확인하세요.</p>
      {data.total > data.breakdown.reduce((sum, row) => sum + row.attempts, 0) &&
        <p>상세 기록을 시작하기 전의 호출은 전체 횟수에만 포함됩니다.</p>}
      {data.breakdown.map(row => <section className="meeting-summary-block" key={JSON.stringify([row.feature, row.operation, row.model])}>
        <h3>{kinds[row.feature]} · {row.operation === 'GENERATION' ? '초안 생성' : '음성 전사'}</h3>
        <p style={{ overflowWrap: 'anywhere' }}>{row.model}</p>
        <p>시도 {row.attempts}회 · 성공 {row.successes}회 · 실패 {row.failures}회 · 결과 미확인 {row.attempts - row.successes - row.failures}회</p>
        <p>입력 토큰 {row.inputTokens ?? '미제공'} · 출력 토큰 {row.outputTokens ?? '미제공'} · 음성 {row.audioSeconds == null ? '미제공' : row.audioSeconds + '초'}</p>
        <p className="team-meta">사용량 미제공 {row.missingUsage}회</p>
      </section>)}
      {data.features.length ? <ul className="meeting-preparations catalog-items">{data.features.map(row =>
        <li key={row.feature + row.operation}><strong>{kinds[row.feature]} · {row.operation === 'GENERATION' ? '초안 생성' : '음성 전사'}</strong>
          <div><progress aria-label={kinds[row.feature] + ' 호출 비중'} value={row.calls} max={data.total} /> {row.calls}회</div>
        </li>)}</ul> : <p>이 날짜에 집계된 호출이 없어요.</p>}</>}
  </section>;
}
