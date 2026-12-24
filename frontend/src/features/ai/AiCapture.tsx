import { useEffect, useRef, useState } from 'react';
import type { PointerEvent } from 'react';
import { recordingWatch, type RecordingCheck } from './recordingWatch';
import { MobileIcon } from '../../MobileIcon';

import { empty, persistSketch, restoreSketch, type Area, type Point } from './sketchStorage';
export type { Area } from './sketchStorage';
export type InkInput = { ink: string; image: string; photo: string | null; area: Area | null };
export function fileData(blob: Blob): Promise<string> {
  return new Promise((resolve,reject) => {
    const reader=new FileReader();
    reader.onload=()=>resolve(String(reader.result)); reader.onerror=()=>reject(reader.error);
    reader.readAsDataURL(blob);
  });
}
export function InkCapture({ storageKey, onInput }: { storageKey: string; onInput: (input: InkInput | null) => void }) {
  const [sketch,setSketch]=useState(() => restoreSketch(storageKey));
  const persisted = useRef(sketch);
  const [storageFailed, setStorageFailed] = useState(false);
  const [mode,setMode]=useState<'draw'|'select'>('draw');
  const [message,setMessage]=useState('');
  const [upload,setUpload]=useState<'ready'|'loading'|'failed'>('ready');
  const generation=useRef(0);
  const canvas=useRef<HTMLCanvasElement>(null);
  const start=useRef<Point | null>(null);
  useEffect(()=>{
    onInput(null);
    if(upload!=='ready') return;
    let active=true;
    if (sketch !== persisted.current) {
      const saved = persistSketch(storageKey, sketch);
      if (saved) persisted.current = sketch;
      setStorageFailed(!saved);
    }
    async function render() {
      const element=canvas.current;
      if(!element) return;
      const off=document.createElement('canvas'); off.width=900;off.height=600;
      const pen=off.getContext('2d')!;
      pen.fillStyle='white';pen.fillRect(0,0,900,600);
      if(sketch.photo) {
        const img=new Image();img.src=sketch.photo;await img.decode();
        if(!active) return;
        const scale=Math.min(900/img.width,600/img.height);
        pen.drawImage(img,(900-img.width*scale)/2,(600-img.height*scale)/2,img.width*scale,img.height*scale);
      }
      pen.strokeStyle='#244e3d';pen.lineWidth=3;pen.lineCap='round';
      for(const stroke of sketch.strokes) {
        pen.beginPath();stroke.forEach(([x,y],i)=>{if(i===0) pen.moveTo(x*900,y*600);else pen.lineTo(x*900,y*600);});pen.stroke();
      }
      const ctx=element.getContext('2d')!;ctx.drawImage(off,0,0);
      const a=sketch.area;
      let image=off;
      if(a) {
        ctx.strokeStyle='#af4a13';ctx.lineWidth=3;ctx.strokeRect(a.x*900,a.y*600,a.width*900,a.height*600);
        image=document.createElement('canvas');image.width=Math.max(1,Math.round(a.width*900));image.height=Math.max(1,Math.round(a.height*600));
        image.getContext('2d')!.drawImage(off,a.x*900,a.y*600,a.width*900,a.height*600,0,0,image.width,image.height);
      }
      onInput(sketch.photo || sketch.strokes.length ? { ink: JSON.stringify(sketch.strokes), photo:sketch.photo || null,
        image:image.toDataURL('image/png'),area:a } : null);
    }
    void render().catch(()=>{if(active) setMessage('이미지를 열 수 없어요.');});
    return ()=>{active=false;};
  },[sketch,storageKey,onInput,upload]);
  function point(event:PointerEvent<HTMLCanvasElement>):Point {
    const rect=event.currentTarget.getBoundingClientRect();
    return [Math.max(0,Math.min(1,(event.clientX-rect.left)/rect.width)),Math.max(0,Math.min(1,(event.clientY-rect.top)/rect.height))];
  }
  return <fieldset><legend>필기·스케치 원본</legend>
    <label>사진 추가 <input type="file" accept="image/png,image/jpeg" onChange={async event=>{
      const file=event.target.files?.[0];if(!file) return;
      event.target.value='';
      const id=++generation.current;
      setMessage('');setUpload('loading');
      try {
        if(file.size>2_500_000 || !['image/png','image/jpeg'].includes(file.type)) throw Error();
        const photo=await fileData(file);
        const img=new Image();img.src=photo;await img.decode();
        if(id!==generation.current) return;
        setSketch(s=>({...s,photo}));setUpload('ready');
      } catch {
        if(id===generation.current) setUpload('failed');
      }
    }}/></label>
    {upload==='failed' && <p role="alert">사진을 열 수 없어요. 2.5 MB 이하 PNG·JPEG를 선택해 주세요.
      <button type="button" onClick={()=>setUpload('ready')}>이전 필기 계속 사용</button></p>}
    {upload==='loading' && <p role="status">사진을 여는 중이에요.</p>}
    <p>{sketch.area?'필기에서 선택 영역만':'필기 전체를'} 외부 AI에 보내요. 요청하면 전체 사진과 모든 필기 획은 서비스에 최대 30일 보관돼요.</p>
    <div className="team-actions"><button type="button" aria-pressed={mode==='draw'} onClick={()=>setMode('draw')}>필기</button>
      <button type="button" aria-pressed={mode==='select'} onClick={()=>setMode('select')}>처리 영역 선택</button>
      <button type="button" onClick={()=>setSketch(s=>({...s,area:null}))}>전체 영역</button></div>
    <canvas aria-label="필기 또는 영역 선택" width={900} height={600} ref={canvas}
      style={{width:'100%',height:'auto',touchAction:'none',border:'1px solid #abb6ac'}}
      onPointerDown={e=>{e.currentTarget.setPointerCapture(e.pointerId);const p=point(e);start.current=p;
        if(mode==='draw') setSketch(s=>({...s,strokes:[...s.strokes,[p,p]]}));}}
      onPointerMove={e=>{if(!start.current || mode!=='draw') return;const p=point(e);
        setSketch(s=>({...s,strokes:[...s.strokes.slice(0,-1),[...s.strokes.at(-1)!,p]]}));}}
      onPointerUp={e=>{const p=point(e),o=start.current;start.current=null;
        if(o && mode==='select' && Math.abs(p[0]-o[0])>.01 && Math.abs(p[1]-o[1])>.01)
          setSketch(s=>({...s,area:{x:Math.min(p[0],o[0]),y:Math.min(p[1],o[1]),width:Math.abs(p[0]-o[0]),height:Math.abs(p[1]-o[1])}}));}}
      onPointerCancel={()=>{start.current=null;}} />
    <button type="button" onClick={()=>{generation.current++;setMessage('');setUpload('ready');setSketch(empty());}}>기기 필기 원본 지우기</button>
    <p className="team-meta">이 기기에 저장한 필기는 마지막 변경 후 30일 동안 같은 계정에서 다시 열 수 있어요.
      공용 기기에서는 로그아웃 전에 원본을 지워 주세요. 서버 제출 여부는 요청 기록에서 확인할 수 있어요.</p>
    {storageFailed && <p role="alert">기기 저장 공간이나 권한을 확인해 주세요. 이번 변경은 기기에 저장되지 않았어요.
      <button type="button" onClick={() => setSketch(s => ({ ...s }))}>기기에 다시 저장</button></p>}
    {message && <p role="status">{message}</p>}</fieldset>;
}

const recordingTypes = ['audio/webm;codecs=opus', 'audio/webm', 'audio/mp4', 'audio/wav', 'audio/mpeg'];

type CaptureState = 'idle' | 'preparing' | 'recording' | 'finishing';

export function AudioCapture({ check, onAudio, meeting, onCapturing, dictation, hasAudio, watch }: {
  watch?: { path: string; viewer: string; current: { current: RecordingCheck | null } };
  onCapturing?:(active:boolean)=>void; check: () => Promise<string>; onAudio:(data:string,epoch:string)=>void;
  meeting:boolean; dictation?:boolean; hasAudio?:boolean;
}) {
  const [phase,setPhase]=useState<CaptureState>('idle');
  const [elapsed,setElapsed]=useState(0);
  const [message,setMessage]=useState('');
  const stop=useRef<((keep:boolean)=>void)|null>(null);
  const generation=useRef(0);
  const active=useRef(false);
  const checkRef=useRef(check);checkRef.current=check;
  const preparing=useRef<MediaStream|null>(null);
  useEffect(()=>{
    function abandon() {
      generation.current++;
      stop.current?.(false);
      stop.current=null;
      preparing.current?.getTracks().forEach(track=>track.stop());
      preparing.current=null;
    }
    function leave() {
      if (!active.current) return;
      abandon();
      done('녹음을 취소했어요.');
    }
    if(meeting) window.addEventListener('pagehide',leave);
    return ()=>{window.removeEventListener('pagehide',leave);abandon();};
  },[meeting]);
  function done(notice:string) {
    active.current=false;
    setPhase('idle');
    setMessage(notice);
    onCapturing?.(false);
  }
  function cancelPreparation() {
    if(!active.current) return;
    if(stop.current) {stop.current(false);return;}
    // A pending browser prompt may still grant access after cancellation.
    generation.current++;
    preparing.current?.getTracks().forEach(track=>track.stop());
    preparing.current=null;
    done('녹음 준비를 취소했어요.');
  }
  async function record() {
    if(active.current) return;
    const mimeType = recordingTypes.find(type => window.MediaRecorder?.isTypeSupported?.(type));
    if (!mimeType) {
      setMessage('이 브라우저에서 사용할 수 있는 녹음 형식이 없어요. 텍스트를 입력해 주세요.');
      return;
    }
    active.current=true;
    setMessage('');setPhase('preparing');setElapsed(0);
    onCapturing?.(true);const serial=++generation.current;
    let mic:MediaStream|undefined;let mixer:AudioContext|undefined;
    try {
      const epoch=await checkRef.current();
      if(serial!==generation.current) return;
      mic=await navigator.mediaDevices.getUserMedia({audio:true});
      if(serial!==generation.current) throw Error();
      preparing.current=mic;
      if((await checkRef.current())!==epoch || serial!==generation.current) throw Error();
      let stream=mic;
      let syncRemote=()=>{};
      if(meeting) {
        mixer=new AudioContext();const destination=mixer.createMediaStreamDestination();
        mixer.createMediaStreamSource(mic).connect(destination);
        const connected=new Map<MediaStream,MediaStreamAudioSourceNode>();
        syncRemote=()=>{
          const current=new Set([...document.querySelectorAll<HTMLAudioElement>('[data-meeting-audio]')].map(el=>el.srcObject)
            .filter((s):s is MediaStream=>s instanceof MediaStream && s.getAudioTracks().some(t=>t.readyState==='live')));
          for(const [s,node] of connected) if(!current.has(s)){node.disconnect();connected.delete(s);}
          for(const s of current) if(!connected.has(s)){const node=mixer!.createMediaStreamSource(s);node.connect(destination);connected.set(s,node);}
        };
        syncRemote();
        stream=destination.stream;await mixer.resume();
      }
      if(serial!==generation.current) throw Error();
      const rec=new MediaRecorder(stream, { mimeType });const chunks:Blob[]=[];let keep=false;
      let checking: Promise<void> | undefined;
      let monitor: ReturnType<typeof recordingWatch> | undefined;
      const live: RecordingCheck = {epoch,last:performance.now(),stop:()=>finish(false)};
      let cancelled=false;
      const finish=(save:boolean)=>{
        if(monitor && performance.now()-live.last>=1900) save=false;
        if (!save) { keep=false; monitor?.close(); }
        if (watch?.current.current===live) watch.current.current=null;
        if(rec.state==='inactive') return;
        keep=save;
        rec.stop();
        mic?.getTracks().forEach(t=>t.stop());
      };
      rec.start();
      preparing.current=null;
      const started=performance.now();
      stop.current=save=>{cancelled=!save;finish(save);};
      if (meeting && watch) {
        monitor=recordingWatch(watch.path,watch.viewer,epoch,()=>checkRef.current(),live.stop);
        watch.current.current=live;
      }
      const timer=window.setTimeout(()=>finish(true),60000);
      const poll=window.setInterval(async()=>{
        if(dictation) setElapsed(Math.min(60,Math.floor((performance.now()-started)/1000)));
        if (rec.state==='inactive') return;
        if (monitor && (checking || performance.now()-live.last>=1900)) return finish(false);
        if (checking) return;
        try {
          if (monitor) {
            checking=monitor.check();
            await checking;
            live.last=performance.now();
          } else if (await checkRef.current()!==epoch) return finish(false);
          if (rec.state==='recording') syncRemote();
        }catch {finish(false);}finally{checking=undefined;}
      },1000);
      rec.ondataavailable=e=>{if(e.data.size) chunks.push(e.data);};
      rec.onstop=async()=>{
        clearInterval(poll);clearTimeout(timer);mic?.getTracks().forEach(t=>t.stop());void mixer?.close();
        if(watch?.current.current===live) watch.current.current=null;
        if (keep && checking) {
          try { await checking; } catch { keep=false; }
        }
        monitor?.close();
        if(serial!==generation.current) return;
        stop.current=null;
        if(!keep){
          done(!dictation || cancelled ? '녹음을 취소했어요.' : '녹음이 중단됐어요. 다시 시작해 주세요.');
          return;
        }
        setPhase('finishing');
        try {
          if(dictation && !chunks.length) throw Error();
          const data=await fileData(new Blob(chunks,{type:rec.mimeType.split(';')[0]}));
          if(await checkRef.current()!==epoch || serial!==generation.current || !keep) throw Error();
          onAudio(data,epoch);
          done(dictation ? '' : '녹음 원본을 준비했어요.');
        } catch {
          if(serial===generation.current) done(dictation ? '녹음 파일을 만들지 못했어요. 다시 녹음해 주세요.' : '동의 상태가 바뀌어 녹음을 폐기했어요.');
        }
      };
      rec.onerror=()=>finish(false);
      setPhase('recording');
    } catch (error) {
      mic?.getTracks().forEach(t=>t.stop());void mixer?.close();
      if(serial===generation.current) {
        preparing.current=null;
        if(dictation && error instanceof DOMException && error.name==='NotAllowedError') {
          done('사이트 설정에서 마이크를 허용한 뒤 다시 시도하거나 직접 입력해 주세요.');
        } else {
          done(meeting ? '녹음을 시작할 수 없어요. 마이크 권한과 회의 동의를 확인하거나 텍스트를 입력해 주세요.'
            : '녹음을 시작할 수 없어요. 마이크 권한을 확인하거나 텍스트를 입력해 주세요.');
        }
      }
    }
  }
  const recording=phase==='recording';
  if(dictation) return <div className="dictation-recorder" data-state={phase}>
    {phase==='idle' && <>
      <button type="button" className={hasAudio?'dictation-restart':'dictation-start'} onClick={()=>void record()}>
        {!hasAudio && <MobileIcon name="microphone" />}{hasAudio?'다시 녹음':'녹음 시작'}
      </button>
      {!hasAudio && <small className="dictation-hint">최대 1분 · 시간이 되면 자동으로 멈춰요.</small>}
    </>}
    <p className="dictation-status" role="status">
      {phase==='preparing' ? '마이크 준비 중…' : recording ? '녹음 중' : phase==='finishing' ? '녹음 파일 준비 중…' : message}
    </p>
    {phase==='preparing' && <button type="button" className="dictation-cancel" onClick={cancelPreparation}>취소</button>}
    {recording && <>
      <span className="dictation-time" role="timer">{elapsed===60?'01:00':'00:'+String(elapsed).padStart(2,'0')} / 01:00</span>
      <div className="dictation-actions">
        <button type="button" className="dictation-stop" onClick={()=>stop.current?.(true)}>녹음 마치기</button>
        <button type="button" className="dictation-cancel" onClick={()=>stop.current?.(false)}>녹음 취소</button>
      </div>
    </>}
  </div>;
  return <fieldset><legend>{meeting?'회의 녹음':'음성 메모'} · 최대 1분</legend>
    {recording?<><button type="button" onClick={()=>stop.current?.(true)}>녹음 마치기</button> <button type="button" onClick={()=>stop.current?.(false)}>녹음 취소</button></>
      :phase==='preparing' ? <button type="button" onClick={cancelPreparation}>녹음 준비 취소</button>
      :<button type="button" disabled={phase==='finishing'} onClick={()=>void record()}>녹음 시작</button>}{message && <p role="status">{message}</p>}</fieldset>;
}
