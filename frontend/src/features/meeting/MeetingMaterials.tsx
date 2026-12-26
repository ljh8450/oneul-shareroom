import { useEffect, useId, useRef, useState } from 'react';
import { addMaterial, materialKinds } from './meetingApi';
import type { Material, MaterialKind, MaterialWrite } from './meetingApi';
import { ConfirmationDialog } from '../../shared/ui/ConfirmationDialog';
import { RequestError } from '../../shared/ui/RequestError';
import { meetingPath } from '../../teamEntry';
import { useTeamAction } from '../../shared/api/useTeamRequests';
import { recordUsage } from '../entitlement/entitlementApi';

export function MaterialsPanel({ title, teamId, meetingId, accountId, items, revoke, canConfirm, checkSession, openFiles }: {
  title: string; teamId: string; meetingId?: string; accountId: string; items: Material[];
  canConfirm: boolean; checkSession: () => void;
  openFiles?: () => void;
  revoke?: (id: string, signal: AbortSignal) => Promise<void>;
}) {
  const heading = useId();
  const manualId = useId();
  const [selected, setSelected] = useState<string[]>([]);
  const [manualIds, setManualIds] = useState<string[]>([]);
  const [notice, setNotice] = useState('');
  const [askingId, setAskingId] = useState<string | null>(null);
  const manual = useRef<HTMLTextAreaElement>(null);
  const listHeading = useRef<HTMLHeadingElement>(null);
  const action = useTeamAction(checkSession);
  const chosen = items.filter(item => selected.includes(item.id));
  const manualItems = chosen.filter(item => manualIds.includes(item.id));
  const directCopy = manualItems.length ? manualItems.map(item => item.url).join('\n') : '';

  useEffect(() => {
    if (directCopy) {
      manual.current?.focus();
      manual.current?.select();
    }
  }, [directCopy]);

  async function copy() {
    const ids = chosen.map(item => item.id);
    try {
      await navigator.clipboard.writeText(chosen.map(item => item.url).join('\n'));
      setManualIds([]);
      setNotice('선택한 링크를 복사했어요.');
    } catch {
      setManualIds(ids);
      setNotice('링크를 선택했어요. 직접 복사해 주세요.');
    }
  }

  return <section className="team-card meeting-materials" aria-labelledby={heading}>
    <h2 id={heading} ref={listHeading} tabIndex={-1}>{title}</h2>
    {openFiles && <div className="team-file-shortcut">
      <span>파일은 회차 없이도 올릴 수 있어요.</span>
      <button type="button" className="team-secondary" onClick={openFiles}>팀 파일로 이동</button>
    </div>}
    {items.length ? <>
      <ul className="meeting-material-list">
        {items.map(item => <li key={item.id}>
          <div className="meeting-material-name">
            <label className="meeting-check">
              <input type="checkbox" checked={selected.includes(item.id)} onChange={event => {
                setSelected(event.target.checked ? [...selected, item.id] : selected.filter(id => id !== item.id));
                setManualIds([]);
                setNotice('');
              }} />
              <strong>{item.title}</strong>
            </label>
            <span className="team-role">{materialKinds[item.kind]}</span>
          </div>
          {item.sourceMeetingId && <p className="team-meta">최초 출처 · <a href={meetingPath(teamId, item.sourceMeetingId)}>
            {item.sourceMeetingTitle}</a></p>}
          {item.authorDisplayName && <p className="team-meta">작성자 · {item.authorDisplayName}</p>}
          <div className="meeting-inline-actions">
            <a className="team-text-link" href={item.url} target="_blank" rel="noopener noreferrer"
              aria-label={item.title + ' 원문 열기 (새 탭)'} onClick={() => {
                const context = meetingId ?? item.sourceMeetingId;
                if (canConfirm) recordUsage(accountId, 'SOURCE_OPENED', teamId, context);
              }}>원문 열기 ↗</a>
            {revoke && <button type="button" className="team-text-button team-danger-text"
              aria-label={item.title + ' 공개 철회'} onClick={() => { action.setError(null); setAskingId(item.id); }}>
              공개 철회
            </button>}
          </div>
        </li>)}
      </ul>
      <button className="team-secondary" type="button" disabled={!chosen.length} onClick={() => void copy()}>
        선택한 링크 복사{chosen.length ? ' · ' + chosen.length + '건' : ''}
      </button>
      {notice && <p className="team-meta" role="status">{notice}</p>}
      {directCopy && <div className="meeting-copy-field">
        <label htmlFor={manualId}>직접 복사할 링크</label>
        <textarea id={manualId} readOnly value={directCopy} ref={manual} rows={Math.min(manualItems.length + 1, 5)} />
      </div>}
      <details className="meeting-help">
        <summary>원문에 접근할 수 없나요?</summary>
        <p>원문 서비스에서 권한을 요청하거나, 최초 출처 회차를 확인한 뒤 자료를 올린 팀원에게 요청하세요.</p>
      </details>
    </> : <p>공개된 원문 링크가 없어요.</p>}
    {canConfirm && askingId && revoke && items.some(item => item.id === askingId)
      && <ConfirmationDialog title="이 자료의 공개를 철회할까요?"
      description="이 자료를 연결한 모든 회차와 팀 자료 목록에서 링크가 숨겨져요."
      button="공개 철회" close={() => setAskingId(null)} busy={action.busy} error={action.error} confirm={event => {
        event.preventDefault();
        void action.run(async signal => {
          await revoke(askingId, signal);
          if (signal.aborted) return;
          setAskingId(null);
          setNotice('');
          setSelected(previous => previous.filter(id => id !== askingId));
          requestAnimationFrame(() => listHeading.current?.focus());
        });
      }} />}
  </section>;
}

const emptyMaterial: MaterialWrite = { kind: 'REFERENCE', title: '', url: '' };

export function MaterialEditor({ teamId, meetingId, accountId, checkSession, onSaved, recheck }: {
  teamId: string; meetingId: string; accountId: string; checkSession: () => void;
  onSaved: (material: Material) => void; recheck: (error: unknown, signal: AbortSignal) => Promise<void>;
}) {
  const [draft, setDraft] = useState(emptyMaterial);
  const [open, setOpen] = useState(false);
  const action = useTeamAction(checkSession);
  const pending = useRef<{ body: string; key: string } | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const title = useRef<HTMLInputElement>(null);
  const kindId = useId();
  useEffect(() => { if (open) title.current?.focus(); }, [open]);

  function close() {
    setOpen(false);
    requestAnimationFrame(() => trigger.current?.focus());
  }

  if (!open) return <button type="button" className="team-secondary" ref={trigger} onClick={() => setOpen(true)}>
    원문 링크 추가
  </button>;

  return <form className="meeting-fields meeting-editor" aria-label="원문 링크 추가" onSubmit={event => {
    event.preventDefault();
    const body = { ...draft, title: draft.title.trim(), url: draft.url.trim() };
    const serialized = JSON.stringify(body);
    if (pending.current?.body !== serialized) pending.current = { body: serialized, key: crypto.randomUUID() };
    const key = pending.current.key;
    void action.run(async signal => {
      try {
        const saved = await addMaterial(teamId, meetingId, accountId, body, key, signal);
        if (signal.aborted) return;
        pending.current = null;
        setDraft(emptyMaterial);
        onSaved(saved);
        close();
      } catch (error) {
        await recheck(error, signal);
        throw error;
      }
    });
  }}>
    <fieldset className="meeting-plain" disabled={action.busy}>
      <label>자료 제목<input required ref={title} value={draft.title}
        onChange={event => setDraft({ ...draft, title: event.target.value })} /></label>
      <div className="meeting-field">
        <label htmlFor={kindId}>자료 유형</label>
        <select id={kindId} value={draft.kind} onChange={event => setDraft({ ...draft, kind: event.target.value as MaterialKind })}>
          {Object.entries(materialKinds).map(([id, label]) => <option key={id} value={id}>{label}</option>)}
        </select>
      </div>
      <label>HTTPS 원문 주소<input type="url" required value={draft.url} placeholder="https://"
        onChange={event => setDraft({ ...draft, url: event.target.value })} /></label>
      <div className="team-actions">
        <button className="team-primary">{action.busy ? '등록 중' : '자료 등록'}</button>
        <button className="team-secondary" type="button" onClick={close}>닫기</button>
      </div>
    </fieldset>
    <RequestError error={action.error} />
  </form>;
}
