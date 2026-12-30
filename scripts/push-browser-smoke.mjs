import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { setTimeout } from 'node:timers/promises';
import { runInNewContext } from 'node:vm';

const button = (tab, name) => tab.getByRole('button', { name, exact: true });
const heading = (tab, name) => tab.getByRole('heading', { name, exact: true });
const text = (tab, value) => tab.getByText(value, { exact: true });
const nav = (tab, name) => tab.getByRole('navigation', { name: '주요 탐색' }).getByRole('link', { name, exact: true });
const teamName = '푸시 인수 팀';
const meetingTitle = '알림을 확인할 회차';
const deviceOn = '이 기기 알림 켜기';
const deviceOff = '이 기기 알림 끄기';
const config = {
  keys: {
    p256dh: 'BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4',
    auth: 'BTBZMqHH6r4Tts7J_aSIgg',
  },
};
const subscriptionKey = 'qa:browser-push-subscription';
const receiptKey = 'shareroom:push-device';
const focused = locator => locator.evaluate(element => element === document.activeElement);

export async function mockBrowserPush(tab) {
  await tab.addInitScript(({ keys, storageKey }) => {
    Object.defineProperty(Notification, 'permission', {
      configurable: true,
      get: () => localStorage.getItem('qa:notification-permission') ?? 'default',
    });
    Notification.requestPermission = async () => {
      const permission = localStorage.getItem('qa:notification-choice') ?? 'granted';
      localStorage.setItem('qa:notification-permission', permission);
      localStorage.setItem('qa:notification-requests', String(1 + Number(localStorage.getItem('qa:notification-requests'))));
      return permission;
    };
    function asSubscription(endpoint) {
      return {
        endpoint, options: { applicationServerKey: null },
        toJSON: () => ({ endpoint, keys }),
        unsubscribe: async () => {
          localStorage.removeItem(storageKey);
          return true;
        },
      };
    }
    PushManager.prototype.getSubscription = async () => {
      const endpoint = localStorage.getItem(storageKey);
      return endpoint ? asSubscription(endpoint) : null;
    };
    PushManager.prototype.subscribe = async ({ userVisibleOnly, applicationServerKey }) => {
      if (!userVisibleOnly || applicationServerKey.length !== 65 || Notification.permission !== 'granted') {
        throw new Error('Invalid subscription options');
      }
      const endpoint = 'https://fcm.googleapis.com/fcm/send/mock-' + crypto.randomUUID();
      localStorage.setItem(storageKey, endpoint);
      return asSubscription(endpoint);
    };
  }, { keys: config.keys, storageKey: subscriptionKey });
}

async function fixtureState(oidc, kind, id) {
  const url = new URL('/browser-fixture/push', oidc);
  url.search = new URLSearchParams({ kind, id }).toString();
  const response = await fetch(url);
  assert.equal(response.status, 200);
  return response.json();
}

export async function deliverPush(tab, address, payload, body = '회차가 곧 시작돼요.') {
  const cdp = await tab.context().newCDPSession(tab);
  const registrations = new Map();
  cdp.on('ServiceWorker.workerRegistrationUpdated', event => {
    for (const registration of event.registrations) registrations.set(registration.scopeURL, registration);
  });
  try {
    await cdp.send('ServiceWorker.enable');
    await tab.evaluate(() => navigator.serviceWorker.ready.then(worker => worker.scope));
    const scope = address + '/';
    for (let attempt = 0; !registrations.has(scope) && attempt < 30; attempt++) await setTimeout(100);
    assert.ok(registrations.has(scope), 'Chrome registered the real notification service worker');
    const worker = tab.context().serviceWorkers().find(candidate => candidate.url().endsWith('/push-worker.js'));
    assert.ok(worker, 'the notification worker is running');
    await worker.evaluate(() => {
      // Headless Chrome can call the native display API but may keep no OS notification history.
      const show = self.registration.showNotification.bind(self.registration);
      self.registration.showNotification = async (title, options) => {
        await show(title, options);
        self.observedNotification = { title, body: options.body, data: options.data, tag: options.tag };
      };
    });
    await cdp.send('ServiceWorker.deliverPushMessage', {
      origin: address, registrationId: registrations.get(scope).registrationId, data: JSON.stringify(payload),
    });
    let notice;
    for (let attempt = 0; !notice && attempt < 60; attempt++) {
      notice = await worker.evaluate(() => self.observedNotification);
      if (!notice) await setTimeout(150);
    }
    assert.deepEqual(notice, {
      title: '오늘, 공유함', body, data: { url: payload.url }, tag: payload.tag,
    });
    return notice.data;
  } finally {
    await cdp.detach();
  }
}

export async function verifyWorkerClickPaths(address, data, member) {
  const script = await readFile(new URL('../frontend/dist/push-worker.js', import.meta.url), 'utf8');
  const handlers = new Map();
  const navigations = [];
  let windows = [];
  const clients = {
    matchAll: async () => windows,
    openWindow: async url => { navigations.push(['new', url]); },
  };
  runInNewContext(script, { URL, self: {
    location: { origin: address }, clients, addEventListener: (type, handler) => handlers.set(type, handler),
  } });
  const click = async url => {
    let task;
    handlers.get('notificationclick')({
      notification: { data: { url }, close() {} },
      waitUntil: next => { task = next; },
    });
    await task;
  };
  await click('https://example.test/outside');
  assert.deepEqual(navigations, []);
  await click(data.url);
  assert.deepEqual(navigations, [['new', address + data.url]]);
  windows = [{ url: member.url(), navigate: async target => {
    navigations.push(['existing', target]);
    await member.goto(target);
    return { focus: async () => { await member.bringToFront(); } };
  } }];
  await click(data.url);
  assert.deepEqual(navigations.at(-1), ['existing', address + data.url]);
  return { reopen: () => click(data.url), newUrl: navigations[0][1] };
}

export async function exercisePush({ page, signIn, expire, address, oidc, output }) {
  const leader = await page({ width: 1440, height: 900 });
  const member = await page({ width: 390, height: 844 });
  await mockBrowserPush(leader);
  await mockBrowserPush(member);
  await member.context().grantPermissions(['notifications'], { origin: address });

  await leader.goto(address + '/teams');
  await signIn(leader, 'push-a');
  await heading(leader, '내 팀').waitFor();
  await nav(leader, '알림 설정').click();
  await heading(leader, '알림 설정').waitFor();
  assert.equal(await focused(heading(leader, '알림 설정')), true);
  const manifestSession = await leader.context().newCDPSession(leader);
  const manifest = await manifestSession.send('Page.getAppManifest');
  assert.equal(JSON.parse(manifest.data).display, 'standalone');
  const icons = JSON.parse(manifest.data).icons;
  assert.ok(icons.some(icon => icon.sizes === '192x192'));
  assert.ok(icons.some(icon => icon.sizes === '512x512' && icon.purpose === 'maskable'));
  await manifestSession.detach();
  await leader.evaluate(() => {
    const event = new Event('beforeinstallprompt', { cancelable: true });
    event.prompt = async () => ({ outcome: 'accepted' });
    window.dispatchEvent(event);
  });
  await button(leader, '앱 설치하기').click();
  await text(leader, '앱이 설치됐어요.').waitFor();
  assert.equal(await focused(heading(leader, '앱 설치')), true);
  await button(leader, deviceOn).click();
  await button(leader, deviceOff).waitFor();
  await button(leader, deviceOff).click();
  await button(leader, deviceOn).waitFor();
  await leader.evaluate(() => Reflect.deleteProperty(window, 'PushManager'));
  await leader.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await leader.getByRole('status').filter({ hasText: '이 환경에서는 알림을 받을 수 없어요' }).waitFor();
  await nav(leader, '오늘').click();
  await heading(leader, '오늘').waitFor();
  await nav(leader, '팀').click();
  await button(leader, '팀 만들기').click();
  await leader.getByRole('textbox', { name: '팀 이름' }).fill(teamName);
  await button(leader, '팀 생성').click();
  await heading(leader, teamName).waitFor();
  const team = leader.url();
  await button(leader, '멤버 초대').click();
  await button(leader, '초대 링크 발급 · QR 보기').click();
  const invitation = new URL(await leader.getByRole('textbox', { name: '공유할 초대 링크' }).inputValue());
  await member.goto(address + invitation.pathname + invitation.hash);
  await signIn(member, 'push-b');
  await button(member, '초대 수락').click();
  await heading(member, teamName).waitFor();
  await leader.locator('.view-choices button[data-view="회차"]').click();
  await button(leader, '첫 회차 만들기').click();
  await leader.getByRole('textbox', { name: '회차 제목', exact: true }).fill(meetingTitle);
  await button(leader, '회차 생성').click();
  await heading(leader, meetingTitle).waitFor();
  const meeting = leader.url();
  const path = new URL(meeting).pathname;
  const id = path.split('/').at(-1);
  const payload = { title: '오늘, 공유함', body: '회차가 곧 시작돼요.', url: path, tag: 'meeting-' + id + '-3' };

  await member.goto(meeting);
  await heading(member, meetingTitle).waitFor();
  await member.route(address + '/api' + path + '/reminder',
    route => route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } }), { times: 1 });
  const enableReminder = button(member, '회차 알림 켜기');
  await enableReminder.focus();
  await member.keyboard.press('Enter');
  await member.getByRole('alert').filter({ hasText: '알림 설정을 저장했는지 확인하지 못했어요' }).waitFor();
  assert.equal(await text(member, '이 회차의 알림이 꺼져 있어요.').isVisible(), true);
  assert.equal(await focused(enableReminder), true);
  await member.keyboard.press('Enter');
  await button(member, '회차 알림 끄기').waitFor();
  assert.equal(await focused(button(member, '회차 알림 끄기')), true);
  await text(member, '시작 시각이 확정되면 알림을 예약해요.').waitFor();
  await member.getByRole('region', { name: '회차 알림' }).getByRole('link', { name: '알림 설정' }).waitFor();
  await member.reload();
  await button(member, '회차 알림 끄기').waitFor();
  await member.screenshot({ path: resolve(output, 'push-01-unscheduled.png'), fullPage: true });
  assert.deepEqual(await fixtureState(oidc, 'jobs', id), []);

  const document = await member.evaluate(() => performance.timeOrigin);
  await member.getByRole('region', { name: '회차 알림' }).getByRole('link', { name: '알림 설정' }).click();
  await heading(member, '알림 설정').waitFor();
  assert.equal(await member.evaluate(() => performance.timeOrigin), document);
  assert.equal(await member.evaluate(() => localStorage.getItem('qa:notification-requests')), null);
  await member.evaluate(() => localStorage.setItem('qa:notification-choice', 'denied'));
  await button(member, deviceOn).focus();
  await member.keyboard.press('Enter');
  await member.getByRole('status').filter({ hasText: '알림이 차단됐어요' }).waitFor();
  assert.equal(await focused(button(member, '다시 확인')), true);
  await member.screenshot({ path: resolve(output, 'push-02-permission-denied.png'), fullPage: true });
  await nav(member, '오늘').click();
  await heading(member, '오늘').waitFor();
  await nav(member, '알림 설정').click();
  await heading(member, '알림 설정').waitFor();
  await member.evaluate(() => {
    localStorage.removeItem('qa:notification-permission');
    localStorage.removeItem('qa:notification-choice');
  });
  await button(member, '다시 확인').click();
  await button(member, deviceOn).waitFor();
  await member.route(address + '/api/push/subscriptions',
    route => route.fulfill({ status: 503, json: { code: 'SERVER_ERROR' } }), { times: 1 });
  await button(member, deviceOn).click();
  await member.getByRole('alert').filter({ hasText: '기기 알림 설정을 완료하지 못했어요' }).waitFor();
  assert.equal(await focused(button(member, deviceOn)), true);
  await button(member, deviceOn).click();
  await button(member, deviceOff).waitFor();
  assert.equal(await focused(button(member, deviceOff)), true);
  assert.equal(await member.evaluate(() => document.documentElement.scrollWidth), 390);
  await member.screenshot({ path: resolve(output, 'push-03-registered.png'), fullPage: true });
  const firstEndpoint = await member.evaluate(key => localStorage.getItem(key), subscriptionKey);
  assert.equal(await member.evaluate(async key => {
    const { id } = JSON.parse(localStorage.getItem(key));
    const { token } = await fetch('/api/csrf').then(response => response.json());
    return (await fetch('/api/push/subscriptions/' + id, {
      method: 'DELETE', headers: { 'X-CSRF-TOKEN': token },
    })).status;
  }, receiptKey), 204);
  await member.reload();
  await button(member, deviceOn).click();
  await button(member, deviceOff).waitFor();
  assert.notEqual(await member.evaluate(key => localStorage.getItem(key), subscriptionKey), firstEndpoint);

  const day = new Date(Date.now() + 8 * 86_400_000).toISOString().slice(0, 10);
  await button(leader, '일정 확정').click();
  await leader.getByLabel('시작 시각 (서울 기준)', { exact: true }).fill(day + 'T20:00');
  await button(leader, '일정 저장').click();
  await text(leader, '회차 일정을 저장했어요.').waitFor();
  await button(leader, '일정 편집').click();
  await leader.getByLabel('시작 시각 (서울 기준)', { exact: true }).fill(day + 'T21:00');
  await button(leader, '일정 저장').click();
  await button(leader, '일정 편집').waitFor();
  const jobs = await fixtureState(oidc, 'jobs', id);
  assert.deepEqual(jobs.map(job => [job.revision, job.status]), [[2, 'CANCELED'], [3, 'PENDING']]);
  assert.equal(jobs[1].dueAt, day + 'T11:50:00Z');

  const notification = await deliverPush(member, address, payload);
  const clicks = await verifyWorkerClickPaths(address, notification, member);
  await heading(member, meetingTitle).waitFor();
  assert.equal(member.url(), meeting);
  await button(member, '회차 알림 끄기').waitFor();
  const reminder = member.getByRole('region', { name: '회차 알림', exact: true });
  await reminder.getByText('이 기기 알림 켜짐', { exact: true }).waitFor();
  assert.equal(await reminder.getByRole('link', { name: '알림 설정' }).count(), 0);
  await member.screenshot({ path: resolve(output, 'push-04-meeting-from-notification.png'), fullPage: true });

  await expire('session', 'push-b');
  await clicks.reopen();
  await member.getByRole('alert').filter({ hasText: '로그인 시간이 만료됐어요' }).waitFor();
  await signIn(member, 'push-b');
  await heading(member, meetingTitle).waitFor();
  assert.equal(member.url(), clicks.newUrl);
  await leader.goto(team);
  await button(leader, '알림 멤버 멤버 제외').click();
  await leader.getByRole('dialog').getByRole('button', { name: '멤버 제외' }).click();
  await leader.getByRole('status').filter({ hasText: '멤버를 제외했어요' }).waitFor();
  await clicks.reopen();
  await heading(member, '회차를 열 수 없어요').waitFor();
  assert.equal(await heading(member, meetingTitle).count(), 0);
  assert.deepEqual((await fixtureState(oidc, 'jobs', id)).map(job => job.status), ['CANCELED', 'CANCELED']);

  const oldReceipt = await member.evaluate(key => JSON.parse(localStorage.getItem(key)), receiptKey);
  const oldEndpoint = await member.evaluate(key => localStorage.getItem(key), subscriptionKey);
  await button(member, '로그아웃').click();
  await text(member, '로그아웃했어요.').waitFor();
  assert.equal(await fixtureState(oidc, 'subscription', oldReceipt.id), false);
  await member.waitForFunction(key => !localStorage.getItem(key), subscriptionKey);
  await signIn(member, 'push-c');
  await heading(member, '전환 계정님, 안녕하세요.').waitFor();
  await nav(member, '알림 설정').click();
  await button(member, deviceOn).waitFor();
  // An orphan browser subscription must be retired before any registration POST.
  await member.evaluate(([key, endpoint]) => localStorage.setItem(key, endpoint), [subscriptionKey, oldEndpoint]);
  const responses = [];
  const record = response => {
    if (response.url() === address + '/api/push/subscriptions') {
      responses.push([response.status(), response.request().postDataJSON()?.endpoint === oldEndpoint]);
    }
  };
  member.on('response', record);
  await button(member, deviceOn).click();
  await button(member, deviceOff).waitFor();
  member.off('response', record);
  assert.deepEqual(responses, [[201, false]]);
  assert.notEqual(await member.evaluate(key => localStorage.getItem(key), subscriptionKey), oldEndpoint);
  assert.notEqual((await member.evaluate(key => JSON.parse(localStorage.getItem(key)), receiptKey)).accountId, oldReceipt.accountId);
  await clicks.reopen();
  await heading(member, '회차를 열 수 없어요').waitFor();
  assert.equal(await heading(member, meetingTitle).count(), 0);
  const newWindow = await page({ width: 1440, height: 900 });
  await newWindow.goto(clicks.newUrl);
  await text(newWindow, '로그인한 뒤 회차를 볼 수 있어요.').waitFor();
  await signIn(newWindow, 'push-a');
  await heading(newWindow, meetingTitle).waitFor();
  assert.equal(newWindow.url(), clicks.newUrl);
  await newWindow.context().close();
  console.log('PASS PWA install entry, desktop and 390px device settings, permission recovery, focus and same-tab navigation');
  console.log('PASS saved meeting preference, device registration retry, schedule replacement and job cancellation on removal');
  console.log('PASS Chrome notification display call, simulated click for existing/new app screens, session return and account switch');
  await leader.context().close();
  await member.context().close();
}
