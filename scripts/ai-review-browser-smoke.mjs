import assert from 'node:assert/strict';
import { resolve } from 'node:path';

export async function exerciseAiReview({page,signIn,address,output}) {
  const tab=await page({width:820,height:1040});
  const marker = 'oneul-synthetic-131-no-credential';
  const probes = [];
  const inspect = value => {
    assert.ok(!value.includes(marker) && !value.includes('revoked-test-sentinel'), 'AI credential fixture in client data');
  };
  tab.on('request', request => {
    inspect(request.url());
    inspect(JSON.stringify(request.headers()));
    inspect(request.postData() ?? '');
  });
  tab.on('response', response => {
    if (new URL(response.url()).pathname.startsWith('/api/ai/jobs')) {
      inspect(JSON.stringify(response.headers()));
      probes.push(response.text().then(text => ({text}), () => ({failed:true})));
    }
  });
  await tab.goto(address+'/today');await signIn(tab,'repeat-e');await tab.getByRole('heading',{name:'오늘',exact:true}).waitFor();
  const panel=tab.locator('.ai-review');
  await panel.scrollIntoViewIfNeeded();
  const kind=value=>panel.locator('[data-kind="'+value+'"]').click();
  const compose=()=>panel.getByRole('button',{name:'새 초안',exact:true}).click();
  await kind('INK_OR_SKETCH');
  await panel.getByLabel('사진 추가').setInputFiles({name:'original.png',mimeType:'image/png',
    buffer:Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lCf0AAAAASUVORK5CYII=','base64')});
  const canvas=panel.getByLabel('필기 또는 영역 선택');
  await canvas.scrollIntoViewIfNeeded();
  const bounds=await canvas.boundingBox();
  async function drag(x,y,toX,toY) {
    await tab.mouse.move(bounds.x+bounds.width*x,bounds.y+bounds.height*y);await tab.mouse.down();
    await tab.mouse.move(bounds.x+bounds.width*toX,bounds.y+bounds.height*toY,{steps:8});await tab.mouse.up();
  }
  await drag(.1,.2,.7,.6);await panel.getByRole('button',{name:'처리 영역 선택'}).click();
  await canvas.scrollIntoViewIfNeeded();Object.assign(bounds,await canvas.boundingBox());await drag(.05,.1,.8,.7);
  const stored=()=>tab.evaluate(()=>Object.entries(localStorage).map(([k,v])=>k.startsWith('shareroom.ink.')?JSON.parse(v).sketch:null).find(s=>s?.strokes.length));
  const original=await stored();assert.ok(original?.area?.width>.5);
  await tab.setViewportSize({width:1040,height:820});await tab.reload();await panel.scrollIntoViewIfNeeded();
  await kind('INK_OR_SKETCH');await canvas.waitFor();
  assert.deepEqual(await stored(),original);assert.ok(original.photo.startsWith('data:image/png'));
  const requestInk=panel.getByRole('button',{name:'초안 요청',exact:true});
  await panel.getByRole('checkbox',{name:/외부 AI 처리/}).check();
  await panel.getByLabel('사진 추가').setInputFiles({name:'broken.png',mimeType:'image/png',buffer:Buffer.from('invalid')});
  await panel.getByText(/사진을 열 수 없어요/).waitFor();
  assert.ok(await requestInk.isDisabled());
  await panel.getByRole('button',{name:'이전 필기 계속 사용'}).click();
  assert.deepEqual(await stored(),original);
  await panel.getByLabel('AI에게 부탁할 일').fill('필기 중 선택한 부분의 일정을 정리');
  await panel.getByRole('checkbox',{name:/외부 AI 처리/}).check();await panel.getByRole('button',{name:'초안 요청',exact:true}).click();
  const review=panel.getByRole('region',{name:'초안 검토'});
  await review.getByText(/AI 연결을 확인할 수 없어요/).waitFor({timeout:20000});
  assert.ok(!(await review.innerText()).includes('revoked-test-sentinel'));
  const cacheCount = await tab.evaluate(async () => {
    await navigator.serviceWorker.register('/push-worker.js');
    await navigator.serviceWorker.ready;
    return (await caches.keys()).length;
  });
  assert.equal(cacheCount, 0, 'Unexpected cache entries in the isolated profile');
  await review.screenshot({path:resolve(output,'provider-denied.png')});
  await review.getByRole('button',{name:'같은 작업 다시 시도'}).click();
  await review.getByRole('checkbox',{name:'보고서 검토'}).check({timeout:20000});
  await review.getByText('사용한 원본 보기').click();
  const preview=review.getByAltText('AI 분석용 필기');
  await preview.evaluate(img=>img.decode());
  assert.equal(await preview.evaluate(img=>img.naturalWidth),Math.round(900*original.area.width));
  assert.equal(await review.getByAltText('사진 원본').getAttribute('src'),original.photo);
  await review.locator('.ai-source').first().screenshot({path:resolve(output,'ink-source.png')});
  await review.getByText('결과로 돌아가기').click();
  await review.screenshot({path:resolve(output,'provider-recovered.png')});
  console.log('PASS provider access denial, safe message and retry');
  assert.equal(await review.getByRole('button',{name:'선택한 변경 적용'}).isDisabled(),true);
  const dateCheck=review.getByRole('checkbox',{name:'날짜 값을 확인했어요'}).first();
  const choice=review.getByRole('checkbox',{name:'보고서 검토'});
  await review.getByLabel('예정일').first().fill('2027-02-03');
  await dateCheck.check();
  await choice.uncheck();await choice.check();
  assert.ok(!await dateCheck.isChecked());
  assert.ok(await review.getByRole('button',{name:'선택한 변경 적용'}).isDisabled());
  await dateCheck.check();
  const submitted=tab.waitForRequest(req=>req.method()==='POST' && req.url().endsWith('/applications'));
  await review.getByRole('button',{name:'선택한 변경 적용'}).click();
  const {items}=(await submitted).postDataJSON();
  assert.equal(items.length,1);assert.equal(items[0].editedValue.title,'보고서 검토');
  assert.notEqual(items[0].editedValue.plannedDate,'2027-02-03');
  const undo=review.getByRole('button',{name:'되돌리기',exact:true});await undo.waitFor();
  await review.screenshot({path:resolve(output,'57-selective-review.png')});
  await undo.click();await review.getByText('적용 1 · 되돌림').waitFor();
  await review.screenshot({path:resolve(output,'ink-undo.png')});
  await review.getByRole('button',{name:'생성 결과 삭제'}).click();
  await review.getByText('사용한 원본 보기').click();await review.getByRole('link',{name:'원본 획 내려받기'}).waitFor();
  await compose();await kind('PERSONAL_AUDIO');
  // Model a browser whose implicit default is outside the server's accepted formats.
  await tab.evaluate(() => {
    const NativeRecorder = window.MediaRecorder;
    window.MediaRecorder = class extends NativeRecorder {
      constructor(stream, options) {
        if (!options?.mimeType) throw new Error('Explicit recording format required');
        super(stream, options);
      }
    };
  });
  await tab.context().grantPermissions(['microphone'],{origin:address});
  await panel.getByRole('button',{name:'녹음 시작'}).click();await panel.getByRole('button',{name:'녹음 취소'}).click();
  await panel.getByText('녹음을 취소했어요.').waitFor();
  await panel.getByRole('button',{name:'녹음 시작'}).click();
  await panel.getByRole('button',{name:'녹음 마치기'}).waitFor();
  await tab.waitForTimeout(500);
  await panel.getByRole('button',{name:'녹음 마치기'}).click();await panel.getByText('녹음 원본을 준비했어요.').waitFor();
  await panel.getByRole('checkbox',{name:/외부 AI 처리/}).check();await panel.getByRole('button',{name:'초안 요청',exact:true}).click();
  await review.getByLabel('전사 수정').waitFor({timeout:20000});
  const originalProposal = review.locator('fieldset input[type="checkbox"]').first();
  await originalProposal.check();
  await review.getByLabel('전사 수정').fill('브라우저에서 고친 전사',{timeout:20000});
  await review.getByText(/수정 전 전사를 기준/).waitFor();
  assert.ok(await review.getByRole('button',{name:'선택한 변경 적용'}).isDisabled());
  assert.ok(await originalProposal.isDisabled());
  await review.screenshot({path:resolve(output,'transcript-edit.png')});
  await review.getByRole('button',{name:'수정한 전사로 다시 제안'}).click();
  await review.getByRole('heading',{name:'음성 메모 · 검토 가능'}).waitFor();
  await review.getByText(/수정 전 전사를 기준/).waitFor({state:'hidden'});
  assert.equal(await review.getByLabel('전사 수정').inputValue(),'브라우저에서 고친 전사');
  await tab.addInitScript(()=>{navigator.mediaDevices.getUserMedia=async()=>{throw new DOMException('Denied','NotAllowedError');};});
  await tab.reload();await panel.scrollIntoViewIfNeeded();await kind('PERSONAL_AUDIO');
  await panel.getByRole('button',{name:'녹음 시작'}).click();await panel.getByText(/녹음을 시작할 수 없어요/).waitFor();
  await panel.getByLabel('AI에게 부탁할 일').fill('마이크 권한 거절 후 텍스트 입력');
  await tab.evaluate(() => {
    MediaRecorder.isTypeSupported = type => type === 'audio/ogg';
    window.micRequests = 0;
    navigator.mediaDevices.getUserMedia = async () => {
      window.micRequests++;
      throw new Error('Microphone must stay closed');
    };
  });
  await panel.getByRole('button',{name:'녹음 시작'}).click();
  await panel.getByText(/사용할 수 있는 녹음 형식이 없어요/).waitFor();
  assert.equal(await tab.evaluate(() => window.micRequests), 0);
  await panel.getByLabel('AI에게 부탁할 일').fill('지원 형식이 없을 때 텍스트 입력');
  console.log('PASS explicit supported recording MIME and text fallback before microphone access');
  console.log('PASS ink strokes and selected area across rotation/reload, selected apply/undo, retained input, virtual microphone cancellation, recorded-audio transcription/edit and text recovery');
  const routines = tab.getByRole('region', {name:'반복 루틴'});
  await routines.getByRole('button', {name:'예시 루틴 추가'}).click();
  await routines.getByLabel('오늘 루틴').selectOption({label:'기본 생활 루틴'});
  await kind('PERSONAL_PLAN');
  await panel.getByRole('radio',{name:'루틴 · 영어 읽기'}).check();
  await panel.getByLabel('AI에게 부탁할 일').fill('오늘 읽기 루틴 수정');
  await panel.getByRole('checkbox',{name:/외부 AI 처리/}).check();
  await panel.getByRole('button',{name:'초안 요청',exact:true}).click();
  const edit = review.getByRole('group',{name:'루틴 수정',exact:true});
  await edit.getByRole('checkbox',{name:'보고서 검토'}).check();
  await edit.getByLabel('제목',{exact:true}).fill('영어 한 장 읽기');
  await edit.getByLabel('진행 상태').selectOption('DONE');
  await edit.getByLabel('날짜 값을 확인했어요').check();
  await review.getByRole('button',{name:'선택한 변경 적용'}).click();
  const renamed = routines.getByRole('listitem').filter({hasText:'영어 한 장 읽기'});
  await renamed.getByText('완료',{exact:true}).waitFor();
  await renamed.getByText('승인한 원문에서 작성',{exact:true}).waitFor();
  await review.getByRole('button',{name:'되돌리기',exact:true}).click();
  const restored = routines.getByRole('listitem').filter({hasText:'영어 읽기'});
  await restored.getByText('미완료',{exact:true}).waitFor();
  await restored.getByRole('button',{name:'기록 편집'}).click();
  assert.equal(await restored.getByLabel('오늘 진행 메모').inputValue(),'');
  await restored.getByRole('button',{name:'취소',exact:true}).click();
  await compose();await panel.getByRole('radio',{name:'새로 만들기'}).check();
  await panel.getByLabel('AI에게 부탁할 일').fill('전체유형에서 새 루틴 만들기');
  await panel.getByRole('checkbox',{name:/외부 AI 처리/}).check();
  await panel.getByRole('button',{name:'초안 요청',exact:true}).click();
  const create = review.getByRole('group',{name:'루틴 추가',exact:true});
  await create.getByRole('checkbox',{name:'후속 작업'}).check();
  await create.getByLabel('제목',{exact:true}).fill('저녁 읽기');
  await create.getByLabel('날짜 값을 확인했어요').check();
  await review.getByRole('button',{name:'선택한 변경 적용'}).click();
  const newTemplate = routines.getByLabel('오늘 루틴').getByRole('option',{name:'저녁 읽기'});
  await newTemplate.waitFor({state:'attached'});
  await review.getByRole('button',{name:'되돌리기',exact:true}).click();
  await newTemplate.waitFor({state:'detached'});
  console.log('PASS routine title, status, memo and template options refresh after AI apply and undo');
  const replies = await Promise.all(probes);
  assert.ok(replies.some(reply => reply.text?.includes('PROVIDER_UNCONFIGURED')));
  for (const reply of replies) {
    assert.ok(!reply.failed, 'AI response body unavailable');
    inspect(reply.text);
  }
  console.log('PASS browser requests, AI responses and empty worker cache', replies.length);
  await tab.close();
}
