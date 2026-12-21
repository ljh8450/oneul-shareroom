import { createPortal } from 'react-dom';
import { useEffect, useMemo, useRef, useState } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { withTimeout } from '../../shared/api/session';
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
  const [consent,approve] = useState(false);
  const [busy,setBusy] = useState(false);
  const [message,setMessage] = useState('');
  const [result,setResult] = useState('');
  const [reviewing,review] = useState(false);
  const [transcript,setTranscript] = useState('');
  useEffect(() => {
    const box = dialog.current!;
    box.showModal();
    return () => { controller.current?.abort(); box.close(); };
  }, []);

  function accepts(value: string, stage: 'preview' | 'apply') {
    if (!value) return false;
    if (isTemporal(kind) && !validTemporal(kind, value,
      field.getAttribute('min') ?? '', field.getAttribute('max') ?? '')) return false;
    const check = field.cloneNode() as Field;
    check.value = value;
    // A numeric draft may still need editing to fit the original field's step or range.
    return !!check.value && (stage === 'preview' || check.checkValidity());
  }

  async function generate() {
    if (busy || capturing || !consent || exceedsAiLimit(text.trim())) return;
    const request = new AbortController();
    controller.current = request;
    review(false); setBusy(true); setMessage(''); setResult(''); setTranscript('');
    try {
      const job = await withTimeout(request.signal, 90000, async signal => {
        let response = await send<Job>(jobsPath,'POST',signal,{
          kind:audio ? 'PERSONAL_AUDIO' : 'PERSONAL_PLAN', fieldAssist:kind, externalConsent:true,
          text:text.trim(), audio:audio || null,
        });
        while (response.status === 'PENDING' || response.status === 'RUNNING') {
          await new Promise(resolve => window.setTimeout(resolve,1200));
          if (signal.aborted) throw new DOMException('Cancelled', 'AbortError');
          if (document.hidden) continue;
          const next = await getJobStatus(response.id,signal);
          if (next.status === 'PENDING' || next.status === 'RUNNING') continue;
          response = await getJob(response.id,signal);
        }
        return response;
      });
      if (request.signal.aborted) return;
      if (job.status !== 'REVIEW') {
        setMessage(job.errorCode === 'DAILY_API_LIMIT' ? '오늘의 AI 사용 한도에 도달했어요.' :
          job.errorCode === 'PROVIDER_UNKNOWN' ? '이전 처리 결과를 확인하지 못했어요. 다시 요청하면 사용량이 추가될 수 있어요.' :
          job.errorCode === 'EMPTY_TRANSCRIPT' ? '말소리가 들리지 않았어요. 가까이에서 다시 녹음하거나 직접 입력해 주세요.' :
          job.errorCode === 'TRANSCRIPT_TOO_LONG' ? '받아쓴 글이 12,000자를 넘었어요. 나누어 녹음해 주세요.' :
          '처리하지 못했어요. 원문을 확인하거나 직접 입력해 주세요.');
        return;
      }
      const draft = job.result?.fieldSuggestion ?? '';
      setTranscript(job.result?.transcriptText ?? '');
      if (structured && !accepts(draft, 'preview')) {
        review(true);
        setMessage('입력 형식과 범위에 맞는 값을 제안하지 못했어요. 직접 입력하거나 원문을 수정해 주세요.');
        return;
      }
      setResult(draft); review(!!draft || !!job.result?.transcriptText);
    } catch {
      if (!request.signal.aborted) setMessage('요청을 확인하지 못했어요. AI 초안 기록을 확인하거나 직접 입력해 주세요.');
    } finally { if (!request.signal.aborted) setBusy(false); }
  }

  function confirm() {
    if (!field.isConnected || !supported(field) || assistKind(field) !== kind || !field.getClientRects().length || field.value !== original) {
      setMessage('입력칸이 바뀌었어요. 닫고 최신 내용을 확인해 주세요.'); return;
    }
    if (field.maxLength > 0 && result.length > field.maxLength) {
      setMessage('이 입력은 ' + field.maxLength + '자까지 가능해요.'); return;
    }
    if (!accepts(result, 'apply')) { setMessage('입력 형식과 범위를 확인해 주세요.'); return; }
    apply(field,result);
    close();
  }

  return <dialog ref={dialog} className="field-assist" aria-label="받아쓰기와 AI 입력" onCancel={close}>
    <div className="assist-heading"><h2>받아쓰기와 AI 입력</h2>
      <button type="button" className="team-text-button" onClick={close}>닫기</button></div>
    <p>{chat ? '받아쓴 글을 확인한 뒤 직접 보내세요.' :
      structured ? '날짜와 시간은 서울 기준이에요. 예를 들어 “내일 오후 3시”라고 입력해 보세요.' : '직접 말하거나 아래 문장을 다듬어 보세요.'}</p>
    {!chat && original && <p>기존 값 · {original}</p>}
    <fieldset disabled={busy} hidden={reviewing}>
      <div className="assist-voice" data-active={capturing || undefined}>
        <AudioCapture meeting={false} onCapturing={setCapturing} check={async () => ''} onAudio={value => {setAudio(value);approve(false);}} />
        {audio && <><audio src={audio} controls /><button type="button" onClick={() => {setAudio('');approve(false);}}>녹음 버리기</button></>}
      </div>
      <label>정리할 원문<textarea rows={chat ? 2 : 3} value={text}
        placeholder={chat ? '직접 입력해도 돼요.' : undefined}
        onChange={e => { setText(e.target.value); approve(false); }} /></label>
      <label className="assist-consent"><input type="checkbox" checked={consent} onChange={e => approve(e.target.checked)} />
        원문과 내 목소리를 외부 AI로 처리하는 데 동의해요. 개인 AI 기록에 최대 30일 보관돼요. 다른 사람의 대화와 민감 정보는 제외해 주세요.</label>
      {exceedsAiLimit(text.trim()) && <p role="alert">원문을 12,000자 이내로 줄여 주세요.</p>}
      <button type="button" className="team-primary" onClick={() => void generate()} disabled={capturing || !consent || (!audio && !text.trim()) || exceedsAiLimit(text.trim())}>
        {busy ? '처리 중…' : structured ? '값 제안받기' : '문장 정리하기'}</button>
    </fieldset>
    {reviewing && <button type="button" onClick={() => { review(false); setResult(''); setTranscript(''); setMessage(''); }}>원문 다시 편집</button>}
    {busy && <p role="status">창을 닫아도 이미 요청한 작업은 AI 기록에서 확인할 수 있어요.</p>}
    {message && <p role="alert">{message}</p>}
    {transcript && <><p>받아쓰기 · {transcript}</p>
      {!structured && <button type="button" className="team-secondary" onClick={() => setResult(transcript)}>받아쓴 원문 사용</button>}</>}
    {reviewing && !busy && <>
      <label>반영할 값
        {structured ? <input type={kind} placeholder={hint} value={result}
          onChange={e => { setResult(e.target.value); setMessage(''); }} /> :
          <textarea rows={3} value={result} onChange={e => setResult(e.target.value)} />}
      </label>
      {hint && <small>입력 형식은 {hint}입니다.</small>}
      <button type="button" className="team-primary" disabled={!result.trim()} onClick={confirm}>입력칸에 넣기</button>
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
