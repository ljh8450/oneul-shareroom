import { write } from './shared/api/http';

function allowed() {
  try {
    return navigator.doNotTrack !== '1' && !(navigator as Navigator & {globalPrivacyControl?:boolean}).globalPrivacyControl &&
      document.cookie.split('; ').includes('sr_analytics_v1=yes');
  } catch { return false; }
}

// At most one observation per category per document. Never include the URL or contents.
const sent = new Set<string>();
export function measureVisits(account:string) {
  if (!allowed()) return;
  const controller = new AbortController();
  const {signal} = controller;
  const mobile = matchMedia('(max-width: 767px)').matches;
  function record(kind:string, ms:number) {
    if (!allowed() || signal.aborted || document.hidden || sent.has(kind) || !(ms>0 && ms<=60000)) return;
    sent.add(kind);
    void write('/api/performance/browser',account,signal,{method:'POST',
      body:JSON.stringify({kind,mobile,ms:Math.ceil(ms)})}).catch(()=>{});
  }
  let generation = 0;
  function observe(kind:string, selector:string) {
    const start = performance.now(), id=++generation;
    function poll() {
      if (signal.aborted || id!==generation || document.hidden || performance.now()-start>8000) return;
      if (document.querySelector(selector)) {
        requestAnimationFrame(()=>{if(id===generation) record(kind,performance.now()-start)});
      } else window.setTimeout(poll,32);
    }
    requestAnimationFrame(poll);
  }
  const initial = window.setTimeout(()=>{
    const fcp=performance.getEntriesByName('first-contentful-paint')[0];
    if (fcp) record('FCP',fcp.startTime);
  },1500);
  document.addEventListener('click',e=>{
    const link=(e.target as Element)?.closest?.('.workspace-nav a');
    if (!link || link.hasAttribute('aria-current')) return;
    if (link.getAttribute('href')==='/planner') observe('PLANNER','.schedule-total');
    else if (link.getAttribute('href')==='/today') observe('TODAY','.day-planner:not([hidden])');
    else generation++;
  },{capture:true,signal});
  document.addEventListener('visibilitychange',()=>{
    if (!document.hidden) observe('RETURN','.workspace-nav [aria-current]');
    else generation++;
  },{signal});
  return ()=>{controller.abort();clearTimeout(initial)};
}
