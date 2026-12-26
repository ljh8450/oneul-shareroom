import { OpeningInterrupted, useOpeningPanels } from '../today/openingPanels';
import { WorkspaceRefresh } from '../../shared/api/useTeamRequests';
import { useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import type { ConsentStream } from '../meeting/live/consentStream';
import { SeoulDate, fromInputTime, toInputTime } from '../../shared/ui/SeoulDate';
import { refreshView, TeamApiError, teamErrorMessage } from '../../shared/api/http';
import { AudioCapture, InkCapture } from './AiCapture';
import type { RecordingCheck } from './recordingWatch';
import { sketchKey } from './sketchStorage';
import type { InkInput } from './AiCapture';
import type { ReadFileEntry } from '../meeting/attachmentEntry';
import { getMinutes } from '../meeting/meetingApi';
import { getFeedback } from '../meeting/live/liveMeetingApi';

import { createAiWriter, exceedsAiLimit, getConsent, getCurrentTarget, getJob, getJobStatus, getJobs, getOriginalJob, getPlannerTargets, jobsPath, kinds, pollVisible, recordingConsentPath } from './aiApi';
import type { Consent, Entry, Job, Kind, Source, Target, Value } from './aiApi';

type Props={consentStream?:ConsentStream;fileEntry:ReadFileEntry;selectedView:boolean;dataRevision?:number;previousMeetingId?:string|null;date?:string;accountId:string;meetingId?:string;teamId?:string;memberId?:string;leader?:boolean;materials?:Source[];targets?:Target[];onApplied:()=>void;openExamples?:()=>void};
const noStream = () => undefined;
const noEvents = () => noStream;
const names:Record<string,string>={TASK:'할 일',EVENT:'일정',ROUTINE:'루틴',REFLECTION:'회고',MEETING_DRAFT:'팀 초안',
  DATE:'날짜',TIME:'시각',ASSIGNEE:'담당',SCOPE:'범위',CONFLICT:'충돌',PENDING:'대기',RUNNING:'처리 중',REVIEW:'검토 가능',FAILED:'처리 실패',CANCELED:'결과 없음'};

const guidance: Record<Kind, [string, string]> = {
  PERSONAL_PLAN: ['글·메모', '메모에서 할 일과 약속, 루틴, 회고를 제안해요.'],
  PERSONAL_AUDIO: ['음성 메모', '녹음한 내용을 글로 옮기고 계획을 제안해요.'],
  INK_OR_SKETCH: ['필기·사진', '사진이나 직접 쓴 필기에서 필요한 부분을 고르세요.'],
  TEAM_AGENDA: ['안건', '함께 논의할 주제를 정리해요.'],
  TEAM_MINUTES: ['회의록', '결정 사항과 다음 할 일을 정리해요.'],
  TEAM_SLIDES: ['발표 자료', '발표할 내용을 슬라이드 순서로 정리해요.'],
  SEMANTIC_FEEDBACK: ['피드백 정리', '비슷한 질문과 의견을 묶어요.'],
  MEETING_TRANSCRIPT: ['회의 녹음', '참여자 동의를 확인한 뒤 녹음한 대화를 글로 옮겨요.'],
};

export function AiPanel(props:Props) {
  const [desktop, setDesktop] = useState(() => matchMedia('(min-width:641px)').matches);
  const visible = desktop || props.selectedView;
  const [visited, setVisited] = useState(visible);
  const panel = useRef<HTMLElement>(null);
  const [nearby, setNearby] = useState(true);
  useEffect(() => {
    if (!props.teamId || !panel.current || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(entries => {
      setNearby(entries[entries.length-1].isIntersecting);
    }, {rootMargin:'160px'});
    observer.observe(panel.current);
    return () => observer.disconnect();
  }, [props.teamId]);
  useEffect(() => {
    const media = matchMedia('(min-width:641px)');
    const resize = () => setDesktop(media.matches);
    media.addEventListener('change', resize);
    return () => media.removeEventListener('change', resize);
  }, []);
  useEffect(() => { if (visible) setVisited(true); }, [visible]);
  return <section ref={panel} className="team-card ai-review">
    <h2>{props.teamId ? '회차 AI 초안' : '개인 AI 초안'}</h2>
    {visited && <Workbench key={[props.accountId,props.memberId,props.teamId,props.meetingId].join('/')} {...props} visible={visible} nearby={nearby}/>}
  </section>;
}

function TargetPicker({ items, target, choose }: {
  items: Target[]; target: string; choose: (id: string) => void;
}) {
  const [search, setSearch] = useState('');
  const term = items.length > 5 ? search.trim().toLocaleLowerCase() : '';
  const caption = (item: Target) => names[item.resource] + ' · ' + item.title;
  const matching = items.filter(item => caption(item).toLocaleLowerCase().includes(term));
  const selected = items.find(item => item.id === target);
  return <fieldset className="ai-targets">
    <legend>어디에 적용할까요?</legend>
    <label><input type="radio" name="ai-target" checked={!target} onChange={() => choose('')} />새로 만들기</label>
    {items.length > 5 && <input type="search" aria-label="수정할 항목 찾기" placeholder="종류나 제목으로 찾기"
      value={search} onChange={event => setSearch(event.target.value)} />}
    <p className="team-meta" role="status">수정할 항목 {matching.length}개{selected && <> · 선택한 항목은 {caption(selected)}</>}</p>
    <div className="target-results">
      {matching.map(item => <label key={item.id}>
        <input type="radio" name="ai-target" checked={target === item.id}
          onChange={() => choose(item.id)} />{caption(item)}
      </label>)}
    </div>
    {term && !matching.length && <button type="button" className="team-text-button" onClick={() => setSearch('')}>
      검색 지우고 전체 보기
    </button>}
  </fieldset>;
}

function Workbench({consentStream,fileEntry,visible,nearby,dataRevision,previousMeetingId,date,accountId,teamId,meetingId,memberId,leader,materials=[],targets=[],onApplied,openExamples}:Props & {visible:boolean;nearby:boolean}) {
  const [page, setPage] = useState<'create'|'history'|'review'|'source'>('create');
  const [request, setRequest] = useState('');
  const [kind,setKind]=useState<Kind>(teamId?'TEAM_AGENDA':'PERSONAL_PLAN');
  const [additionalTargets,setAdditionalTargets]=useState<Target[]>([]);
  const allTargets=[...targets,...additionalTargets];
  const [sketchTarget,setSketchTarget]=useState('TEAM_SLIDES');
  const [text,setText]=useState(''), [approved,setApproved]=useState(false),[target,setTarget]=useState('');
  const [ink,setInk]=useState<InkInput|null>(null),[audio,setAudio]=useState<{data:string;epoch:string}|null>(null);
  const [consent,setConsent]=useState<Consent|null>(null),[entries,setEntries]=useState<Entry[]>([]);
  const [accessLost,setAccessLost]=useState(false);
  const [statusUnavailable,setStatusUnavailable]=useState(false);
  const [decisions,setDecisions]=useState<Source[]>([]);
  const [files,setFiles]=useState<Source[]>([]),[feedback,setFeedback]=useState<Source[]>([]),[sources,setSources]=useState<string[]>([]);
  const [fileError,setFileError]=useState('');
  const [job,setJob]=useState<Job|null>(null),[selected,setSelected]=useState<Record<string,Value>>({});
  const [source,setSource]=useState<Job['input']>(null);
  const [prior,setPrior]=useState('');
  const [confirmed,setConfirmed]=useState<Record<string,boolean>>({});
  const [current,setCurrent]=useState<Record<string,unknown>|null>(null);
  const [transcript,setTranscript]=useState(''),[error,setError]=useState(''),[busy,setBusy]=useState(false);
  const life=useRef(new AbortController()), activeJob=useRef('');
  const consentEpoch=useRef('');
  const recording=useRef<RecordingCheck|null>(null);
  const writeRequest = useMemo(() => createAiWriter(accountId), [accountId]);
  const agreement = recordingConsentPath(teamId, meetingId);
  const inkKey=sketchKey(accountId,memberId,meetingId);
  const panel=useOpeningPanels();
  // These two lists use plain effects. Retry only an interrupted handoff,
  // after the same workspace has actually passed the next session check.
  const {workspaceRevision}=useContext(WorkspaceRefresh);
  const [interrupted,setInterrupted]=useState<number|null>(null);
  const resumed=interrupted!==null && workspaceRevision>interrupted;
  function initialFailure(error:unknown) {
    if (error instanceof OpeningInterrupted) setInterrupted(workspaceRevision);
    else setError(teamErrorMessage(error));
  }
  useEffect(()=>{
    if (!date) return;
    const ctrl = new AbortController();
    void panel('targets',ctrl.signal,()=>getPlannerTargets(date,ctrl.signal),date,accountId)
      .then(items => { if (!ctrl.signal.aborted) setAdditionalTargets(items); })
      .catch(e => { if (!ctrl.signal.aborted) initialFailure(e); });
    return () => ctrl.abort();
  },[date,dataRevision,panel,accountId,resumed]);
  useEffect(()=>{
    const ctrl=new AbortController();life.current=ctrl;
    return ()=>ctrl.abort();
  },[teamId,meetingId,agreement,date,previousMeetingId,accountId]);
  useEffect(()=>{
    const ctrl=new AbortController();
    const read = () => getJobs(teamId,meetingId,ctrl.signal);
    const jobs = teamId || meetingId ? read() : panel('jobs',ctrl.signal,read,date,accountId);
    void Promise.all([jobs.then(items=>{if (!ctrl.signal.aborted) setEntries(items);}),
      teamId && previousMeetingId && getMinutes(teamId,previousMeetingId,ctrl.signal).then(p=>{
        const decision=p?.blocks.find(b=>b.title==='결정');setDecisions(p && decision?[{id:p.id,title:decision.body}]:[]);}),
      teamId && getFeedback(teamId,meetingId!,null,ctrl.signal).then(v=>setFeedback(v.items.map(f=>({id:f.id,title:f.body}))))])
      .catch(e=>{if(!ctrl.signal.aborted) initialFailure(e);});
    return ()=>ctrl.abort();
  },[teamId,meetingId,agreement,date,previousMeetingId,panel,accountId,resumed]);
  function forget() {
    setPrior(''); setSource(null);
    setStatusUnavailable(false);
    activeJob.current='';
    writeRequest.clear();
    setJob(null); setAudio(null); setTranscript(''); setConfirmed({}); setSelected({});
    setCurrent(null); setApproved(false); setPage('create');
  }
  function updateConsent(value: Consent | null) {
    if (recording.current && (!value?.ready || value.epoch!==recording.current.epoch)) recording.current.stop();
    setConsent(value);
    const changed = consentEpoch.current && consentEpoch.current !== value?.epoch;
    consentEpoch.current = value?.epoch ?? '';
    if (!value?.ready || changed) {
      setAudio(null);
      if (job?.kind === 'MEETING_TRANSCRIPT') forget();
    }
  }
  // Only a healthy stream replaces frequent passive reads. A change, a lost
  // connection or a transcript operation triggers a separate authenticated check.
  const [consentFocused,setConsentFocused] = useState(false);
  const snapshot = consentStream?.snapshot ?? noStream;
  const hint = useSyncExternalStore(consentStream?.subscribe ?? noEvents, snapshot);
  const [checked,setChecked] = useState(hint);
  const lastRead = useRef(hint);
  const pendingConsent = checked!==hint;
  const passive = !accessLost && !audio && kind!=='MEETING_TRANSCRIPT' && job?.kind!=='MEETING_TRANSCRIPT';
  const idle = passive && !consentFocused && !job;
  const offscreen = !pendingConsent && idle && !nearby && !!consent && !consent.allowed && !consent.ready;
  const delay = hint?.healthy && passive ? 120_000 : idle ? 30_000 : 2_000;
  const [refreshConsent,setRefreshConsent] = useState(false);
  useEffect(() => {
    if (!teamId || !visible || busy || hint?.denied) return;
    if (offscreen) {
      setRefreshConsent(true);
      return;
    }
    // Only the same polling loop can reuse a confirmed display. Reconnection,
    // room switches and stream invalidations all start with a complete read.
    let previous: Consent | undefined;
    return pollVisible(delay, async signal => {
      const live=recording.current;
      // Only the periodic display read can be redundant. Stream invalidations,
      // opt-ins, reviews and the recorder's own checks always read fresh state.
      if (live && lastRead.current===hint && job?.kind!=='MEETING_TRANSCRIPT'
          && performance.now()-live.last<1900) return;
      const value = await refreshView(agreement, signal, accountId, previous,
        value => [value.policyVersion, value.epoch, value.allowed, value.ready].join(':'));
      if (!signal.aborted && hint===snapshot()) {
        previous = value;
        lastRead.current=hint;
        setChecked(hint);
        setRefreshConsent(false);
        setAccessLost(false);
        updateConsent(value);
        if (delay===30_000 && (value.allowed || value.ready)) return 2_000;
      }
    }, error => {
      previous = undefined;
      if (hint!==snapshot()) return;
      // Hide the workbench until the next consent check. A transient outage
      // should not discard local edits when the same epoch is still authorized.
      setAccessLost(true);
      if (error instanceof TeamApiError && [401,403,404].includes(error.status)) {
        updateConsent(null);
        forget();
        setInk(null);
      }
    });
  }, [agreement,accountId,teamId,visible,busy,job?.kind,delay,offscreen,hint,snapshot]);
  async function toggleConsent() {
    if (!consent) return;
    if (!consent.allowed) {
      // Another tab or a roster change can invalidate the displayed opt-in.
      const current = await getConsent(agreement,life.current.signal);
      if (hint!==snapshot() || current.epoch!==consent.epoch || current.allowed || current.policyVersion!==consent.policyVersion) {
        if (hint===snapshot()) updateConsent(current);
        setError('녹음 동의 상태가 바뀌었어요. 다시 확인해 주세요.');
        return;
      }
    }
    const updated = await send<Consent>(agreement,'PUT',{
      allowed:!consent.allowed, policyVersion:consent.policyVersion,
    });
    // A concurrent withdrawal must not be undone by a late opt-in response.
    if (hint===snapshot() || !updated.allowed) updateConsent(updated);
  }
  useEffect(() => {
    setFiles([]);
    setFileError('');
    if (!visible) return;
    const ctrl = new AbortController();
    void fileEntry('ai', ctrl.signal).then(({items}) => {
      if (!ctrl.signal.aborted) setFiles(items.filter(f => ['text/plain','image/jpeg','image/png'].includes(f.contentType))
        .map(f => ({id: f.id, title: f.name})));
    }).catch(e => { if (!ctrl.signal.aborted) setFileError(teamErrorMessage(e)); });
    return () => ctrl.abort();
  }, [visible, fileEntry]);

  function show(value:Job) {
    setPrior('');
    setStatusUnavailable(false);
    if (activeJob.current !== value.id) {
      setPage('review');
      setApproved(false);
    }
    if (value.input?.deleted) {
      setSource(null);
      setPage(current => current === 'source' ? 'review' : current);
      setAudio(null);
      writeRequest.clear();
    }
    activeJob.current=value.id;setCurrent(null);setConfirmed({});setJob(value);setSelected({});setTranscript(value.result?.transcriptText??'');
    const {id,kind,status,createdAt}=value;
    setEntries(list=>[{id,kind,status,createdAt},...list.filter(i=>i.id!==id)]);
  }
  useEffect(()=>{
    if (!job || !visible || busy || job.status==='CANCELED') return;
    const pending = ['PENDING','RUNNING'].includes(job.status);
    if (!pending && job.kind !== 'MEETING_TRANSCRIPT') return;
    const id=job.id;
    return pollVisible(pending ? 1000 : 3000, async signal => {
      const next=await getJobStatus(id,signal);
      if (signal.aborted || activeJob.current!==id) return;
      setStatusUnavailable(false);
      if (next.status==='CANCELED') {
        forget();
        setEntries(list=>list.map(item=>item.id===id ? {...item,status:next.status} : item));
        return;
      }
      if (next.status===job.status && next.inputDeleted===!!job.input?.deleted) return;
      if (['PENDING','RUNNING'].includes(next.status)) {
        show({...job,status:next.status,result:null,input:next.inputDeleted ? null : job.input});
        return;
      }
      const detail=await getJob(id,signal,accountId);
      if (!signal.aborted && activeJob.current===id) show(detail);
    },error=>{
      if (activeJob.current===id) {
        if (error instanceof TeamApiError && [401,403,404].includes(error.status)) {
          forget();
          setError('작업 접근 권한을 다시 확인해 주세요.');
        } else {
          setStatusUnavailable(true);
        }
      }
    });
  },[job?.id,job?.status,job?.kind,job?.input?.deleted,visible,busy]);
  async function run(action:()=>Promise<void>) {
    if(busy) return;setBusy(true);setError('');
    try{await action();}catch(e){
      if(e instanceof TeamApiError && [401,403,404].includes(e.status)) forget();
      if(e instanceof TeamApiError && e.status===409 && activeJob.current && !life.current.signal.aborted) {
        try {setCurrent(await getCurrentTarget(activeJob.current,life.current.signal));}catch{setCurrent(null);}
      }
      if(!life.current.signal.aborted) setError(e instanceof TeamApiError && e.status===409?
      '최신 편집과 충돌했어요. 현재 항목을 확인하고 새 초안을 요청해 주세요.':teamErrorMessage(e));}
    finally{if(!life.current.signal.aborted)setBusy(false);}
  }
  function send<T>(url: string, method: string, body?: unknown) {
    return writeRequest<T>(url, method, life.current.signal, body);
  }
  const transcriptChanged = !!job?.result?.transcriptText && transcript.trim() !== job.result.transcriptText.trim();
  const canRegenerate = !!job && !busy && !!transcript.trim() && !exceedsAiLimit(transcript)
    && !job.applications.length && !job.input?.deleted;
  const ids=(list:Source[])=>list.filter(s=>sources.includes(s.id)).map(s=>s.id);
  const openJob=async(id:string)=>show(await getJob(id,life.current.signal,accountId));
  // A separate read keeps review edits and the consent/status checks alive.
  // Cancel immediately on navigation, deletion, account change or withdrawal.
  useEffect(()=>{
    setSource(null);
    if (page!=='source' || !job?.input || job.input.deleted) return;
    const ctrl=new AbortController();
    const id=job.id;
    setError('');
    void getOriginalJob(id,ctrl.signal,accountId).then(detail=>{
      if (ctrl.signal.aborted || activeJob.current!==id) return;
      if (detail.id!==id || !detail.input || detail.input.deleted) {
        if (detail.id===id) show(detail); else forget();
        setPage('review');
        setError('작업 원본을 더 이상 볼 수 없어요.');
        return;
      }
      setSource(detail.input);
    }).catch(error=>{
      if (ctrl.signal.aborted || activeJob.current!==id) return;
      if (error instanceof TeamApiError && [401,403,404].includes(error.status)) forget();
      else setPage('review');
      setError(teamErrorMessage(error));
    });
    return ()=>ctrl.abort();
  },[page,job?.id,job?.input?.deleted,accountId]);
  const jobPath=jobsPath+'/'+job?.id;
  function sourcesList(list:Source[],label:string) {
    return list.length>0 && <fieldset><legend>{label}</legend>{list.map(s=><label key={s.id}><input type="checkbox" checked={sources.includes(s.id)}
      onChange={e=>setSources(a=>e.target.checked?[...a,s.id]:a.filter(id=>id!==s.id))}/>{s.title}</label>)}</fieldset>;
  }
  const formats=(teamId?['TEAM_AGENDA',...(leader?['TEAM_MINUTES','MEETING_TRANSCRIPT']:[]),'TEAM_SLIDES','SEMANTIC_FEEDBACK','INK_OR_SKETCH']:
    ['PERSONAL_PLAN','PERSONAL_AUDIO','INK_OR_SKETCH']) as Kind[];
  const message = [text.trim(), request.trim() && (text.trim() ? '요청 · ' : '') + request.trim()].filter(Boolean).join('\n\n');
  const targetMissing = !!target && !allTargets.some(t => t.id === target);
  const missing = !message && !audio && !ink && !ids([...decisions,...materials,...files,...feedback]).length;
  const checkingConsent = refreshConsent || pendingConsent;
  const cannotSubmit = busy || targetMissing || missing || exceedsAiLimit(message) || !approved
    || (kind==='INK_OR_SKETCH' && !ink) || (kind==='MEETING_TRANSCRIPT' && (!consent?.ready || checkingConsent));
  async function submitDraft(confirmedId?:string) {
    const result=await writeRequest.draft(life.current.signal,{kind,teamId:teamId??null,meetingId:meetingId??null,text:message,
      previousDecisionId:ids(decisions)[0]??null,assetIds:ids(files),feedbackIds:ids(feedback),sourceMaterialIds:ids(materials),externalConsent:approved,
      ...(kind==='INK_OR_SKETCH'?{...ink,sketchTarget:teamId?sketchTarget:null}:{}),audio:audio?.data??null,recordingEpoch:audio?.epoch??consent?.epoch,
      targetId:target||null,targetResource:allTargets.find(t=>t.id===target)?.resource}, confirmedId);
    if (result.job) show(result.job);
    else setPrior(result.prior);
  }
  function examples(kind: Kind) {
    if (!teamId || !openExamples || !['TEAM_AGENDA','TEAM_SLIDES'].includes(kind)) return null;
    return <div>
      <button type="button" className="team-secondary" disabled={busy} onClick={openExamples}>AI 없이 회의 준비 문서로 이동</button>
      <p className="team-meta">‘{kind==='TEAM_AGENDA' ? '회의 문서 만들기' : '발표자료 인터뷰'}’에서 예시 초안을 만들 수 있어요. 이곳의 입력은 옮기지 않아요.</p>
    </div>;
  }
  if(accessLost || hint?.denied) return <p role="alert">회차 접근 권한을 확인해 주세요.</p>;
  const hideTranscript = pendingConsent && job?.kind==='MEETING_TRANSCRIPT';
  return <div className="ai-workbench">
    <div className="ai-pages" role="group" aria-label="AI 초안 메뉴">
      <button type="button" aria-pressed={page==='create'} onClick={()=>setPage('create')}>새 초안</button>
      <button type="button" aria-pressed={page==='history'} onClick={()=>setPage('history')}>요청 기록 {entries.length}</button>
      {job && <button type="button" aria-pressed={page==='review'} onClick={()=>setPage('review')}>결과 검토</button>}
    </div>
    {error && <p className="team-error" role="alert">{error}</p>}
    {fileError && <p className="team-error" role="alert">{fileError}</p>}
    <div className="ai-compose" hidden={page!=='create'} onChangeCapture={()=>setPrior('')}>
    <div>
      <h3>{teamId ? '무엇을 만들까요?' : '어떻게 입력할까요?'}</h3>
      <div className="ai-formats" role="group" aria-label="초안 종류">
        {formats.map(k=><button type="button" key={k} data-kind={k} aria-pressed={kind===k}
          onClick={()=>{if(k!==kind){setKind(k);setInk(null);setAudio(null);setApproved(false);}}}>{guidance[k][0]}</button>)}
      </div>
      <p className="team-meta">{guidance[kind][1]}</p>
      {examples(kind)}
    </div>
    {teamId && <fieldset><legend>회의 녹음·전사 동의</legend>
      <p>이 회차의 모든 활성 멤버가 동의하면 팀장이 녹음할 수 있습니다. 외부 AI가 전사하며 원본과 결과는 최대 30일 보관합니다. 철회하면 이 회차의 녹음·전사 작업을 폐기합니다.</p>
      <p>{checkingConsent?'동의 상태를 확인하고 있어요.':consent?.ready?'모두 동의했어요.':'참가자 동의를 기다리고 있어요.'}</p>
      <button disabled={busy || !consent || (!consent.allowed && checkingConsent)} onFocus={()=>setConsentFocused(true)} onBlur={()=>setConsentFocused(false)}
        onClick={()=>void run(toggleConsent)}>{consent?.allowed?'녹음 동의 철회':'이 회차 녹음에 동의'}</button></fieldset>}
    {kind==='INK_OR_SKETCH' && <>{teamId && <label>스케치 용도 <select value={sketchTarget} onChange={e=>setSketchTarget(e.target.value)}>
      <option value="TEAM_SLIDES">발표</option>{leader && <option value="TEAM_MINUTES">회의록</option>}</select></label>}
      <InkCapture key={inkKey} storageKey={inkKey} onInput={setInk}/></>}
    {visible && page==='create' && (kind==='PERSONAL_AUDIO' || (leader && kind==='MEETING_TRANSCRIPT')) && <>
      <AudioCapture key={kind} meeting={kind==='MEETING_TRANSCRIPT'}
        watch={kind==='MEETING_TRANSCRIPT'?{path:agreement,viewer:accountId,current:recording}:undefined} check={async()=>{
        if(kind==='PERSONAL_AUDIO') return '';
        if (!leader) throw Error();
        const c=await getConsent(agreement+'?record=1',life.current.signal,accountId);
        if(!c.ready || !c.allowed || !c.epoch) throw Error();
        return c.epoch;
      }} onAudio={(data,epoch)=>setAudio({data,epoch})}/>
      {audio && !pendingConsent && <><audio controls src={audio.data}/><button onClick={()=>setAudio(null)}>녹음 원본 버리기</button></>}</>}
    <label>원문 · 정리할 내용
      <textarea rows={3} value={text} placeholder={teamId ? '회의 메모나 참고할 내용을 붙여 넣으세요.' : '예) 금요일 오후 3시 독서 모임. 목요일까지 질문 두 개 준비'}
        onChange={e=>setText(e.target.value)}/></label>
    <label>AI에게 부탁할 일 (선택)
      <textarea rows={2} value={request} placeholder={teamId ? '예) 결정한 내용과 논의할 내용을 나눠 줘' : '예) 약속과 준비할 일을 따로 만들어 줘'}
        onChange={e=>setRequest(e.target.value)}/></label>
    {exceedsAiLimit(message) && <p role="alert">원문과 요청을 합쳐 12,000자 이내로 줄여 주세요.</p>}
    {ids(files).length>0 && <p className="team-meta">텍스트 첨부는 UTF-8 파일당 12,000자까지 사용할 수 있어요.</p>}
    {allTargets.length > 0 && <TargetPicker key={date} items={allTargets} target={target}
      choose={id => { setTarget(id); setApproved(false); }} />}
    {sourcesList(decisions,'이전 회의록의 결정')}{sourcesList(materials,'참고 자료')}{sourcesList(files,teamId?'참고할 회차 파일':'참고할 내 파일')}{sourcesList(feedback,'참고할 질문·피드백')}
    <label><input type="checkbox" checked={approved} onChange={e=>setApproved(e.target.checked)}/>선택한 원본의 외부 AI 처리에 동의합니다. 작업은 최대 30일 보관됩니다.</label>
    {targetMissing && <p role="alert">변경 대상이 사라졌어요. <button type="button" onClick={()=>setTarget('')}>새로 만들기</button></p>}
    <p className="team-meta">{missing ? '내용을 입력하거나 원본을 선택하세요.' : '결과를 검토한 뒤 직접 선택한 변경만 적용돼요.'}</p>
    {prior ? <div>
      <p role="status">같은 입력으로 접수한 작업이 있어요. 새로 요청하면 외부 AI 사용량이 추가돼요.</p>
      <button type="button" disabled={busy} onClick={()=>void run(async()=>{await openJob(prior);setPage('review');})}>이전 작업 확인</button>
      <button type="button" disabled={cannotSubmit} onClick={()=>void run(()=>submitDraft(prior))}>동의하고 새 초안 요청</button>
    </div> : <button className="team-primary" disabled={cannotSubmit}
      onClick={()=>void run(()=>submitDraft())}>초안 요청</button>}
    </div>
    {page==='history' && <div className="ai-history">
      <h3>이전에 요청한 초안</h3>
      <p className="team-meta">{entries.length ? '항목을 누르면 결과를 검토하거나 적용한 변경을 되돌릴 수 있어요.' : '아직 요청한 초안이 없어요. 새 초안에서 시작하세요.'}</p>
      {entries.map(e=><button className="team-secondary" key={e.id} disabled={busy}
        onClick={()=>void run(async()=>{await openJob(e.id);setPage('review');})}>
        <span>{kinds[e.kind]}{e.createdAt && <small><SeoulDate value={e.createdAt}/></small>}</span>{names[e.status]}</button>)}
    </div>}
    {job && statusUnavailable && <p role="status">연결이 불안정해요. 작업 상태를 다시 확인하면 편집을 이어갈 수 있어요.</p>}
    {hideTranscript && <p role="status">녹음 동의를 다시 확인하고 있어요.</p>}
    {job && !hideTranscript && !statusUnavailable && (page==='review' || page==='source') && <section aria-label="초안 검토"><h3>{job.input?.fieldAssist==='document' ? '문서 수정 요청' : kinds[job.kind]} · {names[job.status]}</h3>
      {page==='review' && job.result?.fieldSuggestion && <p>입력 제안 · {job.result.fieldSuggestion}</p>}
      {page==='review' && job.status==='REVIEW' && !job.result?.fieldSuggestion && <p className="team-meta">적용할 제안만 체크하세요. 내용을 고친 뒤 적용하거나 나중에 되돌릴 수 있어요.</p>}
      {job.input && !job.input.deleted && <button disabled={busy} className="team-text-button" onClick={()=>setPage(page==='source'?'review':'source')}>
        {page==='source'?'결과로 돌아가기':'사용한 원본 보기'}</button>}
      {page==='source' && !source ? <p role="status">원본을 확인하고 있어요.</p> :
      page==='source' && source && !job.input?.deleted ? <div className="ai-source"><p>{source.text}</p>
        {source.fieldAssist==='document' && <p>수정 요청 · {source.editInstruction}</p>}
        {source.audio && <audio controls src={source.audio}/>}
        {source.image && <figure><figcaption>AI 분석용 필기 이미지</figcaption><img style={{maxWidth:'100%'}} alt="AI 분석용 필기" src={source.image}/></figure>}
        {source.photo && <figure><figcaption>보관한 사진 원본</figcaption><img style={{maxWidth:'100%'}} alt="사진 원본" src={source.photo}/></figure>}
        {source.ink && <a download="strokes.json" href={'data:application/json;charset=utf-8,'+encodeURIComponent(source.ink)}>원본 획 내려받기</a>}
        {source.sources?.map(s=><p key={s.id}>{s.url?<a href={s.url} rel="noreferrer">{s.title}</a>:s.body||s.name}</p>)}
        {source.area && <p>선택 영역 · 가로 {Math.round(source.area.width*100)}%, 세로 {Math.round(source.area.height*100)}%</p>}
        <button disabled={busy} onClick={()=>void run(async()=>{await send(jobPath+'/input','DELETE');await openJob(job.id);})}>작업 원본 삭제</button></div> : <>
      {!job.result && job.status==='REVIEW' && <p>저장된 제안이 없어요.</p>}
      {job.status==='FAILED' && <><p>{job.errorCode==='DAILY_API_LIMIT'?'오늘의 AI 호출 한도에 도달했어요. 서울 시간 자정 이후 다시 시도해 주세요.':
        job.errorCode==='PROVIDER_UNKNOWN'?'이전 처리 결과를 확인하지 못했어요. 다시 시도하면 사용량이 추가될 수 있어요.':
        job.errorCode==='EMPTY_TRANSCRIPT'?'말소리를 확인하지 못했어요. 가까이에서 다시 녹음해 주세요.':
        job.errorCode==='TRANSCRIPT_TOO_LONG'?'받아쓴 글이 12,000자를 넘었어요. 나누어 녹음해 주세요.':
        job.errorCode==='PROVIDER_UNCONFIGURED'?'AI 연결을 확인할 수 없어요. 운영자에게 문의한 뒤 다시 시도해 주세요.':'원본 접근과 공급자 연결 상태를 확인해 주세요.'}</p>
        <button disabled={busy} onClick={()=>void run(async()=>show(await send<Job>(jobPath+'/retry','POST',{})))}>같은 작업 다시 시도</button>
        {examples(job.kind)}</>}
      {job.result && <>
        {job.result.transcriptText && <><label>전사 수정 <textarea readOnly={busy || job.applications.length>0 || job.input?.deleted} value={transcript} onChange={e=>setTranscript(e.target.value)}/></label>
          {exceedsAiLimit(transcript) && <p role="alert">전사를 12,000자 이내로 줄여 주세요.</p>}
          {transcriptChanged && <p role="status">아래 제안은 수정 전 전사를 기준으로 만들었어요. 수정한 전사로 다시 제안해 주세요.</p>}
          <button disabled={!transcriptChanged || !canRegenerate} onClick={()=>void run(async()=>show(await send<Job>(jobPath+'/retry','POST',{correctedTranscript:transcript})))}>수정한 전사로 다시 제안</button>
          {!transcriptChanged && canRegenerate && <details key={job.id}>
            <summary>같은 전사로 새 제안 받기</summary>
            <p>현재 제안을 교체하고 AI 사용량을 추가로 써요. 녹음은 다시 보내지 않아요.</p>
            <button type="button" onClick={()=>void run(async()=>show(await send<Job>(jobPath+'/retry','POST',{correctedTranscript:transcript})))}>전사를 외부 AI에 보내고 새 제안 요청</button>
          </details>}</>}
        {job.result.clusters.map((c,i)=><p key={i}>{c.label} · {c.feedbackIds.map(id=>feedback.find(f=>f.id===id)?.title??'확인할 수 없는 의견').join(', ')}</p>)}
        {job.result.proposals.map(p=>{
          const value=selected[p.id]??p.after;
          function change(key:string,v:string) {setConfirmed(c=>({...c,[p.id]:false}));setSelected(all=>({...all,[p.id]:{...value,[key]:v||null}}));}
          return <fieldset key={p.id} disabled={transcriptChanged || job.applications.some(a=>a.appliedChangeIds.includes(p.id))}><legend>{names[p.resource]}{p.action==='REMOVE'?' 삭제':p.action==='UPDATE'?' 수정':' 추가'}{job.applications.some(a=>a.appliedChangeIds.includes(p.id))?' · 적용 이력 있음':''}</legend>
            <label><input type="checkbox" checked={!!selected[p.id]} onChange={e=>{setConfirmed(c=>({...c,[p.id]:false}));const next={...selected};if(e.target.checked)next[p.id]={...p.after};else delete next[p.id];setSelected(next);}}/>{p.after.title}</label>
            {p.action==='REMOVE' && <p>적용하면 선택한 항목과 연결된 개인 알림을 해제합니다. 되돌리면 항목을 복원합니다.</p>}
            {p.before && <p>변경 전 · {p.before.title} · {p.before.plannedDate||p.before.startsAt||'예정일 없음'} · 원래 기한 {p.before.dueAt||'없음'}</p>}
            {p.evidence && <blockquote>{p.evidence}</blockquote>}
            {p.needsConfirmation.length>0 && <label><input type="checkbox" disabled={!selected[p.id]} checked={!!confirmed[p.id]} onChange={e=>setConfirmed(all=>({...all,[p.id]:e.target.checked}))}/>{p.needsConfirmation.map(c=>names[c]).join(', ')} 값을 확인했어요</label>}
            {Object.entries({title:'제목',note:'내용',...('decision' in p.after?{decision:'회의록에 추가할 결정'}:{}),...(p.resource==='TASK'?{plannedDate:'예정일',dueAt:'마감 시각'}:{}),
              ...(p.resource==='EVENT'?{startsAt:'시작 시각'}:{}),...(p.resource==='REFLECTION'?{plannedDate:'회고 날짜'}:{})}).map(([k,label])=>
              <label key={k}>{label}{['startsAt','dueAt'].includes(k)
                ? <input type="datetime-local" disabled={!selected[p.id]}
                    value={value[k] && Number.isFinite(Date.parse(String(value[k]))) ? toInputTime(String(value[k])) : ''}
                    onChange={e=>change(k,fromInputTime(e.target.value) ?? '')}/>
                : <input disabled={!selected[p.id]} type={k==='plannedDate'?'date':'text'}
                    value={String(value[k]??'')} onChange={e=>change(k,e.target.value)}/>}</label>)}
            {p.resource==='TASK' && p.before && <label><input type="checkbox" disabled={!selected[p.id]} checked={String(value.isCompleted)==='true'} onChange={e=>setSelected(all=>({...all,[p.id]:{...value,isCompleted:e.target.checked}}))}/>완료</label>}
            {p.resource==='ROUTINE' && p.before && <label>진행 상태 <select disabled={!selected[p.id]} value={String(value.routineStatus??'PENDING')} onChange={e=>change('routineStatus',e.target.value)}><option value="PENDING">예정</option><option value="DONE">완료</option><option value="SKIPPED">건너뜀</option></select></label>}
            {p.resource==='ROUTINE' && !p.before && <label>반복 <select disabled={!selected[p.id]} value={String(value.repeat??'DAILY')} onChange={e=>change('repeat',e.target.value)}><option value="DAILY">매일</option><option value="WEEKDAYS">평일</option></select></label>}
          </fieldset>;
        })}
        <button disabled={busy || transcriptChanged || !Object.keys(selected).length || job.result.proposals.some(p=>selected[p.id] && p.needsConfirmation.length>0 && !confirmed[p.id])} onClick={()=>void run(async()=>{
          await send(jobPath+'/applications','POST',{items:job.result!.proposals.filter(p=>selected[p.id]).map(p=>({changeId:p.id,expectedVersion:p.expectedVersion,editedValue:selected[p.id],confirmed:!!confirmed[p.id]}))});
          await openJob(job.id);onApplied();
        })}>선택한 변경 적용</button> <button disabled={busy} onClick={()=>void run(async()=>{await send(jobPath+'/result','DELETE');await openJob(job.id);})}>생성 결과 삭제</button></>}
      {job.applications.map((a,i)=><p key={a.id}>적용 {i+1} · {a.undoneAt?'되돌림':<button disabled={busy} onClick={()=>void run(async()=>{
        await send(jobPath+'/applications/'+a.id+'/undo','POST');await openJob(job.id);onApplied();})}>되돌리기</button>}</p>)}
      {current && <div><h4>현재 저장된 값</h4><p>{String(current.title??'')} · 버전 {String(current.version)}</p>
        <p>{[current.plannedDate,current.dueAt,current.startsAt,current.note,current.memo].filter(Boolean).map(String).join(' · ')}</p>
        {job.status==='REVIEW' && !job.applications.length && !job.input?.deleted && <button disabled={busy}
          onClick={()=>void run(async()=>show(await send<Job>(jobPath+'/retry','POST',{refreshTarget:true})))}>최신 값의 외부 처리에 동의하고 다시 제안</button>}</div>}
    </>}
    </section>}
  </div>;
}
