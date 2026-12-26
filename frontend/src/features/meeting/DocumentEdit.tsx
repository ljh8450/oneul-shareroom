import { useEffect, useMemo, useRef, useState } from 'react';
import { createAiWriter, getJob, getJobStatus, jobsPath, type Job } from '../ai/aiApi';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { withTimeout } from '../../shared/api/session';
import { documentRequest, suggestionError, type EditTarget } from './editExcerpt';
import { useMaterialDialog } from './useMaterialDialog';
import './DocumentEdit.css';

type Props = { accountId: string; checking: boolean; close: () => void };
type Writer = ReturnType<typeof createAiWriter>;

export default function DocumentEdit({ target, ...props }: Props & { target: EditTarget | null }) {
  const writer = useMemo(() => createAiWriter(props.accountId), [props.accountId]);
  return target && <Review {...props} {...target} writer={writer} />;
}

const pending = (status: string) => status === 'PENDING' || status === 'RUNNING';

async function finish(job: Job, signal: AbortSignal, account: string) {
  let delay = 1500;
  while (pending(job.status) && !job.input?.deleted) {
    await new Promise(resolve => window.setTimeout(resolve, delay));
    signal.throwIfAborted();
    if (document.hidden) continue;
    const state = await getJobStatus(job.id, signal);
    if (state.inputDeleted || !pending(state.status)) return getJob(job.id, signal, account);
    delay = Math.min(8000, delay * 1.6);
  }
  return job;
}

function Review({ accountId, checking, fields, apply, writer, close }: Props & EditTarget & { writer: Writer }) {
  const dialog = useMaterialDialog(false);
  const active = useRef<AbortController | null>(null);
  const [index, choose] = useState(0);
  const [instruction, setInstruction] = useState('');
  const [consent, agree] = useState(false);
  const [result, setResult] = useState<string>();
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState('');
  const [resume, setResume] = useState('');
  const field = fields[index];
  const review = result !== undefined;
  const body = field && documentRequest(field, instruction, consent);
  const problem = review && field && suggestionError(field, result);
  const number = field?.kind === 'number';
  const tooLong = field && [...field.value].length > 1500;
  useEffect(() => () => active.current?.abort(), []);
  useEffect(() => {
    const box = dialog.current!;
    box.scrollTop = 0;
    box.querySelector('h2')?.focus({ preventScroll: true });
  }, [busy, review, dialog]);

  function reset() {
    agree(false); setFailed(''); setMessage(''); setResult(undefined); setResume('');
  }

  async function request() {
    if (checking || active.current || !body) return;
    const ctrl = new AbortController();
    active.current = ctrl;
    setBusy(true); setMessage('');
    let id = resume;
    try {
      const job = await withTimeout(ctrl.signal, 90000, async signal => {
        let start: Job;
        if (id) start = await getJob(id, signal, accountId);
        else if (failed) start = await writer<Job>(jobsPath + '/' + failed + '/retry', 'POST', signal, {});
        else {
          const created = await writer.draft(signal, body);
          start = created.job ?? await getJob(created.prior!, signal, accountId);
        }
        if (id && start.id !== id) throw new Error('Unexpected job');
        id = start.id;
        return finish(start, signal, accountId);
      });
      if (ctrl.signal.aborted) return;
      setResume(''); setFailed('');
      if (job.id !== id || !job.input || job.input.deleted || job.status === 'CANCELED') {
        setMessage('요청이 취소되었거나 기록이 삭제됐어요.'); writer.clear(); agree(false);
      } else if (job.status === 'FAILED') {
        setFailed(id); agree(false);
        setMessage(job.errorCode === 'DAILY_API_LIMIT' ? '오늘의 AI 사용 한도에 도달했어요.' :
          job.errorCode === 'PROVIDER_UNCONFIGURED' ? 'AI 연결 설정을 확인해야 해요. 지금은 직접 수정해 주세요.' :
          job.errorCode === 'PROVIDER_UNKNOWN' ? 'AI 응답을 확인하지 못했어요. 재요청하면 사용량이 추가될 수 있어요.' :
          '제안을 만들지 못했어요. 다시 요청하거나 직접 수정해 주세요.');
      } else if (job.status === 'REVIEW' && job.input.fieldAssist === 'document' &&
                 job.input.editKind === body.editKind && job.result?.fieldSuggestion) {
        setResult(job.result.fieldSuggestion);
      } else setMessage('제안을 확인하지 못했어요. 개인 AI 기록을 확인해 주세요.');
    } catch (error) {
      if (ctrl.signal.aborted) return;
      if (error instanceof TeamApiError && (error.status < 500 || error.code === 'AI_PAUSED')) {
        agree(false);
        setMessage(error.status === 401 ? '로그인 상태를 확인해 주세요.' : teamErrorMessage(error));
      } else {
        setResume(id);
        setMessage(id ? '연결이 끊겼어요. 기존 요청의 결과만 다시 확인할 수 있어요.'
          : '접수를 확인하지 못했어요. 같은 내용으로 다시 확인하면 중복 접수를 막아요.');
      }
    } finally {
      active.current = null;
      if (!ctrl.signal.aborted) setBusy(false);
    }
  }

  return <dialog className="team-dialog file-text-editor document-edit" data-no-ai aria-label="AI 수정 요청" ref={dialog}
    onCancel={event => { event.preventDefault(); close(); }}>
    <h2 tabIndex={-1}>{review ? '수정 제안 확인' : 'AI 수정 요청'}</h2>
    {/* Keep pending work and the edited proposal through a foreground session check.
        A failed or revoked check unmounts this review in the parent editor. */}
    {checking ? <p role="status">문서 수정 권한을 다시 확인하고 있어요.</p>
      : !field ? <p role="status">수정할 문장을 먼저 선택해 주세요. 한 번에 1,500자까지 요청할 수 있어요.</p> : <>
      <label>수정할 항목
        <select aria-label="수정할 항목" disabled={busy || review} value={index}
          onChange={e => { choose(Number(e.target.value)); reset(); setInstruction(''); }}>
          {fields.map((f,i) => <option key={f.id} value={i}>{f.label} · {f.value.slice(0, 34)}</option>)}
        </select>
      </label>
      <p className="excerpt">{field.value}</p>
      {busy ? <p role="status">제안을 준비하고 있어요. 창을 닫아도 접수된 요청은 개인 AI 기록에 남아요.</p>
        : review ? <>
          <p className="edit-note">요청 · {instruction}</p>
          <label>수정 제안
            <textarea aria-label="수정 제안" value={result} rows={3} onChange={e => setResult(e.target.value)} />
          </label>
          {problem && <p role="alert">{problem}</p>}
          <p className="edit-note">내용과 숫자를 확인하세요. 적용 후 직접 저장해야 새 버전이 생겨요.</p>
          <button className="team-primary" type="button" disabled={!!problem}
            onClick={() => { if (!problem) { apply(field, result); close(); } }}>제안 적용</button>
          <button className="team-text-button" type="button" onClick={reset}>요청 다시 편집</button>
        </> : tooLong ? <p role="alert">1,500자 이내의 항목을 선택해 주세요.</p> : <>
          <label>수정 요청
            <textarea aria-label="수정 요청" rows={2} autoComplete="off" value={instruction}
              placeholder={number ? '예) 금액을 10% 올려 줘' : '예) 뜻은 유지하고 정중하게 다듬어 줘'}
              onChange={e => { reset(); setInstruction(e.target.value); }} />
          </label>
          {[...instruction.trim()].length > 300 && <p role="alert">요청은 300자까지 가능해요.</p>}
          <label className="edit-consent"><input type="checkbox" checked={consent} onChange={e => agree(e.target.checked)} />
            <span>선택한 내용과 요청만 외부 AI에 보내는 데 동의해요. 개인 AI 기록에 최대 30일 보관돼요. 민감한 내용은 제외해 주세요.</span>
          </label>
          {consent && instruction.trim() && !body && [...instruction.trim()].length <= 300 &&
            <p role="alert">제어 문자가 없는 다른 문구를 선택해 주세요.</p>}
          {message && <p role="alert">{message}</p>}
          <button type="button" className="team-primary" disabled={!body} onClick={() => void request()}>
            {resume ? '결과 다시 확인' : failed ? '다시 요청' : '제안 받기'}
          </button>
        </>}
    </>}
    <button className="team-secondary" type="button" onClick={close}>{busy ? '닫기' : '취소'}</button>
  </dialog>;
}
