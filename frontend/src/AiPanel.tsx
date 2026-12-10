import { useEffect, useRef, useState } from 'react';
import { readTeamJson, TeamApiError, teamErrorMessage, write } from './shared/api/http';
import { AudioCapture, InkCapture } from './AiCapture';
import type { InkInput } from './AiCapture';
import { getAttachments } from './features/meeting/catalogApi';
import { getMinutes } from './features/meeting/meetingApi';
import { getFeedback } from './features/meeting/live/liveMeetingApi';

export const kinds = {PERSONAL_PLAN:'메모에서 개인 계획',PERSONAL_AUDIO:'음성 메모',INK_OR_SKETCH:'필기·스케치',TEAM_AGENDA:'안건 초안',
  TEAM_MINUTES:'회의록 초안',TEAM_SLIDES:'발표 초안',SEMANTIC_FEEDBACK:'유사 피드백 묶기',MEETING_TRANSCRIPT:'회의 녹음·전사'} as const;
type Kind=keyof typeof kinds;
type Source={id:string;title:string};
type Target=Source & {resource:'TASK'|'EVENT'|'ROUTINE'|'REFLECTION'};
type Value={title:string;[key:string]:string|boolean|null};
type Proposal={id:string;evidence?:string;action:string;resource:string;expectedVersion:number|null;before:Value|null;after:Value;needsConfirmation:string[]};
type App={id:string;undoneAt:string|null;appliedChangeIds:string[]};
type Entry={id:string;kind:Kind;status:string};
type Job=Entry & {input: {sources?:{id:string;name?:string;title?:string;body?:string;url?:string}[];text?:string;audio?:string;photo?:string;image?:string;ink?:string;deleted?:boolean;
  feedbackIds?:string[];assetIds?:string[];sourceMaterialIds?:string[];area?:{x:number;y:number;width:number;height:number}} | null;
  result:{proposals:Proposal[];transcriptText?:string;clusters:{label:string;feedbackIds:string[]}[]}|null;errorCode?:string;applications:App[]};
type Consent={ready:boolean;allowed:boolean;epoch:string;policyVersion:string};
type Props={dataRevision?:number;previousMeetingId?:string|null;date?:string;accountId:string;meetingId?:string;teamId?:string;memberId?:string;leader?:boolean;materials?:Source[];targets?:Target[];onApplied:()=>void};
const names:Record<string,string>={TASK:'할 일',EVENT:'일정',ROUTINE:'루틴',REFLECTION:'회고',MEETING_DRAFT:'팀 초안',
  DATE:'날짜',TIME:'시각',ASSIGNEE:'담당',SCOPE:'범위',CONFLICT:'충돌',PENDING:'대기',RUNNING:'처리 중',REVIEW:'검토 가능',FAILED:'처리 실패',CANCELED:'결과 없음'};

export function AiPanel(props:Props) {
  const [open,setOpen]=useState(false);
  return <details className="team-card ai-review" onToggle={e=>setOpen(e.currentTarget.open)}>
    <summary>{props.teamId?'회차 AI 초안과 녹음 동의':'개인 AI 초안'}</summary>
    {open && <Workbench {...props}/>}</details>;
}

function Workbench({dataRevision,previousMeetingId,date,accountId,teamId,meetingId,memberId,leader,materials=[],targets=[],onApplied}:Props) {
  const [kind,setKind]=useState<Kind>(teamId?'TEAM_AGENDA':'PERSONAL_PLAN');
  const [additionalTargets,setAdditionalTargets]=useState<Target[]>([]);
  const allTargets=[...targets,...additionalTargets];
  const [sketchTarget,setSketchTarget]=useState('TEAM_SLIDES');
  const [text,setText]=useState(''), [approved,setApproved]=useState(false),[target,setTarget]=useState('');
  const [ink,setInk]=useState<InkInput|null>(null),[audio,setAudio]=useState<{data:string;epoch:string}|null>(null);
  const [consent,setConsent]=useState<Consent|null>(null),[entries,setEntries]=useState<Entry[]>([]);
  const [decisions,setDecisions]=useState<Source[]>([]);
  const [files,setFiles]=useState<Source[]>([]),[feedback,setFeedback]=useState<Source[]>([]),[sources,setSources]=useState<string[]>([]);
  const [job,setJob]=useState<Job|null>(null),[selected,setSelected]=useState<Record<string,Value>>({});
  const [confirmed,setConfirmed]=useState<Record<string,boolean>>({});
  const [current,setCurrent]=useState<Record<string,unknown>|null>(null);
  const [transcript,setTranscript]=useState(''),[error,setError]=useState(''),[busy,setBusy]=useState(false);
  const life=useRef(new AbortController()), keys=useRef(new Map<string,string>()), activeJob=useRef('');
  const path='/api/ai/jobs', agreement='/api/teams/'+teamId+'/meetings/'+meetingId+'/recording-consent/me';
  const scope=teamId?'?'+new URLSearchParams({teamId,meetingId:meetingId!}):'';
  const inkKey=['shareroom.ink',accountId,memberId,meetingId].join('.');
  useEffect(()=>{
    if (!date) return;
    const ctrl = new AbortController();
    void readTeamJson<Target[]>('/api/ai/planner-targets?date='+date,ctrl.signal)
      .then(items => { if (!ctrl.signal.aborted) setAdditionalTargets(items); })
      .catch(e => { if (!ctrl.signal.aborted) setError(teamErrorMessage(e)); });
    return () => ctrl.abort();
  },[date,dataRevision]);
  useEffect(()=>{
    const ctrl=new AbortController();life.current=ctrl;
    void Promise.all([readTeamJson<Entry[]>(path+scope,ctrl.signal).then(setEntries),
      getAttachments(meetingId??null,null,ctrl.signal).then(v=>setFiles(v.items.filter(f=>['text/plain','image/jpeg','image/png'].includes(f.contentType)).map(f=>({id:f.id,title:f.name})))),
      teamId && previousMeetingId && getMinutes(teamId,previousMeetingId,ctrl.signal).then(p=>{
        const decision=p?.blocks.find(b=>b.title==='결정');setDecisions(p && decision?[{id:p.id,title:decision.body}]:[]);}),
      teamId && getFeedback(teamId,meetingId!,null,ctrl.signal).then(v=>setFeedback(v.items.map(f=>({id:f.id,title:f.body}))))])
      .catch(e=>{if(!ctrl.signal.aborted) setError(teamErrorMessage(e));});
    if(teamId) {
      const poll=()=>void readTeamJson<Consent>(agreement,ctrl.signal).then(c=>{setConsent(c);if(!c.ready) setAudio(null);}).catch(()=>{if(!ctrl.signal.aborted){setConsent(null);setAudio(null);}});
      poll();const timer=setInterval(poll,2000);return ()=>{ctrl.abort();clearInterval(timer);};
    }
    return ()=>ctrl.abort();
  },[scope,teamId,meetingId,agreement,date,previousMeetingId]);
  function show(value:Job) {
    activeJob.current=value.id;setCurrent(null);setConfirmed({});setJob(value);setSelected({});setTranscript(value.result?.transcriptText??'');
    setEntries(list=>[value,...list.filter(i=>i.id!==value.id)]);
  }
  useEffect(()=>{
    if(!job || !['PENDING','RUNNING'].includes(job.status) && job.kind!=='MEETING_TRANSCRIPT') return;
    const ctrl=new AbortController(), id=job.id;
    const timer=setInterval(()=>void readTeamJson<Job>(path+'/'+id,ctrl.signal).then(next=>{
      if(!ctrl.signal.aborted && activeJob.current===id && next.status!==job.status) show(next);
    }).catch(()=>{if(!ctrl.signal.aborted){setJob(null);setError('작업 접근 권한을 다시 확인해 주세요.');}}),1000);
    return ()=>{ctrl.abort();clearInterval(timer);};
  },[job?.id,job?.status,job?.kind]);
  async function run(action:()=>Promise<void>) {
    if(busy) return;setBusy(true);setError('');
    try{await action();}catch(e){
      if(e instanceof TeamApiError && e.status===409 && activeJob.current && !life.current.signal.aborted) {
        try {setCurrent(await readTeamJson(path+'/'+activeJob.current+'/current',life.current.signal));}catch{setCurrent(null);}
      }
      if(!life.current.signal.aborted) setError(e instanceof TeamApiError && e.status===409?
      '최신 편집과 충돌했어요. 현재 항목을 확인하고 새 초안을 요청해 주세요.':teamErrorMessage(e));}
    finally{if(!life.current.signal.aborted)setBusy(false);}
  }
  async function send<T>(url:string,method:string,body?:unknown) {
    const payload=body===undefined?undefined:JSON.stringify(body);
    const fingerprint=url+'|'+method+'|'+(payload??'');
    const key=keys.current.get(fingerprint)??crypto.randomUUID();keys.current.set(fingerprint,key);
    const response=await write(url,accountId,life.current.signal,{method,body:payload,headers:{'Idempotency-Key':key}});
    const data=response.status===204?null:await response.json();
    keys.current.delete(fingerprint);return data as T;
  }
  const ids=(list:Source[])=>list.filter(s=>sources.includes(s.id)).map(s=>s.id);
  const openJob=async(id:string)=>show(await readTeamJson<Job>(path+'/'+id,life.current.signal));
  const jobPath=path+'/'+job?.id;
  function sourcesList(list:Source[],label:string) {
    return list.length>0 && <fieldset><legend>{label}</legend>{list.map(s=><label key={s.id}><input type="checkbox" checked={sources.includes(s.id)}
      onChange={e=>setSources(a=>e.target.checked?[...a,s.id]:a.filter(id=>id!==s.id))}/>{s.title}</label>)}</fieldset>;
  }
  const formats=(teamId?['TEAM_AGENDA',...(leader?['TEAM_MINUTES','MEETING_TRANSCRIPT']:[]),'TEAM_SLIDES','SEMANTIC_FEEDBACK','INK_OR_SKETCH']:
    ['PERSONAL_PLAN','PERSONAL_AUDIO','INK_OR_SKETCH']) as Kind[];
  return <div className="ai-workbench">
    {teamId && <fieldset><legend>회의 녹음·전사 동의</legend>
      <p>이 회차의 모든 활성 멤버가 동의하면 팀장이 녹음할 수 있습니다. 외부 AI가 전사하며 원본과 결과는 최대 30일 보관합니다. 철회하면 이 회차의 녹음·전사 작업을 폐기합니다.</p>
      <p>{consent?.ready?'모두 동의했어요.':'참가자 동의를 기다리고 있어요.'}</p>
      <button disabled={busy || !consent} onClick={()=>void run(async()=>setConsent(await send<Consent>(agreement,'PUT',{
        allowed:!consent!.allowed,policyVersion:consent!.policyVersion} )))}>{consent?.allowed?'녹음 동의 철회':'이 회차 녹음에 동의'}</button></fieldset>}
    <label>초안 종류 <select value={kind} onChange={e=>{setKind(e.target.value as Kind);setAudio(null);setApproved(false);}}>{formats.map(k=><option key={k} value={k}>{kinds[k]}</option>)}</select></label>
    {kind==='INK_OR_SKETCH' && <>{teamId && <label>스케치 용도 <select value={sketchTarget} onChange={e=>setSketchTarget(e.target.value)}>
      <option value="TEAM_SLIDES">발표</option>{leader && <option value="TEAM_MINUTES">회의록</option>}</select></label>}
      <InkCapture storageKey={inkKey} onInput={setInk}/></>}
    {(kind==='PERSONAL_AUDIO' || kind==='MEETING_TRANSCRIPT') && <>
      <AudioCapture key={kind} meeting={kind==='MEETING_TRANSCRIPT'} check={async()=>{
        if(kind==='PERSONAL_AUDIO') return '';
        const c=await readTeamJson<Consent>(agreement,life.current.signal);if(!c.ready) throw Error();return c.epoch;
      }} onAudio={(data,epoch)=>setAudio({data,epoch})}/>
      {audio && <><audio controls src={audio.data}/><button onClick={()=>setAudio(null)}>녹음 원본 버리기</button></>}</>}
    <label>원문과 요청 <textarea maxLength={12000} value={text} onChange={e=>setText(e.target.value)}/></label>
    {allTargets.length>0 && <label>변경 대상 <select value={target} onChange={e=>setTarget(e.target.value)}><option value="">새 항목</option>
      {allTargets.map(t=><option key={t.id} value={t.id}>{names[t.resource]} · {t.title}</option>)}</select></label>}
    {sourcesList(decisions,'이전 회의록의 결정')}{sourcesList(materials,'참고 자료')}{sourcesList(files,'첨부 원본')}{sourcesList(feedback,'참고할 질문·피드백')}
    <label><input type="checkbox" checked={approved} onChange={e=>setApproved(e.target.checked)}/>선택한 원본의 외부 AI 처리에 동의합니다. 작업은 최대 30일 보관됩니다.</label>
    <button className="team-primary" disabled={busy || !approved || (kind==='MEETING_TRANSCRIPT' && !consent?.ready)}
      onClick={()=>void run(async()=>show(await send<Job>(path,'POST',{kind,teamId:teamId??null,meetingId:meetingId??null,text,
        previousDecisionId:ids(decisions)[0]??null,assetIds:ids(files),feedbackIds:ids(feedback),sourceMaterialIds:ids(materials),externalConsent:approved,
        ...(kind==='INK_OR_SKETCH'?{...ink,sketchTarget:teamId?sketchTarget:null}:{}),audio:audio?.data??null,recordingEpoch:audio?.epoch??consent?.epoch,
        targetId:target||null,targetResource:allTargets.find(t=>t.id===target)?.resource} )))}>초안 요청</button>
    {entries.length>0 && <div><h3>내 작업</h3>{entries.map(e=><button key={e.id} disabled={busy} onClick={()=>void run(()=>openJob(e.id))}>{kinds[e.kind]} · {names[e.status]}</button>)}</div>}
    {job && <section aria-label="초안 검토"><h3>{kinds[job.kind]} · {names[job.status]}</h3>
      {job.input && !job.input.deleted && <details><summary>사용한 원본</summary><p>{job.input.text}</p>
        {job.input.audio && <audio controls src={job.input.audio}/>}
        {(job.input.photo||job.input.image) && <img alt="입력한 필기·사진" src={job.input.photo||job.input.image}/>}
        {job.input.ink && <a download="strokes.json" href={'data:application/json;charset=utf-8,'+encodeURIComponent(job.input.ink)}>원본 획 내려받기</a>}
        {job.input.sources?.map(s=><p key={s.id}>{s.url?<a href={s.url} rel="noreferrer">{s.title}</a>:s.body||s.name}</p>)}
        {job.input.area && <p>선택 영역 · 가로 {Math.round(job.input.area.width*100)}%, 세로 {Math.round(job.input.area.height*100)}%</p>}
        <button disabled={busy} onClick={()=>void run(async()=>{await send(jobPath+'/input','DELETE');await openJob(job.id);})}>작업 원본 삭제</button></details>}
      {job.status==='FAILED' && <><p>{job.errorCode==='DAILY_API_LIMIT'?'오늘의 AI 호출 한도에 도달했어요. 서울 시간 자정 이후 다시 시도해 주세요.':job.errorCode==='PROVIDER_UNCONFIGURED'?'AI 공급자 연결 설정이 필요해요.':'원본 접근과 공급자 연결 상태를 확인해 주세요.'}</p>
        <button disabled={busy} onClick={()=>void run(async()=>show(await send<Job>(jobPath+'/retry','POST',{})))}>같은 작업 다시 시도</button></>}
      {job.result && <>
        {job.result.transcriptText && <><label>전사 수정 <textarea value={transcript} onChange={e=>setTranscript(e.target.value)}/></label>
          <button disabled={busy || job.applications.length>0 || job.input?.deleted} onClick={()=>void run(async()=>show(await send<Job>(jobPath+'/retry','POST',{correctedTranscript:transcript})))}>수정한 전사로 다시 제안</button></>}
        {job.result.clusters.map((c,i)=><p key={i}>{c.label} · {c.feedbackIds.map(id=>feedback.find(f=>f.id===id)?.title??id).join(', ')}</p>)}
        {job.result.proposals.map(p=>{
          const value=selected[p.id]??p.after;
          function change(key:string,v:string) {setConfirmed(c=>({...c,[p.id]:false}));setSelected(all=>({...all,[p.id]:{...value,[key]:v||null}}));}
          return <fieldset key={p.id} disabled={job.applications.some(a=>a.appliedChangeIds.includes(p.id))}><legend>{names[p.resource]}{p.action==='REMOVE'?' 삭제':p.action==='UPDATE'?' 수정':' 추가'}{job.applications.some(a=>a.appliedChangeIds.includes(p.id))?' · 적용 이력 있음':''}</legend>
            <label><input type="checkbox" checked={!!selected[p.id]} onChange={e=>{const next={...selected};if(e.target.checked)next[p.id]={...p.after};else delete next[p.id];setSelected(next);}}/>{p.after.title}</label>
            {p.action==='REMOVE' && <p>적용하면 선택한 항목과 연결된 개인 알림을 해제합니다. 되돌리면 항목을 복원합니다.</p>}
            {p.before && <p>변경 전 · {p.before.title} · {p.before.plannedDate||p.before.startsAt||'예정일 없음'} · 원래 기한 {p.before.dueAt||'없음'}</p>}
            {p.evidence && <blockquote>{p.evidence}</blockquote>}
            {p.needsConfirmation.length>0 && <label><input type="checkbox" disabled={!selected[p.id]} checked={!!confirmed[p.id]} onChange={e=>setConfirmed(all=>({...all,[p.id]:e.target.checked}))}/>{p.needsConfirmation.map(c=>names[c]).join(', ')} 값을 확인했어요</label>}
            {Object.entries({title:'제목',note:'내용',...('decision' in p.after?{decision:'회의록에 추가할 결정'}:{}),...(p.resource==='TASK'?{plannedDate:'예정일',dueAt:'마감 시각'}:{}),
              ...(p.resource==='EVENT'?{startsAt:'시작 시각'}:{}),...(p.resource==='REFLECTION'?{plannedDate:'회고 날짜'}:{})}).map(([k,label])=>
              <label key={k}>{label}<input disabled={!selected[p.id]} type={k==='plannedDate'?'date':'text'} placeholder={['startsAt','dueAt'].includes(k)?'예: 2026-12-05T10:00:00+09:00':undefined}
                value={String(value[k]??'')} onChange={e=>change(k,e.target.value)}/></label>)}
            {p.resource==='TASK' && p.before && <label><input type="checkbox" disabled={!selected[p.id]} checked={String(value.isCompleted)==='true'} onChange={e=>setSelected(all=>({...all,[p.id]:{...value,isCompleted:e.target.checked}}))}/>완료</label>}
            {p.resource==='ROUTINE' && p.before && <label>진행 상태 <select disabled={!selected[p.id]} value={String(value.routineStatus??'PENDING')} onChange={e=>change('routineStatus',e.target.value)}><option value="PENDING">예정</option><option value="DONE">완료</option><option value="SKIPPED">건너뜀</option></select></label>}
            {p.resource==='ROUTINE' && !p.before && <label>반복 <select disabled={!selected[p.id]} value={String(value.repeat??'DAILY')} onChange={e=>change('repeat',e.target.value)}><option value="DAILY">매일</option><option value="WEEKDAYS">평일</option></select></label>}
          </fieldset>;
        })}
        <button disabled={busy || !Object.keys(selected).length || job.result.proposals.some(p=>selected[p.id] && p.needsConfirmation.length>0 && !confirmed[p.id])} onClick={()=>void run(async()=>{
          await send(jobPath+'/applications','POST',{items:job.result!.proposals.filter(p=>selected[p.id]).map(p=>({changeId:p.id,expectedVersion:p.expectedVersion,editedValue:selected[p.id],confirmed:!!confirmed[p.id]}))});
          await openJob(job.id);onApplied();
        })}>선택한 변경 적용</button> <button disabled={busy} onClick={()=>void run(async()=>{await send(jobPath+'/result','DELETE');await openJob(job.id);})}>생성 결과 삭제</button></>}
      {job.applications.map((a,i)=><p key={a.id}>적용 {i+1} · {a.undoneAt?'되돌림':<button disabled={busy} onClick={()=>void run(async()=>{
        await send(jobPath+'/applications/'+a.id+'/undo','POST');await openJob(job.id);onApplied();})}>되돌리기</button>}</p>)}
      {current && <div><h4>현재 저장된 값</h4><p>{String(current.title??'')} · 버전 {String(current.version)}</p>
        <p>{[current.plannedDate,current.dueAt,current.startsAt,current.note,current.memo].filter(Boolean).map(String).join(' · ')}</p>
        {job.status==='REVIEW' && !job.applications.length && !job.input?.deleted && <button disabled={busy}
          onClick={()=>void run(async()=>show(await send<Job>(jobPath+'/retry','POST',{refreshTarget:true})))}>최신 값의 외부 처리에 동의하고 다시 제안</button>}</div>}
    </section>}{error && <p role="alert">{error}</p>}
  </div>;
}
