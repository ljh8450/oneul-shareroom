import { useEffect, useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { MobileIcon } from '../../MobileIcon';
import { useTeamFile } from '../../shared/api/useTeamFile';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { RequestError } from '../../shared/ui/RequestError';

export type SharedFile = { name: string; size: number; contentType: string };
const kinds = [
  { label: '사진', accept: '.jpg,.jpeg,.png,.webp', path: 'M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2ZM3 17l6-6 4 4 3-3 5 5M16 7a1 1 0 1 0 .01 0Z' },
  { label: '동영상', accept: '.mp4,.m4v,.mov', path: 'M5 5h10a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2ZM17 10l5-3v10l-5-3' },
  { label: '오디오', accept: '.mp3,.wav,.m4a', path: 'M9 17V6l11-3v12M9 10l11-3M9 17a3 3 0 1 1-6 0 3 3 0 1 1 6 0ZM20 15a3 3 0 1 1-6 0 3 3 0 1 1 6 0Z' },
  { label: '파일', accept: '.pdf,.txt,.md,.csv,.json', path: 'M5 3h9l5 5v13H5ZM14 3v6h5M9 13h6M9 17h4' },
];
function icon(index: number) {
  return <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor"
    strokeWidth="1.7" strokeLinejoin="round" strokeLinecap="round" aria-hidden="true"><path d={(kinds[index] ?? kinds[3]).path}/></svg>;
}
function size(bytes: number) {
  return bytes < 1024 ? bytes + ' B' : bytes < 1048576 ? Math.ceil(bytes / 1024) + ' KiB' : (bytes / 1048576).toFixed(1) + ' MiB';
}
function category(name: string) {
  const ext = name.substring(name.lastIndexOf('.')).toLowerCase();
  return kinds.findIndex(k => k.accept.split(',').includes(ext));
}

export function ChatExtras({ disabled, file, change, preview, togglePreview, assist, tools }: {
  disabled: boolean; file: File | null; change: (file: File | null) => void;
  preview: boolean; togglePreview: () => void; assist?: () => void; tools?: ReactNode;
}) {
  const [expanded, setExpanded] = useState(false);
  const [error, setError] = useState('');
  const picker = useRef<HTMLInputElement>(null);
  const button = useRef<HTMLButtonElement>(null);
  const panel = useRef<HTMLDivElement>(null);
  const id = useId();
  // An attachment validation error belongs to the current editable draft only.
  useEffect(() => {
    if (disabled) setError('');
  }, [disabled]);
  useEffect(() => {
    if (!expanded) return;
    function outside(event: Event) {
      if (event.target instanceof Node && !panel.current?.contains(event.target) && !button.current?.contains(event.target))
        setExpanded(false);
    }
    function escape(event: KeyboardEvent) {
      if (event.key !== 'Escape' || event.isComposing) return;
      event.preventDefault();
      event.stopPropagation();
      setExpanded(false);
      button.current?.focus();
    }
    document.addEventListener('pointerdown', outside);
    document.addEventListener('focusin', outside);
    document.addEventListener('keydown', escape, true);
    return () => {
      document.removeEventListener('pointerdown', outside);
      document.removeEventListener('focusin', outside);
      document.removeEventListener('keydown', escape, true);
    };
  }, [expanded]);
  function choose(selected?: File) {
    if (!selected) return;
    change(null);
    if (!selected.size || selected.size > 10 * 1024 * 1024) {
      setError('내용이 있는 10 MiB 이하의 파일을 선택해 주세요.');
    } else if (!picker.current!.accept.split(',').includes(selected.name.slice(selected.name.lastIndexOf('.')).toLowerCase())) {
      setError('다음 형식으로 선택해 주세요. ' + picker.current!.accept.replaceAll('.', '').split(',').join(', '));
    } else {
      setError('');
      change(selected);
    }
  }
  return <>
    <button type="button" ref={button} className="chat-plus" aria-label="첨부 및 도구" title="첨부 및 도구"
      aria-expanded={expanded} aria-controls={id} disabled={disabled}
      onClick={() => { setExpanded(!expanded); setError(''); }}><MobileIcon name="plus" /></button>
    <input type="file" ref={picker} hidden onChange={event => {
      choose(event.currentTarget.files?.[0]);
      event.currentTarget.value = '';
    }}/>
    {expanded && <div id={id} ref={panel} className="chat-extras" role="group" aria-label="첨부 및 도구">
      <div className="chat-file-types">
        {kinds.map(({ label, accept }, index) => <button type="button" key={label} disabled={disabled}
          onClick={() => {
            const input = picker.current!;
            input.accept = accept;
            input.click();
            setExpanded(false);
          }}><span>{icon(index)}</span>{label}</button>)}
      </div>
      <div className="chat-extra-links">
        {assist && <button type="button" className="chat-link" aria-haspopup="dialog" disabled={disabled}
          onClick={() => { setExpanded(false); assist(); }}>
          <MobileIcon name="microphone" />받아쓰기 · AI
        </button>}
        <button type="button" className="chat-link" aria-pressed={preview}
          onClick={() => { setExpanded(false); togglePreview(); }}>
          <span aria-hidden="true">M↓</span>{preview ? '미리보기 닫기' : '마크다운 미리보기'}
        </button>
        {tools}
      </div>
      <small>메시지당 파일 1개 · 최대 10 MiB</small>
    </div>}
    {error && <div className="chat-file-error" role="alert">{error}</div>}
    {file && <div className="chat-file-ready">
      {icon(category(file.name))}
      <span>{file.name}</span><small>{size(file.size)}</small>
      <button type="button" aria-label="첨부 취소" disabled={disabled} onClick={() => { change(null); setError(''); }}>×</button>
    </div>}
  </>;
}

function download(url: string, name: string) {
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
}

export function ChatFileCard({ file, path, checkSession }: {
  file: SharedFile; path: string; checkSession: () => void;
}) {
  const action = useTeamAction(checkSession);
  const readFile = useTeamFile(path);
  const [view, setView] = useState<{ url: string; reduced: boolean } | null>(null);
  const url = view?.url;
  const media = file.contentType.split('/')[0];
  const viewable = ['image', 'video', 'audio'].includes(media);
  const dialog = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const current = dialog.current;
    if (!url || !current) return;
    current.showModal();
    return () => { current.close(); URL.revokeObjectURL(url); };
  }, [url]);
  return <>
    <button className="chat-file-card" type="button" disabled={action.busy}
      aria-label={file.name + (viewable ? ' 열기' : ' 내려받기')}
      onClick={() => void action.run(async signal => {
        const preview = file.size >= 65536 && ['image/jpeg', 'image/png'].includes(file.contentType);
        const bytes = await readFile(signal, preview);
        if (signal.aborted) return;
        const objectUrl = URL.createObjectURL(bytes.slice(0, bytes.size, file.contentType));
        if (viewable) setView({ url: objectUrl, reduced: preview && bytes.type.startsWith('image/') });
        else {
          download(objectUrl, file.name);
          setTimeout(() => URL.revokeObjectURL(objectUrl), 1000);
        }
      })}>
      {icon(category(file.name))}
      <span><strong>{file.name}</strong><small>{size(file.size)} · {action.busy ? '불러오는 중' : viewable ? '열기' : '내려받기'}</small></span>
      <MobileIcon name="download"/>
    </button>
    {!view && action.error != null && <RequestError error={action.error}/>}
    {view && <dialog className="team-dialog chat-media" ref={dialog} aria-label="첨부 미리보기"
      onCancel={event => { event.preventDefault(); setView(null); }}>
      <div className="chat-media-heading"><strong>{file.name}</strong>
        <button type="button" className="chat-close" aria-label="첨부 미리보기 닫기" onClick={() => setView(null)}>×</button>
      </div>
      {media === 'image' ? <img alt={file.name} src={url}/> :
        media === 'video' ? <video src={url} controls playsInline/> : <audio src={url} controls/>}
      {action.error != null && <RequestError error={action.error}/>}
      <button className="team-secondary" type="button" disabled={action.busy} onClick={() => {
        if (!view.reduced) return download(view.url, file.name);
        void action.run(async signal => {
          const original = await readFile(signal);
          if (signal.aborted) return;
          const href = URL.createObjectURL(original);
          download(href, file.name);
          setTimeout(() => URL.revokeObjectURL(href), 1000);
        });
      }}>{action.busy ? '불러오는 중' : '원본 내려받기'}</button>
    </dialog>}
  </>;
}
