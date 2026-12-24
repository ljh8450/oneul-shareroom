import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { CatalogMore, CatalogStatus } from '../AttachmentPanel';
import { fileContent, getAttachments } from '../catalogApi';
import type { FileAsset } from '../catalogApi';
import type { LiveAccess } from './LiveMeeting';
import { SeoulDate } from '../../../shared/ui/SeoulDate';
import { RequestError } from '../../../shared/ui/RequestError';
import { getFeedback, getTransfers, historyCursor, moveFeedback, postFeedback, setFeedbackStatus } from './liveMeetingApi';
import type { Anchor, Feedback, FeedbackKind, Stage, TransferTarget } from './liveMeetingApi';
import type { Material } from '../meetingApi';
import { groupFeedback, type FeedbackOrder } from './feedbackGroups';
import { TeamApiError } from '../../../shared/api/http';
import { useTeamFile } from '../../../shared/api/useTeamFile';
import { teamApiPath } from '../../team/teamApi';
import { meetingPath } from '../../../teamEntry';
import { useCatalog } from '../../../shared/api/useCatalog';
import { useTeamAction, useTeamQuery } from '../../../shared/api/useTeamRequests';

const kinds: Record<FeedbackKind, string> = { QUESTION: '질문', FEEDBACK: '피드백' };
const anchorKinds: Record<Anchor['kind'], string> = { MEETING: '회차 전체', SLIDE: '슬라이드', DOCUMENT: '자료 페이지·문단', CAPTURE: '캡처 위치' };
const targets: Record<TransferTarget, string> = { NEXT_AGENDA: '다음 안건', NEXT_PREPARATION: '다음 준비', MY_TASK: '내 할 일' };
const emptyAnchor: Anchor = {
  kind: 'MEETING', referenceId: null, versionId: null, sourceVersion: null, pageOrSlide: null, paragraph: null, x: null, y: null,
};

export function MeetingFeedbackPanel({ stage, materials, revision, canWrite, ...access }: LiveAccess & {
  stage: Stage; materials: Material[]; revision: number; canWrite: boolean;
}) {
  const { teamId, meetingId, accountId, membershipId, members, verified, leader, checkSession } = access;
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getFeedback(teamId, meetingId, cursor, signal), [teamId, meetingId]);
  const readHistory = useCallback((signal: AbortSignal) => getTransfers(teamId, meetingId, signal), [teamId, meetingId]);
  const feedback = useCatalog(read, true, checkSession, revision, historyCursor);
  const history = useTeamQuery(readHistory, true, checkSession, true, revision);
  const action = useTeamAction(checkSession);
  const [creating, setCreating] = useState(false);
  const [picked, setPicked] = useState<string[]>([]);
  const [destination, setDestination] = useState<TransferTarget>('MY_TASK');
  const [notice, setNotice] = useState('');
  const destinationId = useId();
  const transferKey = useRef<{ request: string; key: string } | null>(null);
  const currentHistory = history.result.kind === 'ready' && !history.result.refreshFailure ? history.result.data : null;
  const [order,setOrder] = useState<FeedbackOrder>('TEXT');
  const items = feedback.data?.items ?? [];
  const groups = groupFeedback(items,order);
  const enabled = verified && !action.busy;

  function toggle(ids: string[]) {
    setPicked(previous => {
      if (ids.every(id => previous.includes(id))) return previous.filter(id => !ids.includes(id));
      return [...new Set([...previous, ...ids])].slice(0, 30);
    });
  }

  return <section className="meeting-summary-block" aria-label="질문과 피드백">
    <h3 id="meeting-feedback" tabIndex={-1}>질문과 피드백</h3>
    {canWrite && !creating && <button type="button" className="team-secondary" disabled={!enabled}
      onClick={() => { setCreating(true); setNotice(''); }}>질문·피드백 남기기</button>}
    {canWrite && creating && <FeedbackComposer {...access} verified={enabled} stage={stage} materials={materials}
      close={() => setCreating(false)} saved={() => {
        setCreating(false);
        setNotice('위치와 함께 의견을 저장했어요.');
        feedback.reload();
      }} />}
    {notice && <p className="team-message" role="status">{notice}</p>}
    <CatalogStatus catalog={feedback} empty="등록된 질문이나 피드백이 없어요." />
    {items.length > 1 && <label className="meeting-field">불러온 의견 {items.length}건 정리
      <select value={order} onChange={event=>setOrder(event.target.value as FeedbackOrder)}>
        <option value="TEXT">같은 문장별</option>
        <option value="LOCATION">위치별</option>
        <option value="STATUS">해결 상태별</option>
      </select>
    </label>}
    <ul className="meeting-preparations catalog-items">
      {groups.map(({group,key,heading}) => {
        const first = group[0];
        const groupIds = group.map(item => item.id);
        const visiblePicked = groupIds.filter(id => picked.includes(id));
        return <li key={key}>
          {heading && <h4>{order === 'STATUS' ? (first.status === 'OPEN' ? '열림' : '해결됨')
            : locationLabel(first.anchor)}</h4>}
          <label className="meeting-check">
            <input type="checkbox" checked={visiblePicked.length === group.length}
              disabled={!enabled || (!visiblePicked.length && picked.length >= 30)}
              onChange={() => toggle(groupIds)} />
            <strong>{kinds[first.kind]} · {first.body}{group.length > 1 ? ' · 같은 의견 ' + group.length + '건' : ''}</strong>
          </label>
          <ul className="live-feedback-items">
            {group.map(item => <li key={item.id}>
              <div className="live-feedback-location">
                {group.length > 1 && <label className="meeting-check">
                  <input type="checkbox" checked={picked.includes(item.id)} disabled={!enabled || (picked.length >= 30 && !picked.includes(item.id))}
                    onChange={() => toggle([item.id])} aria-label={anchorKinds[item.anchor.kind] + ' 의견 선택'} />
                </label>}
                <div className="meeting-inline-actions">
                  <FeedbackLocation item={item} materials={materials} teamId={teamId} />
                  <span className="team-meta">{item.status === 'RESOLVED' ? '해결됨' : '열림'}</span>
                </div>
              </div>
              <p className="team-meta">{members.find(member => member.membershipId === item.authorMembershipId)?.displayName ?? '이전 멤버'}
                {' · '}<SeoulDate value={item.createdAt} /></p>
              {canWrite && (leader || membershipId === item.authorMembershipId) && <button type="button" className="team-text-button"
                disabled={!enabled} onClick={() => void action.run(async signal => {
                  try {
                    await setFeedbackStatus(teamId, meetingId, item.id, accountId, {
                      status: item.status === 'OPEN' ? 'RESOLVED' : 'OPEN', expectedVersion: item.version,
                    }, signal);
                    if (!signal.aborted) feedback.reload();
                  } catch (error) {
                    if (!signal.aborted && error instanceof TeamApiError && error.status === 409) feedback.reload();
                    throw error;
                  }
                })}>{item.status === 'RESOLVED' ? '다시 열기' : '해결로 표시'}</button>}
            </li>)}
          </ul>
        </li>;
      })}
    </ul>
    <CatalogMore catalog={feedback} />
    {picked.length > 0 && <form className="meeting-fields" aria-label="피드백 옮기기" onSubmit={event => {
      event.preventDefault();
      const targetMeetingId = destination === 'MY_TASK' ? null : currentHistory?.nextMeetingId ?? null;
      if (destination !== 'MY_TASK' && targetMeetingId === null) return;
      const selected = [...picked].sort();
      const request = JSON.stringify([selected, destination, targetMeetingId]);
      if (transferKey.current?.request !== request) transferKey.current = { request, key: crypto.randomUUID() };
      const { key } = transferKey.current;
      void action.run(async signal => {
        const result = await moveFeedback(teamId, meetingId, accountId, selected, destination, targetMeetingId, key, signal);
        if (signal.aborted) return;
        setPicked([]);
        setNotice('선택한 의견을 ' + targets[destination] + ' ' + result.createdIds.length + '건에 연결했어요.');
        history.reload();
      });
    }}>
      <div className="meeting-field">
        <label htmlFor={destinationId}>피드백을 옮길 곳</label>
        <select id={destinationId} value={destination} disabled={!enabled} onChange={event => setDestination(event.target.value as TransferTarget)}>
          <option value="MY_TASK">내 할 일</option>
          {leader && <option value="NEXT_AGENDA" disabled={!currentHistory?.nextMeetingId}>다음 안건</option>}
          {leader && <option value="NEXT_PREPARATION" disabled={!currentHistory?.nextMeetingId}>다음 준비</option>}
        </select>
      </div>
      {leader && !currentHistory?.nextMeetingId && <p className="team-meta">회차 마무리에서 다음 회차를 만든 뒤 팀 안건과 준비로 옮길 수 있어요.</p>}
      <div className="team-actions">
        <button className="team-primary" disabled={!enabled || (destination !== 'MY_TASK' && !currentHistory?.nextMeetingId)}>
          선택한 {picked.length}건 옮기기
        </button>
        <button className="team-text-button" type="button" onClick={() => setPicked([])}>선택 해제</button>
      </div>
    </form>}
    <RequestError error={action.error ?? (history.result.kind === 'error' ? history.result.error : history.result.kind === 'ready'
      ? history.result.refreshFailure?.error : null)} />
    {!!currentHistory?.items.length && <details className="meeting-help">
      <summary>피드백 이동 이력</summary>
      <ul className="meeting-preparations catalog-items">
        {currentHistory.items.map(item => <li key={item.feedbackId + item.target + item.destinationId}>
          <p className="meeting-summary">{item.sourceBody} · 원본 v{item.sourceVersion}</p>
          <a className="team-text-link" href={item.targetMeetingId
            ? meetingPath(teamId, item.targetMeetingId) + (item.target === 'NEXT_AGENDA' ? '#agenda-' : '#preparation-') + item.destinationId
            : '/today#task-' + item.destinationId}>{targets[item.target]} 열기</a>
        </li>)}
      </ul>
    </details>}
  </section>;
}

function locationLabel(anchor: Anchor) {
  const label = anchorKinds[anchor.kind] + (anchor.pageOrSlide ? ' · ' + anchor.pageOrSlide + (anchor.kind === 'SLIDE' ? '장' : '쪽') : '')
    + (anchor.paragraph ? ' · ' + anchor.paragraph : '') + (anchor.sourceVersion ? ' · v' + anchor.sourceVersion : '');
  return label + (anchor.x !== null && anchor.y !== null ? ' · 가로 ' + Math.round(anchor.x * 100) + '% / 세로 ' + Math.round(anchor.y * 100) + '%' : '');
}

function FeedbackLocation({ item, materials, teamId }: { item: Feedback; materials: Material[]; teamId: string }) {
  const { anchor } = item;
  const original = materials.find(material => material.id === anchor.referenceId);
  return <>
    <span>{locationLabel(anchor)}</span>
    {anchor.versionId && <a className="team-text-link" href={fileContent(anchor.versionId)} download>첨부 원본</a>}
    {original && !anchor.versionId && <a className="team-text-link"
      href={teamApiPath(teamId) + '/materials/' + encodeURIComponent(original.id) + '/open'}
      target="_blank" rel="noopener noreferrer">{original.title} 원문</a>}
  </>;
}

function FeedbackComposer({ teamId, meetingId, accountId, verified, checkSession, stage, materials, close, saved }: LiveAccess & {
  stage: Stage; materials: Material[]; close: () => void; saved: () => void;
}) {
  const [kind, setKind] = useState<FeedbackKind>('QUESTION');
  const [body, setBody] = useState('');
  const [anchor, setAnchor] = useState<Anchor>(emptyAnchor);
  const [fileId, setFileId] = useState('');
  const action = useTeamAction(checkSession);
  const id = useId();
  const pending = useRef<{ request: string; key: string } | null>(null);
  const read = useCallback((cursor: string | null, signal: AbortSignal) => getAttachments(meetingId, cursor, signal), [meetingId]);
  const needsFile = anchor.kind === 'DOCUMENT' || anchor.kind === 'CAPTURE';
  const files = useCatalog(read, needsFile, checkSession);
  const file = files.data?.items.find(item => item.id === fileId);
  const canSubmit = anchor.kind === 'MEETING' || (anchor.referenceId !== null && (anchor.kind === 'SLIDE' ? anchor.pageOrSlide !== null
    : anchor.kind === 'DOCUMENT' ? (anchor.pageOrSlide !== null || !!anchor.paragraph?.trim()) : anchor.x !== null && anchor.y !== null));

  function chooseLocation(value: Anchor['kind']) {
    setFileId('');
    setAnchor(value === 'SLIDE'
      ? { ...emptyAnchor, kind: value, referenceId: stage.materialId, sourceVersion: stage.materialVersion, pageOrSlide: stage.slideIndex }
      : { ...emptyAnchor, kind: value });
  }

  function chooseSource(value: string) {
    const file = files.data?.items.find(item => item.id === value);
    setFileId(value);
    setAnchor(previous => ({
      ...previous, referenceId: file?.rootFileId ?? (value || null), versionId: file?.id ?? null,
      sourceVersion: file?.version ?? (value ? 1 : null), x: null, y: null,
    }));
  }

  return <form className="meeting-editor" aria-label="질문·피드백 등록" onSubmit={event => {
    event.preventDefault();
    if (!canSubmit || !body.trim()) return;
    const input = { kind, body: body.trim(), anchor: { ...anchor, paragraph: anchor.paragraph?.trim() || null } };
    const request = JSON.stringify(input);
    if (pending.current?.request !== request) pending.current = { request, key: crypto.randomUUID() };
    const { key } = pending.current;
    void action.run(async signal => {
      await postFeedback(teamId, meetingId, accountId, input, key, signal);
      if (!signal.aborted) saved();
    });
  }}>
    <fieldset className="meeting-plain meeting-fields" disabled={!verified || action.busy}>
      <div className="meeting-field">
        <label htmlFor={id + '-kind'}>의견 종류</label>
        <select id={id + '-kind'} value={kind} onChange={event => setKind(event.target.value as FeedbackKind)}>
          {Object.entries(kinds).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select>
      </div>
      <div className="meeting-field">
        <label htmlFor={id + '-anchor'}>피드백 위치</label>
        <select id={id + '-anchor'} value={anchor.kind} onChange={event => chooseLocation(event.target.value as Anchor['kind'])}>
          {Object.entries(anchorKinds).map(([value, label]) => <option key={value} value={value}
            disabled={value === 'SLIDE' && !stage.materialId}>{label}</option>)}
        </select>
      </div>
      {anchor.kind === 'SLIDE' && <p className="team-meta">선택한 슬라이드 · v{anchor.sourceVersion} · {anchor.pageOrSlide}장</p>}
      {needsFile && <>
        <div className="meeting-field">
          <label htmlFor={id + '-source'}>{anchor.kind === 'CAPTURE' ? '캡처 선택' : '자료 선택'}</label>
          <select id={id + '-source'} value={fileId} required onChange={event => chooseSource(event.target.value)}>
            <option value="">선택해 주세요</option>
            {anchor.kind === 'DOCUMENT' && materials.map(item => <option key={item.id} value={item.id}>{item.title}</option>)}
            {files.data?.items.filter(item => item.kind === (anchor.kind === 'CAPTURE' ? 'CAPTURE' : 'ATTACHMENT'))
              .map(item => <option key={item.id} value={item.id}>{item.name} · v{item.version}</option>)}
          </select>
        </div>
        <CatalogMore catalog={files} />
      </>}
      {anchor.kind === 'DOCUMENT' && <div className="meeting-inline-actions">
        <label>페이지<input type="number" min={1} max={2147483647} step={1} value={anchor.pageOrSlide ?? ''}
          onChange={event => setAnchor({ ...anchor, pageOrSlide: event.target.value ? event.target.valueAsNumber : null })} /></label>
        <label>문단<input value={anchor.paragraph ?? ''} maxLength={160}
          onChange={event => setAnchor({ ...anchor, paragraph: event.target.value })} /></label>
      </div>}
      {anchor.kind === 'CAPTURE' && <>
        {file && <CapturePreview file={file} x={anchor.x} y={anchor.y} checkSession={checkSession}
          select={(x, y) => setAnchor(previous => ({ ...previous, x, y }))} />}
        <div className="meeting-inline-actions">
          <label>가로 위치 (%)<input type="number" min={0} max={100} step="any" value={anchor.x === null ? '' : Math.round(anchor.x * 10000) / 100}
            onChange={event => setAnchor({ ...anchor, x: event.target.value === '' ? null : event.target.valueAsNumber / 100 })} /></label>
          <label>세로 위치 (%)<input type="number" min={0} max={100} step="any" value={anchor.y === null ? '' : Math.round(anchor.y * 10000) / 100}
            onChange={event => setAnchor({ ...anchor, y: event.target.value === '' ? null : event.target.valueAsNumber / 100 })} /></label>
        </div>
      </>}
      <div className="meeting-field">
        <label htmlFor={id + '-body'}>의견 내용</label>
        <textarea id={id + '-body'} rows={3} maxLength={4000} required value={body} onChange={event => setBody(event.target.value)} />
      </div>
      <div className="team-actions">
        <button className="team-primary" disabled={!canSubmit || !body.trim()}>의견 등록</button>
        <button type="button" className="team-secondary" onClick={close}>닫기</button>
      </div>
    </fieldset>
    <RequestError error={action.error ?? files.error} />
  </form>;
}

function CapturePreview({ file, x, y, checkSession, select }: {
  file: FileAsset; x: number | null; y: number | null; checkSession: () => void; select: (x: number, y: number) => void;
}) {
  const readFile = useTeamFile(fileContent(file.id));
  const read = useCallback((signal: AbortSignal) => readFile(signal, file.size >= 65536), [file.size, readFile]);
  const { result } = useTeamQuery(read, true, checkSession);
  const blob = result.kind === 'ready' ? result.data : null;
  const [url, setUrl] = useState<string | null>(null);
  useEffect(() => {
    if (!blob) { setUrl(null); return; }
    const object = URL.createObjectURL(new Blob([blob], { type: file.contentType }));
    setUrl(object);
    return () => URL.revokeObjectURL(object);
  }, [blob, file.contentType]);
  return <>
    {url && blob && <div className="live-capture">
      <img src={url} alt={file.name} onClick={event => {
        const rect = event.currentTarget.getBoundingClientRect();
        select(Math.max(0, Math.min(1, (event.clientX - rect.left) / rect.width)),
          Math.max(0, Math.min(1, (event.clientY - rect.top) / rect.height)));
      }} />
      {x !== null && y !== null && <span aria-hidden="true" className="live-capture-pin" style={{ left: x * 100 + '%', top: y * 100 + '%' }} />}
    </div>}
    {result.kind === 'error' && <RequestError error={result.error} />}
  </>;
}
