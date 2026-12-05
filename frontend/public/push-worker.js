const uuid = '[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}';
const meetingRoute = new RegExp('^/teams/' + uuid + '/meetings/(' + uuid + ')$', 'i');
const personalRoute = new RegExp('^/personal-reminders/(' + uuid + ')$', 'i');
const noticeTag = new RegExp('^notice-' + uuid + '$', 'i');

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
  event.waitUntil(self.registration.showNotification('오늘, 공유함', {
    body: validPersonal ? '개인 일정 알림이에요.' : inbox ? '새 알림이 도착했어요.' : '회차가 곧 시작돼요.',
    icon: '/icons/icon-192.png',
    tag: payload.tag,
    data: { url: validPersonal ? personal[0] : inbox ? '/inbox' : meeting[0] },
  }));
});

self.addEventListener('notificationclick', event => {
  const path = event.notification.data?.url;
  event.notification.close();
  if (typeof path !== 'string' || (path !== '/inbox' && !meetingRoute.test(path) && !personalRoute.test(path))) return;
  event.waitUntil(openWorkspace(path));
});

async function openWorkspace(path) {
  const target = new URL(path, self.location.origin).href;
  const windows = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  const appWindows = windows.filter(client => new URL(client.url).origin === self.location.origin);
  const existing = appWindows.find(client => client.url === target) ?? appWindows[0];
  if (existing) {
    // Reload even at the same address so the app verifies the current session and team access.
    const navigated = await existing.navigate(target).catch(() => null);
    if (navigated) return navigated.focus().catch(() => {});
  }
  return self.clients.openWindow(target);
}
