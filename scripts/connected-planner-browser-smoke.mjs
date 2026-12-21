import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';
import { mockBrowserPush, deliverPush, verifyWorkerClickPaths } from './push-browser-smoke.mjs';

async function holdRegistration(context, address) {
  let release;
  const delayed = new Promise(resolve => { release = resolve; });
  let posted;
  const registered = new Promise(resolve => { posted = resolve; });
  await context.route(address + '/api/push/subscriptions', async route => {
    const response = await route.fetch();
    posted((await response.json()).id);
    await delayed;
    await route.fulfill({ response });
  }, { times: 1 });
  return { registered, release };
}

export async function exerciseConnectedPlanner({ page, signIn, address, output, allowExternal }) {
  console.log('START connected planner acceptance');
  const tab = await page({ width: 390, height: 844 });
  const other = await page({ width: 390, height: 844 });
  await mockBrowserPush(tab);
  await tab.context().grantPermissions(['notifications'], { origin: address });
  await tab.goto(address + '/today?source=android');
  await signIn(tab, 'repeat-e');
  await tab.getByRole('heading', { name: '오늘', exact: true }).waitFor();
  assert.equal(await tab.getByRole('button', { name: 'Google 캘린더 연결' }).count(), 0);
  assert.equal((await tab.request.get(address + '/api/calendar/connections')).status(), 404);
  console.log('PASS native planner opens without external calendar access');
  // Keep the server acknowledgement in flight while the same user changes their choice in another window.
  allowExternal(tab);
  const enrolling = await tab.context().newPage();
  await mockBrowserPush(enrolling);
  await enrolling.goto(address + '/today?source=android');
  const cancellation = await holdRegistration(tab.context(), address);
  await enrolling.getByRole('button', { name: '알림 받기', exact: true }).click();
  const lateId = await cancellation.registered;
  try {
    await tab.getByRole('button', { name: '나중에', exact: true }).click();
  } finally { cancellation.release(); }
  await tab.waitForFunction(async id => (await fetch('/api/push/subscriptions/' + id)).status === 404, lateId);
  await tab.waitForFunction(() => !localStorage.getItem('qa:browser-push-subscription')
    && !localStorage.getItem('shareroom:push-device'));
  await enrolling.close();
  await tab.goto(address + '/notifications');
  await tab.evaluate(() => {
    localStorage.removeItem('qa:notification-permission');
    localStorage.setItem('qa:notification-choice', 'denied');
  });
  const settings = tab.getByRole('region', { name: '이 기기의 알림', exact: true });
  const enable = settings.getByRole('button', { name: '이 기기 알림 켜기', exact: true });
  await enable.click();
  await settings.getByRole('status').filter({ hasText: '알림이 차단됐어요' }).waitFor();
  const prompts = await tab.evaluate(() => localStorage.getItem('qa:notification-requests'));
  // A denial ends the outstanding request. After changing system settings, opt in explicitly.
  await tab.evaluate(() => {
    localStorage.setItem('qa:notification-permission', 'granted');
    window.dispatchEvent(new Event('focus'));
  });
  await settings.getByRole('button', { name: '다시 확인', exact: true }).click();
  await enable.waitFor();
  assert.equal(await tab.evaluate(() => localStorage.getItem('shareroom:push-device')), null);
  const bind = tab.waitForResponse(r => r.url().includes('/api/push/native-devices/') && r.request().method() === 'PUT', { timeout: 12000 });
  await enable.click();
  const binding = await bind;
  assert.equal(binding.status(), 200);
  await tab.getByRole('button', { name: '이 기기 알림 끄기' }).waitFor();
  assert.equal(await tab.evaluate(() => localStorage.getItem('qa:notification-requests')), prompts);
  const device = await tab.evaluate(() => JSON.parse(localStorage.getItem('shareroom:push-device')).id);
  assert.equal(new URL(binding.url()).pathname, '/api/push/native-devices/' + device);
  console.log('PASS native subscription after denied permission recovery');
  const { token } = await (await tab.request.get(address + '/api/csrf')).json();
  const headers = { 'X-CSRF-TOKEN': token, 'Idempotency-Key': randomUUID() };
  const day = '2090-06-12';
  const saved = await tab.request.post(address + '/api/planner/events', { headers,
    data: { title: '외래 진료', startsAt: day + 'T09:00:00+09:00', endsAt: null, memo: null } });
  assert.equal(saved.status(), 201);
  const event = await saved.json();
  console.log('Opening scheduled event');
  await tab.goto(address + '/today#date-' + day);
  await tab.getByRole('button', { name: '월간 캘린더' }).click();
  const calendar = tab.getByRole('region', { name: '월간 캘린더' });
  await calendar.getByRole('button', { name: day + ', 일정 1개, 외래 진료' }).waitFor();
  await calendar.getByRole('button', { name: '다음 달' }).click();
  await calendar.getByRole('heading', { name: '2090년 7월' }).waitFor();
  await calendar.getByRole('button', { name: '이전 달' }).click();
  await calendar.getByRole('button', { name: day + ', 일정 1개, 외래 진료' }).waitFor();
  await calendar.screenshot({ path: resolve(output, 'planner-month-mobile.png') });
  await calendar.getByRole('button', { name: day + ', 일정 1개, 외래 진료' }).click();
  await tab.getByRole('button', { name: '외래 진료 편집' }).waitFor();
  assert.equal(await tab.locator('#planner-schedule-heading').evaluate(el => el === document.activeElement), true);
  console.log('PASS monthly calendar navigation, selected event and mobile detail');
  const entry = tab.getByRole('region', { name: '선택한 날짜 일정', exact: true }).getByRole('listitem')
    .filter({ has: tab.getByRole('button', { name: event.title + ' 편집', exact: true }) });
  await entry.getByRole('button', { name: '개인 알림 설정', exact: true }).click();
  await tab.getByRole('button', { name: '알림 켜기', exact: true }).click();
  await tab.getByRole('button', { name: '10분 미루기' }).click();
  await tab.locator('time[datetime="2090-06-12T00:10:00Z"]').waitFor();
  const reminder = (await (await tab.request.get(address + '/api/planner/reminders')).json()).items.find(r => r.targetId === event.id);
  const url = '/personal-reminders/' + reminder.id;
  console.log('PASS schedule and snooze through the planner');
  const data = await deliverPush(tab, address, { url, tag: 'personal-' + reminder.id }, '개인 일정 알림이에요.');
  await verifyWorkerClickPaths(address, data, tab);
  await tab.getByRole('heading', { name: event.title }).waitFor();
  assert.equal(await tab.getByRole('navigation').getByRole('link', { name: '오늘', exact: true }).getAttribute('aria-current'), 'location');
  await tab.screenshot({ path: resolve(output, '55-personal-reminder-mobile.png') });
  await tab.getByRole('link', { name: '플래너에서 항목 열기' }).click();
  await tab.waitForURL(address + '/today#date-' + day + '-event-' + event.id);
  await tab.getByRole('button', { name: event.title + ' 편집' }).waitFor();
  await other.goto(address + url);
  await signIn(other, 'repeat-f');
  await other.getByText(/이 계정에서 항목을 열 수 없어요/).waitFor();
  assert.equal(await other.getByText(event.title).count(), 0);
  const otherCsrf = (await (await other.request.get(address + '/api/csrf')).json()).token;
  const deviceUrl = address + '/api/push/native-devices/' + device;
  assert.equal((await other.request.delete(deviceUrl, { headers: { 'X-CSRF-TOKEN': otherCsrf } })).status(), 404);
  assert.equal((await other.request.put(deviceUrl, { headers: { 'X-CSRF-TOKEN': otherCsrf },
    data: { platform: 'ANDROID', deliveryToken: device } })).status(), 404);
  await tab.goto(address + url);
  await tab.getByRole('button', { name: '이 항목 알림 끄기' }).click();
  await tab.getByText('알림을 껐어요.', { exact: true }).waitFor();
  await tab.reload();
  await tab.getByText(/이 계정에서 항목을 열 수 없어요/).waitFor();
  await tab.goto(address + '/notifications');
  await tab.getByRole('button', { name: '이 기기 알림 끄기' }).click();
  await tab.getByRole('button', { name: '이 기기 알림 켜기' }).waitFor();
  await tab.reload();
  await tab.getByRole('button', { name: '이 기기 알림 켜기' }).waitFor();
  await tab.goto(address + '/today');
  await tab.getByRole('heading', { name: '오늘', exact: true }).waitFor();
  assert.equal(await tab.getByRole('button', { name: '알림 받기', exact: true }).count(), 0);
  assert.equal((await tab.request.get(address + '/api/push/subscriptions/' + device)).status(), 404);
  assert.equal((await tab.request.put(deviceUrl, { headers, data: { platform: 'ANDROID', deliveryToken: device } })).status(), 404);
  console.log('PASS personal push opens its item; another account, disabled reminder and revoked device are blocked');
  await tab.goto(address + '/notifications');
  // Unlike denial, an unanswered prompt retains the user's intent and resumes on focus.
  await tab.evaluate(() => {
    localStorage.setItem('qa:notification-permission', 'default');
    localStorage.setItem('qa:notification-choice', 'default');
  });
  await enable.click();
  await tab.waitForFunction(() => localStorage.getItem('shareroom:push-permission-request'));
  const resumed = tab.waitForResponse(r => r.url().includes('/api/push/native-devices/') && r.request().method() === 'PUT', { timeout: 12000 });
  await tab.evaluate(() => {
    localStorage.setItem('qa:notification-permission', 'granted');
    window.dispatchEvent(new Event('focus'));
  });
  assert.equal((await resumed).status(), 200);
  await settings.getByRole('button', { name: '이 기기 알림 끄기', exact: true }).click();
  await enable.waitFor();
  console.log('PASS pending Android enrollment resumes on focus after a system grant');
  const signingOut = await holdRegistration(tab.context(), address);
  await tab.getByRole('button', { name: '이 기기 알림 켜기' }).click();
  await signingOut.registered;
  try {
    await tab.getByRole('button', { name: '로그아웃', exact: true }).click();
    await tab.getByRole('link', { name: 'Google로 로그인' }).waitFor();
  } finally { signingOut.release(); }
  await tab.waitForFunction(() => !localStorage.getItem('qa:browser-push-subscription')
    && !localStorage.getItem('shareroom:push-device'));
  console.log('PASS logout releases late enrollment in the original browser session');
  await other.context().close();
  await tab.context().close();
}
