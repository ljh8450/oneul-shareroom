import { createPortal } from 'react-dom';
import { useEffect, useMemo, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { withTimeout } from '../../shared/api/session';
import { TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { AudioCapture } from './AiCapture';
import { createAiWriter, exceedsAiLimit, getJob, getJobStatus, jobsPath, type Job } from './aiApi';
import { assistKind, formatHint, isTemporal, validTemporal } from './fieldValue';
import './fieldAssistant.css';

type Field = HTMLTextAreaElement | HTMLInputElement;

function supported(node: EventTarget | null): node is Field {
  if (!(node instanceof HTMLTextAreaElement || node instanceof HTMLInputElement)) return false;
  return !node.readOnly && !node.matches(':disabled') && !node.closest('[data-no-ai], .field-assist, [inert]')
    && ['text','textarea','search','date','time','datetime-local','number'].includes(node.type)
    && !/password|one-time-code|cc-|token|secret/i.test(node.autocomplete + node.name + node.id);
}

// Use the native setter so controlled input handlers see the same events as manual edits.
function apply(field: Field, value: string) {
  const prototype = field instanceof HTMLInputElement ? HTMLInputElement.prototype : HTMLTextAreaElement.prototype;
  Object.getOwnPropertyDescriptor(prototype,'value')!.set!.call(field, value);
  field.dispatchEvent(new Event('input',{ bubbles:true }));
  field.dispatchEvent(new Event('change',{ bubbles:true }));
}

export function FieldReview({ field, accountId, close, chat = false }: {
  field: Field; accountId: string; close: () => void; chat?: boolean;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const controller = useRef<AbortController | null>(null);
  const send = useMemo(() => createAiWriter(accountId), [accountId]);
  const [original] = useState(field.value);
  const [kind] = useState(() => assistKind(field));
  const structured = !['text','title'].includes(kind);
  const hint = isTemporal(kind) && field.type !== kind ? formatHint(kind) : undefined;
  const [text,setText] = useState(structured ? '' : original);
  const [capturing,setCapturing] = useState(false);
  const [audio,setAudio] = useState('');
  const [includeText,setIncludeText] = useState(false);
  const [consent,approve] = useState(false);
  const [screen,setScreen] = useState<'source' | 'discard' | 'busy' | 'review'>('source');
  const [message,setMessage] = useState('');
  const [result,setResult] = useState('');
  const [transcript,setTranscript] = useState('');
  const [rawDraft,setRawDraft] = useState('');
  const [useRaw,setUseRaw] = useState(false);
  const [pendingId,setPendingId] = useState('');
  const [retryId,setRetryId] = useState('');
  // Only a reference to the last accepted job in this dialog. Reopening always
  // reads it with current permissions and never starts another generation.
  const [reviewId,setReviewId] = useState('');
  const [local,setLocal] = useState(false);
  const [checking,setChecking] = useState(false);
  const [submitted,setSubmitted] = useState(false);
  const busy = screen === 'busy';
  const reviewing = screen === 'review';
  const discard = screen === 'discard';
  const value = useRaw ? rawDraft : result;
  const heading = discard ? '녹음을 버릴까요?' : reviewing ? (local ? '입력값 확인' : audio ? '받아쓰기 확인' : '제안 확인')
    : busy ? '처리 중' : pendingId ? '결과 확인' : audio && !capturing ? '녹음 확인' : '받아쓰기와 AI 입력';
  useEffect(() => {
    const box = dialog.current!;
    box.showModal();
    box.querySelector<HTMLButtonElement>('.dictation-start')?.focus({preventScroll:true});
    return () => { controller.current?.abort(); box.close(); };
  }, []);

  useEffect(() => {
    const box = dialog.current!;
    if (screen !== 'source' || pendingId || audio) {
      box.scrollTop = 0;
      box.querySelector<HTMLElement>(discard ? '.assist-keep' : 'h2')?.focus({preventScroll:true});
    }
  }, [screen, pendingId, audio]);

  function requestClose() {
    if (capturing) {
      setMessage('먼저 녹음을 마치거나 취소해 주세요.');
    } else if (audio && !submitted && !busy) {
      setScreen(discard ? 'source' : 'discard');
    } else close();
  }

  function changeAudio(next: string) {
    setReviewId('');
    setRetryId('');
    setAudio(next);
    setIncludeText(!!text);
    approve(false);
    setSubmitted(false);
    setMessage('');
  }

  function accepts(value: string, stage: 'preview' | 'apply') {
    if (!value) return false;
    if (isTemporal(kind) && !validTemporal(kind, value,
      field.getAttribute('min') ?? '', field.getAttribute('max') ?? '')) return false;
    const check = field.cloneNode() as Field;
    check.value = value;
    // A numeric draft may still need editing to fit the original field's step or range.
    return !!check.value && (stage === 'preview' || check.checkValidity());
  }

  const localValue = !audio && isTemporal(kind) && validTemporal(kind, text.trim(),
    field.getAttribute('min') ?? '', field.getAttribute('max') ?? '') ? text.trim() : '';

  function previewLocal() {
    if (!localValue || busy || capturing || pendingId) return;
    if (!accepts(localValue, 'apply')) {
      setMessage('입력칸에 맞는 날짜와 시간 간격을 확인해 주세요.');
      return;
    }
    setLocal(true); setResult(localValue); setTranscript(''); setRawDraft(''); setUseRaw(false);
    setMessage(''); setScreen('review');
  }

  async function generate(reopen = false) {
    let id = pendingId || (reopen ? reviewId : '');
    if (busy || capturing || (reopen && !id) ||
        (!id && (exceedsAiLimit(text.trim()) || (!audio && !(consent && text.trim()))))) return;
    const request = new AbortController();
    controller.current = request;
    setLocal(false); setChecking(!!id);
    setScreen('busy'); setMessage(''); setResult(''); setTranscript(''); setUseRaw(false);
    try {
      const job = await withTimeout(request.signal, 90000, async signal => {
        // A completed review usually needs just one authorized read. A job
        // retried in another tab can still be in progress.
        if (reopen) {
          const latest = await getJob(id,signal,accountId);
          if (latest.status !== 'PENDING' && latest.status !== 'RUNNING') return latest;
        }
        const created = id ? null : retryId ? await send<Job>(jobsPath+'/'+retryId+'/retry','POST',signal,{})
          : await send<Job>(jobsPath,'POST',signal,{
          kind:audio ? 'PERSONAL_AUDIO' : 'PERSONAL_PLAN', fieldAssist:kind, externalConsent:true,
          text:text.trim(), audio:audio || null,
        });
        if (created) id = created.id;
        setSubmitted(true);
        let status = created ? created.status : (await getJobStatus(id,signal)).status;
        while (status === 'PENDING' || status === 'RUNNING') {
          await new Promise(resolve => window.setTimeout(resolve,1200));
          if (signal.aborted) throw new DOMException('Cancelled', 'AbortError');
          if (document.hidden) continue;
          status = (await getJobStatus(id,signal)).status;
        }
        return created && status === created.status ? created : await getJob(id,signal,accountId);
      });
      if (request.signal.aborted) return;
      setPendingId('');
      setReviewId('');
      if (job.id !== id || job.input?.deleted || (reopen && !job.input) || job.status === 'CANCELED') {
        setRetryId(''); setAudio(''); setText(''); setRawDraft(''); approve(false);
        setMessage('원본이나 제안을 더 이상 확인할 수 없어요. 개인 AI 기록을 확인해 주세요.');
        return;
      }
      setRetryId(job.status === 'FAILED' ? job.id : '');
      if (job.status !== 'REVIEW') {
        setMessage(job.errorCode === 'DAILY_API_LIMIT' ? '오늘의 AI 사용 한도에 도달했어요.' :
          job.errorCode === 'PROVIDER_UNKNOWN' ? '이전 처리 결과를 확인하지 못했어요. 다시 요청하면 사용량이 추가될 수 있어요.' :
          job.errorCode === 'EMPTY_TRANSCRIPT' ? '말소리가 들리지 않았어요. 가까이에서 다시 녹음하거나 직접 입력해 주세요.' :
          job.errorCode === 'TRANSCRIPT_TOO_LONG' ? '받아쓴 글이 12,000자를 넘었어요. 나누어 녹음해 주세요.' :
          audio ? '받아쓰기를 마치지 못했어요. 녹음을 들어 보고 같은 녹음으로 다시 시도하거나 직접 입력해 주세요.'
            : '처리하지 못했어요. 원문을 확인하거나 직접 입력해 주세요.');
        return;
      }
      const draft = job.result?.fieldSuggestion?.trim() ?? '';
      const raw = job.result?.transcriptText?.trim() ?? '';
      if (!draft && !raw && !structured) {
        setMessage(audio ? '받아쓴 글이 없어요. 녹음을 확인한 뒤 다시 시도해 주세요.' : '문장을 정리하지 못했어요. 원문을 확인해 주세요.');
        return;
      }
      setReviewId(id); setScreen('review');
      setTranscript(structured || (draft && draft !== raw) ? raw : '');
      setRawDraft(raw);
      if (structured && !accepts(draft, 'preview')) {
        setMessage('입력 형식과 범위에 맞는 값을 제안하지 못했어요. 직접 입력하거나 원문을 수정해 주세요.');
        return;
      }
      setResult(draft || raw);
    } catch (error) {
      if (!request.signal.aborted) {
        if (error instanceof TeamApiError && (error.status === 429 || error.code === 'AI_PAUSED')) {
          setMessage(teamErrorMessage(error));
          return;
        }
        if (error instanceof TeamApiError && [401,403,404].includes(error.status)) {
          setReviewId(''); approve(false);
          setRetryId(''); setPendingId(''); setAudio(''); setText(''); setRawDraft('');
          setMessage('이 작업에 접근할 수 없어요. 로그인 상태와 AI 기록을 확인해 주세요.');
          return;
        }
        setPendingId(id);
        setMessage(id ? '연결이 끊겼어요. 새로 요청하지 않고 기존 작업의 결과를 확인할 수 있어요.'
          : '요청을 확인하지 못했어요. AI 초안 기록을 확인하거나 다시 시도해 주세요.');
      }
    } finally {
      if (!request.signal.aborted) setScreen(current => current === 'busy' ? 'source' : current);
    }
  }

  function confirm() {
    if (!field.isConnected || !supported(field) || assistKind(field) !== kind || !field.getClientRects().length || field.value !== original) {
      setMessage('입력칸이 바뀌었어요. 닫고 최신 내용을 확인해 주세요.'); return;
    }
    if (field.maxLength > 0 && value.length > field.maxLength) {
      setMessage('이 입력은 ' + field.maxLength + '자까지 가능해요.'); return;
    }
    if (!accepts(value, 'apply')) { setMessage('입력 형식과 범위를 확인해 주세요.'); return; }
    apply(field,value);
    close();
  }

  const showSource = screen === 'source' && !pendingId;
  return <dialog ref={dialog} className="field-assist" aria-label="받아쓰기와 AI 입력"
    onCancel={e => { e.preventDefault(); requestClose(); }}>
    <div className="assist-heading">
      <h2 tabIndex={-1}>{heading}</h2>
      {!discard && !capturing && <button type="button" className="team-text-button" onClick={requestClose}>닫기</button>}
    </div>
    {discard && <>
      <p>아직 받아쓰기를 요청하지 않았어요. 지금 닫으면 이 녹음이 사라져요.</p>
      <div className="dictation-actions">
        <button type="button" className="team-primary assist-keep" onClick={() => setScreen('source')}>계속 편집</button>
        <button type="button" onClick={close}>버리고 닫기</button>
      </div>
    </>}
    {showSource && <>
      {!capturing && !audio && <p>{chat ? '받아쓴 글은 입력칸에만 들어가요. 전송은 직접 해 주세요.' :
        isTemporal(kind) ? '서울 기준으로 “내일 오후 3시”처럼 말하거나 ' + formatHint(kind) + ' 형식으로 적어 주세요.' :
        structured ? '입력할 숫자를 말하거나 직접 적어 주세요.' : '말로 입력하거나 작성한 글을 다듬을 수 있어요.'}</p>}
      <div className="assist-voice" data-active={capturing || undefined} data-ready={!!audio && !capturing || undefined}>
        {audio && !capturing && <audio src={audio} controls aria-label="녹음 듣기" />}
        <AudioCapture dictation meeting={false} hasAudio={!!audio}
          onCapturing={active => { setCapturing(active); setMessage(''); if (active) approve(false); }}
          check={async () => ''} onAudio={changeAudio} />
        {audio && !capturing && <button type="button" className="assist-delete" onClick={() => changeAudio('')}>
          {submitted ? '녹음 제외' : '녹음 버리기'}
        </button>}
      </div>
      {!capturing && <>
        {(!audio || includeText) && <label>{audio ? '함께 보낼 글' : '직접 입력'}
          <textarea rows={2} value={text}
            placeholder={audio ? '필요하면 내용을 덧붙이세요.' : isTemporal(kind) ? formatHint(kind) : '다듬고 싶은 내용을 적어 주세요.'}
            onChange={e => {
              if (text.trim() !== e.target.value.trim()) { setRetryId(''); setReviewId(''); }
              setText(e.target.value); approve(false); setMessage('');
            }} />
        </label>}
        {exceedsAiLimit(text.trim()) && <p role="alert">원문을 12,000자 이내로 줄여 주세요.</p>}
        {localValue && <button type="button" className="team-primary" onClick={previewLocal}>외부 전송 없이 입력값 확인</button>}
        {reviewId && <button type="button" className="team-primary" onClick={() => void generate(true)}>이전 제안 다시 보기</button>}
        {!audio && (text || structured) && <>
          <label className="assist-consent"><input type="checkbox" checked={consent} onChange={e => approve(e.target.checked)} />
            원문을 외부 AI로 처리하는 데 동의해요. 개인 AI 기록에 최대 30일 보관돼요. 민감 정보는 제외해 주세요.</label>
          <button type="button" className={reviewId || localValue ? 'assist-edit' : 'team-primary'} onClick={() => void generate()} disabled={!consent || !text.trim() || exceedsAiLimit(text.trim())}>
            {reviewId ? 'AI에 새 제안 요청' : structured ? '값 제안받기' : '문장 정리하기'}</button>
        </>}
      </>}
    </>}
    {busy && <p role="status" className="assist-processing">
      <strong>{checking ? '기존 결과를 확인하고 있어요.' : audio ? '목소리를 글로 옮기고 있어요.' : '입력한 내용을 정리하고 있어요.'}</strong>
      창을 닫아도 접수된 요청은 개인 AI 기록에서 확인할 수 있어요.</p>}
    {!discard && message && <p role="alert">{message}</p>}
    {showSource && audio && !capturing && <>
      <p className="assist-privacy" id="dictation-privacy">
        {text.trim() ? '녹음과 입력한 글을' : '녹음을'} 외부 AI로 처리하고 개인 AI 기록에 최대 30일 보관해요.
        다른 사람의 대화와 민감 정보는 제외해 주세요.</p>
      <button type="button" className={reviewId ? 'assist-edit' : 'team-primary'} aria-describedby="dictation-privacy" disabled={exceedsAiLimit(text.trim())}
        onClick={() => void generate()}>{reviewId ? '동의하고 새 받아쓰기 요청' : '동의하고 받아쓰기'}</button>
    </>}
    {!busy && pendingId && <>
      <button type="button" className="team-primary" onClick={() => void generate()}>결과 다시 확인</button>
      <button type="button" className="assist-edit" onClick={() => {
        setReviewId(pendingId); setRetryId(''); setPendingId(''); setMessage(''); approve(false);
      }}>원문 다시 편집</button>
    </>}
    {reviewing && <>
      {chat && <p>{original ? '검토한 문장으로 입력칸을 바꿔요. 전송은 직접 해 주세요.' : '입력칸에 넣어도 바로 전송되지 않아요.'}</p>}
      {(original || audio) && <details className="assist-original">
        <summary>{audio ? '녹음 다시 듣기' : '기존 입력 내용'}</summary>
        {audio && <audio src={audio} controls aria-label="원본 녹음" />}
        {original && <p>기존 입력 · {original}</p>}
      </details>}
      {transcript && !structured && <div className="assist-options" role="group" aria-label="입력할 문장 선택">
        <button type="button" aria-pressed={!useRaw} onClick={() => { setUseRaw(false);setMessage(''); }}>정리한 문장</button>
        <button type="button" aria-pressed={useRaw} onClick={() => { setUseRaw(true);setMessage(''); }}>받아쓴 원문</button>
      </div>}
      {structured && transcript && <p>받아쓴 원문 · {transcript}</p>}
      <label>{structured ? '반영할 값' : '입력할 문장'}
        {structured ? <input type={kind} placeholder={hint} value={result}
          onChange={e => { setResult(e.target.value); setMessage(''); }} /> :
          <textarea rows={3} value={value} onChange={e => {
            if (useRaw) setRawDraft(e.target.value); else setResult(e.target.value);
            setMessage('');
          }} />}
      </label>
      {hint && <small>입력 형식은 {hint}입니다.</small>}
      <button type="button" className="team-primary" disabled={!value.trim()} onClick={confirm}>입력칸에 넣기</button>
      <button type="button" className="assist-edit" onClick={() => { setScreen('source'); approve(false); setMessage(''); }}>
        {audio ? '녹음 화면으로 돌아가기' : '원문 다시 편집'}
      </button>
    </>}
  </dialog>;
}

export function FieldAssistant({ accountId }: {accountId: string}) {
  const [field,setField] = useState<Field | null>(null);
  const [open,show] = useState(false);
  const button = useRef<HTMLButtonElement>(null);
  const dialog = field?.closest('dialog');
  const slot = (field?.closest('[data-field-assist-group]') ?? dialog)?.querySelector('[data-field-assist-slot]');
  useEffect(() => {
    function select(event: Event) {
      const node = event.target;
      if (open || (node instanceof Node && button.current?.contains(node))) return;
      if (supported(node) && !node.hasAttribute('data-manual-assist')) setField(node);
      else if (node instanceof Element && !node.closest('.field-assist')) setField(null);
    }
    document.addEventListener('focusin',select);
    document.addEventListener('pointerdown',select);
    return () => {
      document.removeEventListener('focusin',select);
      document.removeEventListener('pointerdown',select);
    };
  }, [open]);
  useEffect(() => {
    if (!field || open || slot) return;
    function position() {
      const anchor = button.current;
      if (!anchor || !field) return;
      const rect = field.getBoundingClientRect();
      anchor.hidden = !field.isConnected || !rect.width || rect.top > innerHeight || rect.bottom < 0;
      const label = field.labels?.[0]?.getBoundingClientRect();
      const top = label?.height && label.top <= rect.top && label.bottom >= rect.top - 32
        ? label.top : rect.top;
      const height = anchor.offsetHeight || 44;
      const width = anchor.offsetWidth || 44;
      const viewport = window.visualViewport;
      const visibleTop = viewport?.offsetTop ?? 0;
      const visibleBottom = visibleTop + (viewport?.height ?? innerHeight);
      const visibleLeft = viewport?.offsetLeft ?? 0;
      const visibleRight = visibleLeft + (viewport?.width ?? innerWidth);
      const above = top - height - 8;
      const below = rect.bottom + 8;
      const y = above >= visibleTop + 4 ? above : below;
      anchor.hidden ||= rect.bottom < visibleTop || rect.top > visibleBottom || y + height > visibleBottom;
      anchor.style.top = y + 'px';
      anchor.style.left = Math.max(visibleLeft + 4, Math.min(visibleRight, rect.right) - width - 4) + 'px';
    }
    position();
    const viewport = window.visualViewport;
    viewport?.addEventListener('resize',position);
    viewport?.addEventListener('scroll',position);
    window.addEventListener('scroll',position,true);
    window.addEventListener('resize',position);
    return () => {
      viewport?.removeEventListener('resize',position);
      viewport?.removeEventListener('scroll',position);
      window.removeEventListener('scroll',position,true);
      window.removeEventListener('resize',position);
    };
  }, [field,open,slot]);
  if (!field) return null;
  if (open) return createPortal(<FieldReview field={field} accountId={accountId} close={() => {
    show(false); setField(null); requestAnimationFrame(() => field.focus());
  }} />, dialog ?? document.body);
  // WebKit can focus the containing dialog on mouse down and remove the trigger before its click.
  return createPortal(<button type="button" ref={button} aria-haspopup="dialog" className="field-assist-trigger"
    aria-label="받아쓰기 · AI" title="받아쓰기 · AI"
    onMouseDown={slot ? event => event.preventDefault() : undefined}
    aria-description={slot ? field.labels?.[0]?.textContent ?? undefined : undefined}
    onClick={() => show(true)}>
    <MobileIcon name="microphone" />
    {slot && <span className="assist-label">받아쓰기 · AI</span>}
  </button>, slot ?? dialog ?? document.body);
}
