// Run from the repository root with the path to playwright-core/index.mjs.
// Both the application bundle and all responses are served from memory.
import assert from 'node:assert/strict';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {build} from '../frontend/node_modules/vite/dist/node/index.js';

const {chromium} = await import(pathToFileURL(resolve(process.argv[2])));
const root=resolve('frontend');
const entry=resolve(root,'src/ai-panel-fixture.tsx').replaceAll('\\','/');
const bundle=await build({
  root,configFile:false,publicDir:false,logLevel:'warn',
  plugins:[{
    name:'synthetic-panel',enforce:'pre',
    resolveId(id) { if(id.endsWith('ai-panel-fixture.tsx')) return entry; },
    load(id) {
      if(id===entry) return [
        'import {createRoot} from "react-dom/client";',
        'import {AiPanel} from "./features/ai/AiPanel";',
        'import {fileEntry} from "./features/meeting/attachmentEntry";',
        'import {getAttachments} from "./features/meeting/catalogApi";',
        'const read=fileEntry(signal=>getAttachments("meeting",null,signal,"actor"));',
        'createRoot(document.getElementById("root")).render(<AiPanel accountId="actor" selectedView',
        'fileEntry={read} memberId="member" teamId="team" meetingId="meeting" leader onApplied={()=>{}}/>);'
      ].join('\n');
    }
  }],
  define:{'process.env.NODE_ENV':'"production"'},
  build:{write:false,lib:{entry,formats:['iife'],name:'app'}}
});
const code=[bundle].flat()[0].output.find(file=>file.type==='chunk').code;
const browser=await chromium.launch({channel:process.argv[3] ?? 'chrome',headless:true});
try {
  for(const mode of ['withdraw','expired','transient']) {
    const page=await browser.newPage({serviceWorkers:'block'});
    page.setDefaultTimeout(8000);
    const errors=[];
    page.on('pageerror',error=>errors.push(error.message));
    const detail={id:'fixture',kind:'MEETING_TRANSCRIPT',status:'REVIEW',applications:[],
      input:{audio:'data:audio/webm;base64,AQID'},result:{transcriptText:'합성 전사',clusters:[],proposals:[]}};
    let allowed=true,reads=0,details=0,originals=0;
    const release=Promise.withResolvers();
    await page.route('**/*',async route=>{
      const request=route.request();
      const url=new URL(request.url());
      if(url.origin!=='https://ai.invalid') return route.abort();
      if(url.pathname==='/') return route.fulfill({contentType:'text/html',body:
        '<!doctype html><meta charset="utf-8"><div id="root"></div><script src="/app.js"></script>'});
      if(url.pathname==='/app.js') return route.fulfill({contentType:'text/javascript',body:code});
      if(url.pathname==='/api/me') return route.fulfill({json:{id:'actor',displayName:'합성',
        today:'2028-02-29',timeZone:'Asia/Seoul'}});
      if(url.pathname==='/api/csrf') return route.fulfill({json:{headerName:'X-CSRF-TOKEN',token:'fixture'}});
      if(url.pathname.endsWith('/recording-consent/me')) {
        if(request.method()==='PUT') allowed=request.postDataJSON().allowed;
        return route.fulfill({json:{allowed,ready:allowed,epoch:allowed?'a':'b',policyVersion:'meeting-audio-v1'}});
      }
      if(url.pathname==='/api/ai/jobs') return route.fulfill({json:[{
        id:detail.id,kind:detail.kind,status:detail.status}]});
      if(url.pathname==='/api/ai/jobs/fixture') {
        if(request.headers()['x-expected-account']!=='actor') errors.push('missing viewer');
        if(url.search==='?omitMedia=1') {
          details++;
          return route.fulfill({json:{...detail,input:{}}});
        }
        originals++;
        return route.fulfill({json:detail});
      }
      if(url.pathname==='/api/ai/jobs/fixture/status') {
        reads++;
        await release.promise;
        if(mode==='transient' && reads===1) return route.fulfill({status:503,json:{code:'SERVER_ERROR'}});
        return mode==='expired' ? route.fulfill({status:401,json:{code:'AUTH_REQUIRED'}})
          : route.fulfill({json:{status:'REVIEW',inputDeleted:false}});
      }
      if(url.pathname.startsWith('/api/')) return route.fulfill({json:{items:[]}});
      return route.abort();
    });
    await page.goto('https://ai.invalid/');
    const button=name=>page.getByRole('button',{name});
    const original=page.getByLabel(/원문 · 정리/);
    await page.getByRole('checkbox',{name:/외부 AI 처리/}).check();
    const full='가'.repeat(11999)+'😀';
    if(mode==='expired') {
      const lines='가\n'.repeat(4000);
      await original.focus();
      await page.keyboard.insertText(lines);
      assert.ok(await original.inputValue()===lines);
      assert.ok(await button('초안 요청').isEnabled());
    }
    const sample=mode==='withdraw'?full:'가\n'+'가'.repeat(11997);
    await original.fill(sample);
    assert.equal(await original.inputValue(),sample);
    assert.ok(await button('초안 요청').isEnabled());
    await original.fill(sample+'a');
    await page.getByText(/원문과 요청을 합쳐/).waitFor();
    assert.equal(await original.inputValue(),sample+'a');
    assert.ok(await button('초안 요청').isDisabled());
    await button(/요청 기록 1/).click();
    await button(/회의 녹음·전사/).click();
    const corrected=page.getByLabel('전사 수정');
    await corrected.fill(sample);
    assert.ok(await button('수정한 전사로 다시 제안').isEnabled());
    await corrected.fill(sample+'a');
    assert.equal(await corrected.inputValue(),sample+'a');
    assert.ok(await button('수정한 전사로 다시 제안').isDisabled());
    await button('사용한 원본 보기').click();
    await page.locator('audio').waitFor();
    assert.equal(originals,1);
    assert.equal(reads,1);
    if(mode==='withdraw') {
      await button('새 초안').click();
      await button('녹음 동의 철회').click();
      await button('이 회차 녹음에 동의').waitFor();
      assert.equal(allowed,false);
    }
    release.resolve();
    if(mode==='transient') {
      await page.getByText(/연결이 불안정해요/).waitFor();
      assert.equal(await page.locator('audio').count(),0);
      await page.locator('audio').waitFor();
      await button('결과로 돌아가기').click();
      assert.equal(await corrected.inputValue(),sample+'a');
      assert.equal(details,1);
      assert.equal(reads,2);
      assert.deepEqual(errors,[]);
      console.log('PASS transient status 503 hides the source and preserves edits after revalidation');
      await page.close();
      continue;
    }
    await button('결과 검토').waitFor({state:'detached'});
    assert.equal(await page.locator('audio').count(),0);
    assert.equal(await corrected.count(),0);
    assert.equal(reads,1);
    assert.equal(details,1);
    assert.deepEqual(errors,[]);
    assert.equal(await page.evaluate(async()=>Object.keys(localStorage).length+
      Object.keys(sessionStorage).length+(await caches.keys()).length),0);
    console.log('PASS AI panel',mode,'detail=1 original=1 status=1 restored=0');
    await page.close();
  }
} finally {
  await browser.close();
}
