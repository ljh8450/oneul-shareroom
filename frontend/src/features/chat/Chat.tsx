import { InstantCall } from '../meeting/live/InstantCall';
import { useMemo, useEffect, useEffectEvent, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { readTeamJson, TeamApiError, write } from '../../shared/api/http';
import { withTimeout } from '../../shared/api/session';
import { pendingWrite } from '../../shared/api/pendingWrite';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { useCatalog, type CatalogPage } from '../../shared/api/useCatalog';
import { RequestError } from '../../shared/ui/RequestError';
import { FieldReview } from '../ai/FieldAssistant';
import { planRead, refreshInbox } from '../notice/InboxBadge';
import { RichText } from '../RichText';
import { NoticeBubble } from './NoticeBubble';
import { TeamInvitationCard, type InvitationStatus } from '../team/FriendInvites';
import { ChatExtras, ChatFileCard, type SharedFile } from './ChatFiles';
import { roomHistory } from './roomHistory';
import { useChatSocket } from './useChatSocket';

type Space = '친구 채팅' | '팀 채팅' | '통화 채팅';
type Message = { id: string; sequence: number; mine: boolean; name: string; body: string; createdAt: string;
  file?: SharedFile | null; invitationStatus?: InvitationStatus | null };
type ThreadProps = {
  space: Space; title: string; audience: string; checkSession: () => void;
  read: (cursor: string | null, signal: AbortSignal) => Promise<CatalogPage<Message>>;
  poll?: ReturnType<typeof roomHistory<Message>>;
  path: string; accountId: string;
  close: () => void; revision?: number; readOnly?: boolean; paused?: boolean;
  onRead?: (messageId: string) => void;
  onDraftChange?: (hasDraft: boolean) => void;
  tools?: ReactNode; noticeAction?: { disabled: boolean; select: (id: string) => void }; notice?: ReactNode;
};
const cursorOf = (item: Message) => String(item.sequence);
const time = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', hour: 'numeric', minute: '2-digit' });
const day = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', year: 'numeric', month: 'long', day: 'numeric' });

export function ChatButton({ label, open }: { label: string; open: () => void }) {
  function launch() {
    const dock = document.querySelector<HTMLDialogElement>('dialog.chat-dock[open]');
    if (!dock) return open();
    const restore = dock.querySelector<HTMLButtonElement>('.chat-minimize[aria-expanded="false"]');
    if (restore) restore.click();
    else (dock.querySelector<HTMLElement>('.chat-editor textarea') ??
      dock.querySelector<HTMLElement>('.chat-close:last-child'))?.focus({ preventScroll:true });
  }
  return <button className="chat-launch" type="button" onClick={launch}>
    <MobileIcon name="chat" />{label}
  </button>;
}

// A compact non-modal window keeps desktop call controls accessible.
// On phones use a modal above the keyboard without unmounting the active call.
export function ChatDock({ close, label, children, inline = false }: {
  close: () => void; label: string; children: ReactNode; inline?: boolean;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const box = ref.current!;
    const mobile = matchMedia('(max-width: 640px)');
    const view = window.visualViewport;
    // With collapsed browser bars Android Chrome can report a visual viewport
    // taller than the space above the keyboard. Resize the layout for this modal only.
    const viewport = document.querySelector<HTMLMetaElement>('meta[name="viewport"]');
    const original = viewport?.content;
    function resizeForKeyboard(active: boolean) {
      if (!viewport || !original) return;
      const content = active ? original + ', interactive-widget=resizes-content' : original;
      if (viewport.content !== content) viewport.content = content;
    }
    function size() {
      box.style.setProperty('--chat-height', (view?.height ?? innerHeight) + 'px');
      box.style.setProperty('--chat-top', (view?.offsetTop ?? 0) + 'px');
    }
    const deferred = new MutationObserver(display);
    function display() {
      resizeForKeyboard(mobile.matches);
      size();
      deferred.disconnect();
      if (box.open && box.matches(':modal') === mobile.matches) return;
      // Reopening the dock above an active recording or call would hide its controls.
      // Wait for the overlay to close or unmount, including after another rotation.
      if (box.open && Array.from(document.querySelectorAll('dialog:modal')).some(dialog => dialog !== box)) {
        deferred.observe(document.body, { subtree:true, childList:true, attributeFilter:['open'] });
        return;
      }
      const focused = document.activeElement;
      const feed = box.querySelector<HTMLElement>('.chat-feed');
      const top = feed?.scrollTop;
      if (box.open) box.close();
      if (mobile.matches) box.showModal();
      else box.show();
      if (focused instanceof HTMLElement && box.contains(focused)) focused.focus({ preventScroll:true });
      if (feed && top !== undefined) feed.scrollTop = top;
    }
    display();
    view?.addEventListener('resize', size);
    view?.addEventListener('scroll', size);
    mobile.addEventListener('change', display);
    return () => {
      deferred.disconnect();
      box.close();
      resizeForKeyboard(false);
      mobile.removeEventListener('change', display);
      view?.removeEventListener('resize', size);
      view?.removeEventListener('scroll', size);
    };
  }, []);
  return <dialog ref={ref} className={inline ? 'friend-conversation' : 'chat-dock'} aria-label={label}
    onCancel={event => { if (event.target === event.currentTarget) close(); }}
    onKeyDown={event => {
      if (inline || !(event.target instanceof Element) || event.target.closest('dialog') !== event.currentTarget) return;
      if (event.key === 'Escape' && !event.nativeEvent.isComposing) { event.preventDefault(); close(); }
    }}>{children}</dialog>;
}

export async function readForViewer<T>(path: string, viewer: string, signal: AbortSignal) {
  const data = await readTeamJson<T & { viewer: string }>(path, signal);
  if (data.viewer !== viewer) throw new TeamApiError(401, 'AUTH_REQUIRED');
  return data;
}

export function Room({ space, title, audience, accountId, path, close, checkSession, onRead, onDraftChange, paused }: {
  space: '팀 채팅' | '친구 채팅'; title: string; audience: string; accountId: string;
  path: string; close: () => void; checkSession: () => void; onRead?: ThreadProps['onRead'];
  onDraftChange?: ThreadProps['onDraftChange']; paused?: boolean;
}) {
  const poll = useMemo(() => roomHistory<Message>((query, signal) =>
    withTimeout(signal, 20_000, child => readForViewer<CatalogPage<Message>>(path + query, accountId, child))),
    [path, accountId]);
  return <ChatThread key={accountId + path} read={poll.read}
    {...{ space, title, audience, close, checkSession, poll, path, accountId, onRead, onDraftChange, paused }} />;
}

// Opening a room or fetching history alone does not mean a message was seen.
function useSeenMessage(event: string | undefined, accountId: string, checkSession: () => void, onRead: ThreadProps['onRead']) {
  const message = useRef<HTMLDivElement>(null);
  const acknowledged = useRef('');
  const pending = useRef<{ id: string; start: number; timer: number; receipt: ReturnType<typeof planRead> } | null>(null);
  const verify = useEffectEvent(checkSession);
  const flush = useEffectEvent(() => {
    const seen = pending.current;
    if (!seen) return;
    clearTimeout(seen.timer);
    pending.current = null;
    acknowledged.current = seen.id;
    const accept = seen.receipt.start();
    void write('/api/interactions/read-chat/' + encodeURIComponent(seen.id), accountId, AbortSignal.timeout(10_000),
      { method: 'POST', keepalive: true, headers: { 'X-Inbox-Count': '1' } }).then(response => {
      accept(response);
      if (response.headers.get('X-Inbox-Viewer') === accountId) onRead?.(seen.id);
    }).catch(error => {
      // Do not acknowledge an unseen replacement on failure. Reopening the room can retry.
      if (error instanceof TeamApiError && error.status === 401) verify();
      else refreshInbox();
    }).finally(seen.receipt.finish);
  });
  useEffect(() => {
    const hidden = () => { if (document.hidden) flush(); };
    document.addEventListener('visibilitychange', hidden);
    return () => {
      document.removeEventListener('visibilitychange', hidden);
      flush();
    };
  }, []);
  useEffect(() => {
    const node = message.current;
    if (!event) flush();
    if (!node || !event || acknowledged.current === event || !window.IntersectionObserver) return;
    let visible = false;
    let observing = true;
    const read = () => {
      if (!visible || !observing || document.hidden || pending.current?.id === event || acknowledged.current === event) return;
      // Only the latest actually seen event can clear this room's notification. Coalesce
      // consecutive views for 6s, cap the wait at 12s, and flush on hide, minimize or close.
      const now = performance.now();
      const start = pending.current?.start ?? now;
      clearTimeout(pending.current?.timer);
      const receipt = pending.current?.receipt ?? planRead(accountId);
      pending.current = { id: event, start, receipt, timer: window.setTimeout(flush, Math.min(6000, start + 12_000 - now)) };
    };
    const threshold = Math.min(.5, 24 / Math.max(1, node.offsetHeight));
    const observer = new IntersectionObserver(entries => {
      visible = entries[entries.length - 1].intersectionRatio >= threshold;
      read();
    }, { threshold });
    observer.observe(node);
    document.addEventListener('visibilitychange', read);
    return () => {
      observing = false;
      observer.disconnect();
      document.removeEventListener('visibilitychange', read);
    };
  }, [event]);
  return message;
}

export function ChatThread({ space, title, audience, read, poll, path, accountId, checkSession, close,
  revision, readOnly, paused, tools, noticeAction, notice, onRead, onDraftChange }: ThreadProps) {
  const [tick, refresh] = useState(0);
  // Coalesce meeting revisions while history is loading, without starving a slow request.
  const [accepted, accept] = useState(revision);
  const catalog = useCatalog(read, true, checkSession, accepted ?? tick, cursorOf);
  useEffect(() => {
    if (!catalog.checking && accepted !== revision) accept(revision);
  }, [catalog.checking, accepted, revision]);
  const [text, setText] = useState('');
  const [file, setFile] = useState<File | null>(null);
  const [preview, setPreview] = useState(false);
  const [assistField, setAssistField] = useState<HTMLTextAreaElement | null>(null);
  const [failedWhileTyping, setFailedWhileTyping] = useState(false);
  const [recovered, setRecovered] = useState<'same' | 'expired' | null>(null);
  const [unread, setUnread] = useState(false);
  const [minimized, minimize] = useState(false);
  const action = useTeamAction(checkSession);
  const pending = useRef<{ text: string; file: File | null; key: string; discard?: () => void } | null>(null);
  const feed = useRef<HTMLUListElement>(null);
  const input = useRef<HTMLTextAreaElement>(null);
  const follow = useRef(true);
  const previous = useRef<{ latest?: string; first?: string; height: number }>({ height: 0 });
  const items = catalog.data?.items ?? [];
  const incoming = paused || minimized ? undefined : items.find(item => !item.mine)?.id;
  const visibleMessage = useSeenMessage(incoming, accountId, checkSession, onRead);
  const latest = items[0]?.id;
  const first = items.at(-1)?.id;
  const closed = catalog.error instanceof TeamApiError && [401,403,404].includes(catalog.error.status);
  const pendingPush = useRef(false);
  const active = !paused && !minimized && !closed;
  const { healthy, sent } = useChatSocket(path, accountId, active && !!catalog.data, catalog.checking, poll,
    page => catalog.update(() => page), catalog.reload, checkSession);

  useEffect(() => {
    if (revision !== undefined || !active) return;
    const update = () => {
      pendingPush.current = false;
      if (!document.hidden) refresh(value => value + 1);
    };
    const resume = () => {
      if (document.hidden) return;
      pendingPush.current = false;
      // useSession rechecks the account and refreshes the workspace on return.
      // Invalidate the delta cursor without racing that check with another GET.
      if (poll) poll.reset();
      else update();
    };
    const retry = catalog.error instanceof TeamApiError ? catalog.error.retrySeconds ?? 0 : 0;
    const delay = catalog.error ? Math.max(6000, retry * 1000) : poll?.delay() ?? 2400;
    let timer: number | undefined;
    const schedule = () => {
      clearTimeout(timer);
      if (catalog.checking || document.hidden) return;
      timer = window.setTimeout(update, pendingPush.current && !catalog.error ? 100 : Math.min(delay, 2_147_483_647));
    };
    // Coalesce pushes, including ones received during a read. Local read acknowledgements
    // emit a separate window event and must never trigger another room query.
    const pushed = (event: MessageEvent) => {
      if (healthy || event.data !== 'inbox-changed' || document.hidden || catalog.error || pendingPush.current) return;
      pendingPush.current = true;
      schedule();
    };
    schedule();
    if (poll) navigator.serviceWorker?.addEventListener?.('message', pushed);
    document.addEventListener('visibilitychange', resume);
    return () => {
      clearTimeout(timer);
      if (poll) navigator.serviceWorker?.removeEventListener?.('message', pushed);
      document.removeEventListener('visibilitychange', resume);
    };
  }, [poll, revision, active, healthy, catalog.checking, catalog.error, tick]);

  function bottom() {
    follow.current = true;
    if (feed.current) feed.current.scrollTop = feed.current.scrollHeight;
    setUnread(false);
  }
  useLayoutEffect(() => {
    const list = feed.current;
    if (!list) return;
    const observer = new ResizeObserver(() => {
      if (list.clientHeight && follow.current) bottom();
    });
    observer.observe(list);
    return () => observer.disconnect();
  }, []);
  useEffect(() => {
    if (!minimized && matchMedia('(min-width: 641px) and (pointer: fine)').matches)
      input.current?.focus({ preventScroll: true });
  }, [minimized]);
  useLayoutEffect(() => {
    const list = feed.current;
    if (!list || !latest) return;
    const old = previous.current;
    if (follow.current || !old.latest) bottom();
    else {
      if (first !== old.first && latest === old.latest) list.scrollTop += list.scrollHeight - old.height;
      if (latest !== old.latest) setUnread(true);
    }
    previous.current = { latest, first, height: list.scrollHeight };
  }, [latest, first]);
  useLayoutEffect(() => {
    const field = input.current;
    if (!field) return;
    field.style.height = 'auto';
    field.style.height = Math.min(104, field.scrollHeight + 2) + 'px';
    if (follow.current) bottom();
  }, [text, preview]);

  const busy = !catalog.data || paused || action.busy;
  const disabled = busy || failedWhileTyping || !!recovered;
  const hasDraft = !!text.trim() || !!file;
  useEffect(() => {
    onDraftChange?.(hasDraft);
    return () => onDraftChange?.(false);
  }, [hasDraft, onDraftChange]);
  const textLength = text.length > 1750 ? Array.from(text).length : text.length;
  const tooLong = textLength > 2000;
  const assist = () => setAssistField(input.current);
  function submit(retryPrevious = false) {
    if (busy || readOnly || (!retryPrevious && (!hasDraft || failedWhileTyping || recovered || tooLong))) return;
    if (!retryPrevious) {
      if (pending.current?.text !== text || pending.current.file !== file)
        pending.current = { text, file, key: crypto.randomUUID() };
      if (!file) input.current?.focus({ preventScroll: true });
      setText('');
      setFile(null);
      setPreview(false);
    }
    if (!pending.current) return;
    const draft = pending.current;
    void action.run(async signal => {
      let messageId: string | null;
      let body: FormData | string;
      if (draft.file) {
        body = new FormData();
        body.set('file', draft.file);
        body.set('body', draft.text);
      } else body = JSON.stringify({ body: draft.text });
      try {
        const intent = await pendingWrite(accountId, path, draft.text, draft.key, draft.file);
        if (signal.aborted) return;
        const changed = intent.key !== draft.key;
        draft.key = intent.key;
        draft.discard = intent.complete;
        // After a reload identical text can be either a retry or a new reply.
        // Wait for a choice before sending either request.
        if (intent.recovered || (retryPrevious && changed)) {
          setFailedWhileTyping(false);
          setRecovered(intent.recovered ? 'same' : 'expired');
          return;
        }
        setRecovered(null);
        const response = await write(draft.file ? path + '/files' : path, accountId, signal, {
          method: 'POST', headers: { 'Idempotency-Key': intent.key }, body,
        });
        messageId = response.headers.get('X-Chat-Message');
        intent.complete();
      } catch (error) {
        if (!signal.aborted) {
          // Do not overwrite the next message if the user has already started typing.
          if (input.current?.value) setFailedWhileTyping(true);
          else {
            setFailedWhileTyping(false);
            setText(draft.text);
            setFile(draft.file);
          }
        }
        throw error;
      }
      if (signal.aborted) return;
      pending.current = null;
      setFailedWhileTyping(false);
      follow.current = true;
      sent(messageId);
    });
  }

  return <section className="chat-thread" data-minimized={minimized || undefined} aria-label={space === '통화 채팅' ? '회차 채팅' : space}>
    <div className="chat-head">
      <span className="chat-symbol"><MobileIcon name="chat" /></span>
      <div><small>{space}</small><h2 title={title}>{title}</h2></div>
      {space !== '친구 채팅' && <button type="button" className="chat-close chat-minimize"
        aria-label={minimized ? '채팅 펼치기' : '채팅 접기'} aria-expanded={!minimized} onClick={() => minimize(!minimized)}>
        <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true" stroke="currentColor" fill="none" strokeWidth="2">
          {minimized ? <rect x="5" y="5" width="14" height="14" rx="2"/> : <path d="M5 16h14"/>}
        </svg>
      </button>}
      <button type="button" className="chat-close" onClick={close} aria-label="채팅 닫기">
        <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true"><path d="m6 6 12 12M6 18 18 6" stroke="currentColor" strokeWidth="2" strokeLinecap="round"/></svg>
      </button>
    </div>
    <div className="chat-audience">{audience}
      {space === '친구 채팅' && !closed && <InstantCall title="1:1 통화" room={path.slice(0, -5)}
        peerName={() => title} {...{accountId,checkSession}} />}
    </div>
    <div className="chat-stream">
      <ul className="chat-feed" ref={feed} aria-label="대화 내역" aria-live="polite" aria-relevant="additions"
        onScroll={event => {
          const list = event.currentTarget;
          follow.current = list.scrollHeight - list.scrollTop - list.clientHeight < 36;
          if (follow.current) setUnread(false);
        }}>
        {catalog.data?.nextCursor && <li className="chat-system"><button type="button" className="chat-link"
          disabled={catalog.checking} onClick={() => { follow.current = false; catalog.loadMore(); }}>이전 메시지 더 보기</button></li>}
        {closed ? <li className="chat-system" role="alert">이 대화에 더 이상 접근할 수 없어요.</li>
          : catalog.error != null ? <li className="chat-system"><RequestError error={catalog.error} />
            <button type="button" className="chat-link" onClick={catalog.reload}>다시 불러오기</button></li>
          : !catalog.data ? <li className="chat-system">대화를 불러오는 중이에요.</li>
          : !items.length && <li className="chat-system chat-empty"><MobileIcon name="chat" />
            {readOnly ? '남겨진 대화가 없어요.' : '첫 메시지를 남겨 보세요.'}</li>}
        {items.slice().reverse().map((item, index, ordered) => {
          const date = new Date(item.createdAt);
          const previous = ordered[index - 1];
          const newDay = !previous || day.format(date) !== day.format(new Date(previous.createdAt));
          const content = <>
            {item.file && <ChatFileCard file={item.file} path={path + '/files/' + encodeURIComponent(item.id)} checkSession={checkSession}/>}
            {item.file?.name !== item.body && <RichText text={item.body} />}
          </>;
          return <li key={item.id} className={'chat-line' + (item.mine ? ' mine' : '')}>
            {newDay && <span className="chat-date">{day.format(date)}</span>}
            {!item.mine && <strong className="chat-author">{item.name}</strong>}
            <div className="chat-message" ref={incoming === item.id ? visibleMessage : undefined}>
              {space === '친구 채팅' && item.invitationStatus
                ? <TeamInvitationCard {...{accountId, checkSession}} id={item.id} body={item.body} mine={item.mine}
                    status={item.invitationStatus} />
                : noticeAction
                ? <NoticeBubble text={item.body} disabled={noticeAction.disabled} select={() => noticeAction.select(item.id)}>{content}</NoticeBubble>
                : <div className="chat-bubble">{content}</div>}
              <div className="chat-meta">
                <time dateTime={item.createdAt} title={day.format(date)}>{time.format(date)}</time>
              </div>
            </div>
          </li>;
        })}
      </ul>
      {unread && <button className="chat-unread" type="button" onClick={bottom}>새 메시지 ↓</button>}
    </div>
    {notice && <div className="chat-notice">{notice}</div>}
    {recovered && pending.current && !readOnly && !closed && <div className="chat-retry" role="group" aria-label="같은 메시지 확인">
      <span>{recovered === 'same' ? '같은 내용의 전송 결과를 확인하지 못했어요.' : '이전 요청의 재시도 시간이 지났어요.'}</span>
      <span>{pending.current.file?.name || pending.current.text}</span>
      {recovered === 'same' && <button type="button" className="chat-link" disabled={busy}
        onClick={() => submit(true)}>이전 요청 재시도</button>}
      <button type="button" className="chat-link" disabled={busy} onClick={() => {
        if (!pending.current) return;
        pending.current.discard?.();
        pending.current.key = crypto.randomUUID();
        setRecovered(null);
        submit(true);
      }}>새로 보내기</button>
      <button type="button" className="chat-link" disabled={busy} onClick={() => {
        pending.current?.discard?.();
        pending.current = null;
        setRecovered(null);
      }}>버리기</button>
    </div>}
    {failedWhileTyping && pending.current && <div className="chat-retry">
      <span>보내지 못한 메시지 · {pending.current.file?.name || pending.current.text}</span>
      <button type="button" className="chat-link" disabled={busy} onClick={() => submit(true)}>다시 보내기</button>
      <button type="button" className="chat-link" disabled={busy} onClick={() => {
        pending.current?.discard?.();
        pending.current = null;
        setFailedWhileTyping(false);
        action.setError(null);
      }}>이전 메시지 버리기</button>
    </div>}
    {action.error != null && <div className="chat-error">
      {file && action.error instanceof TeamApiError && action.error.code === 'FILE_TYPE_UNSUPPORTED'
        ? <p role="alert" className="team-message team-error">파일 형식이나 내용이 올바르지 않아요. +에서 다른 파일을 선택해 주세요.</p>
        : <RequestError error={action.error} />}
    </div>}
    {!readOnly && !closed && <form className="chat-compose" onSubmit={e => {e.preventDefault(); submit();}}>
      {tooLong && <p className="team-message team-error" role="alert">채팅은 공백을 포함해 2,000자까지 보낼 수 있어요.</p>}
      {preview && !tooLong && <div className="chat-preview">{text ? <RichText text={text}/> : '메시지를 입력하면 서식을 확인할 수 있어요.'}</div>}
      <div className="chat-editor">
        <ChatExtras disabled={!!disabled} file={file} change={value => {
          setFile(value); action.setError(null);
        }} preview={preview} togglePreview={() => setPreview(!preview)} assist={hasDraft ? assist : undefined} tools={tools}/>
        <textarea ref={input} data-manual-assist rows={1} aria-label="채팅 메시지" aria-invalid={tooLong} placeholder="메시지 입력" title="Shift + Enter 줄바꿈"
          value={text} onChange={e => setText(e.target.value)}
          onKeyDown={e => {
            if (e.key !== 'Enter' || e.shiftKey || e.nativeEvent.isComposing || e.keyCode === 229) return;
            if (!e.ctrlKey && !e.metaKey && matchMedia('(pointer: coarse)').matches) return;
            e.preventDefault();
            submit();
          }}/>
        <span className="chat-send-status" role="status">{action.busy && '메시지 보내는 중'}</span>
        {action.busy
          ? <span className="chat-sending" aria-hidden="true"><span className="spinner" /></span>
          : hasDraft
          ? <button type="submit" disabled={disabled || tooLong} aria-label="채팅 보내기" title="채팅 보내기" className="chat-send">
              <svg viewBox="0 0 24 24" width="23" height="23" fill="none" stroke="currentColor" strokeWidth="2"
                strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="M21 3 3 10l7.5 3.5L14 21 21 3Zm0 0L10.5 13.5"/></svg>
            </button>
          : <button type="button" className="chat-mic" disabled={disabled} aria-label="받아쓰기 · AI" title="받아쓰기 · AI"
              aria-haspopup="dialog" onClick={assist}><MobileIcon name="microphone" /></button>}
      </div>
      {textLength > 1750 && <div className="chat-count">{textLength} / 2000</div>}
    </form>}
    {assistField && !readOnly && !closed && <FieldReview chat accountId={accountId} field={assistField}
      close={() => { setAssistField(null); requestAnimationFrame(() => input.current?.focus({ preventScroll: true })); }}/>}
    {readOnly && <div className="chat-audience">취소된 회차는 대화만 볼 수 있어요.</div>}
  </section>;
}
