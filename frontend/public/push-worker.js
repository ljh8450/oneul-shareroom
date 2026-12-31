const uuid = '[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}';
const meetingRoute = new RegExp('^/teams/' + uuid + '/meetings/(' + uuid + ')$', 'i');
const personalRoute = new RegExp('^/personal-reminders/(' + uuid + ')$', 'i');
const noticeTag = new RegExp('^notice-' + uuid + '$', 'i');

// Lock screens may show only fixed copy for the validated destination.
const preparations = [
  '팀장 준비 · 진행 순서와 준비 상태를 확인하세요.',
  '멤버 준비 · 회차 자료와 내 담당 항목을 확인하세요.',
];
const friendChanges = [
  '친구 요청이 도착했어요.',
  '친구가 요청을 수락했어요.',
  '친구 채팅에 새 메시지가 있어요.',
];
const inboxMessages = [
  ...friendChanges,
  '친구가 응원을 보냈어요.',
  '친구가 달성을 축하해 줬어요.',
  '친구가 팀에 초대했어요.',
  '팀 채팅에 새 메시지가 있어요.',
  '통화 채팅에 새 메시지가 있어요.',
  '팀에서 응원을 받았어요.',
  '팀에서 달성 축하를 받았어요.',
  '새 팀 공지가 올라왔어요.',
  '나에게 보낸 팀 알림이 있어요.',
  '팀 회차 일정이 변경됐어요.',
  '다음 회차 준비 사항을 확인하세요.',
  '새 회의록이 공개됐어요.',
  '회의록에서 담당자로 지정됐어요.',
  ...preparations,
];
const personalMessages = [
  '할 일 알림 시간이에요.',
  '개인 일정 알림 시간이에요.',
  '루틴 알림 시간이에요.',
];

// This push-only worker has no fetch handler or page cache to migrate.
self.addEventListener('install', event => event.waitUntil(self.skipWaiting()));
self.addEventListener('activate', event => event.waitUntil(self.clients.claim()));

self.addEventListener('push', event => {
  let payload;
  try {
    payload = event.data?.json();
  } catch {
    return;
  }
  const meeting = typeof payload?.url === 'string' && meetingRoute.exec(payload.url);
  if (typeof payload?.tag !== 'string') return;
  const inbox = payload.url === '/inbox' && noticeTag.test(payload.tag);
  const personal = typeof payload.url === 'string' && personalRoute.exec(payload.url);
  const validPersonal = personal && payload.tag === 'personal-' + personal[1];
  if (!validPersonal && !inbox && (!meeting || !new RegExp('^meeting-' + meeting[1] + '-[1-9][0-9]*$', 'i').test(payload.tag))) return;
  const messages = validPersonal ? personalMessages : inbox ? inboxMessages : preparations;
  const fallback = validPersonal ? '개인 일정 알림이에요.' : inbox ? '새 알림이 도착했어요.' : '회차가 곧 시작돼요.';
  const shown = self.registration.showNotification('오늘, 공유함', {
    body: messages.find(message => message === payload.body) ?? fallback,
    icon: '/icons/icon-192.png?v=2',
    tag: payload.tag,
    data: { url: validPersonal ? personal[0] : inbox ? '/inbox' : meeting[0] },
  });
  // The foreground inbox can update without waiting for its polling interval.
  event.waitUntil(inbox ? shown.then(async () => {
    const windows = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    for (const client of windows) {
      client.postMessage('inbox-changed');
      if (friendChanges.includes(payload.body)) client.postMessage('friends-changed');
    }
  }) : shown);
});

self.addEventListener('notificationclick', event => {
  const path = event.notification.data?.url;
  event.notification.close();
  if (typeof path !== 'string' || (path !== '/inbox' && path !== '/notifications'
    && !meetingRoute.test(path) && !personalRoute.test(path))) return;
  event.waitUntil(openWorkspace(path));
});

async function openWorkspace(path) {
  const target = new URL(path, self.location.origin).href;
  const windows = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  const appWindows = windows.filter(client => {
    const url = new URL(client.url);
    return url.origin === self.location.origin && !['/demo.html', '/demo-app.html'].includes(url.pathname);
  });
  const existing = appWindows.find(client => client.url === target) ?? appWindows[0];
  if (existing) {
    // Reload even at the same address so the app verifies the current session and team access.
    const navigated = await existing.navigate(target).catch(() => null);
    if (navigated) {
      try { await navigated.focus(); return; }
      catch { /* The iOS window may have been discarded while navigating. */ }
    }
  }
  return self.clients.openWindow(target);
}
