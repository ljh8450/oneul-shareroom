const invitePath = '/invite';
export const notificationsPath = '/notifications';
export const inboxPath = '/inbox';
export const supportPath = '/support';
export const operationsPath = '/operations';
export const profilePath = '/profile';
export const plannerPath = '/planner';
export const friendsPath = '/friends';
export const studyPath = '/friends/study';
const friendKey = 'shareroom:friend-invite';
let friendToken: string | null = null;
export function clearFriendInvite() {
  friendToken = null;
  writeTab(friendKey, null);
}

export function friendInvite() {
  const token = friendToken ?? readTab(friendKey);
  return token && tokenPattern.test(token) ? token : null;
}

const inviteKey = 'shareroom:pending-invite';
const returnKey = 'shareroom:team-return';
const routeId = '([\\da-f]{8}-(?:[\\da-f]{4}-){3}[\\da-f]{12})';
const teamRoute = new RegExp('^/teams/' + routeId + '$', 'i');
const meetingRoute = new RegExp('^/teams/' + routeId + '/meetings/' + routeId + '(/finalize)?$', 'i');
export const minutesFragment = new RegExp('^#minutes-' + routeId + '$', 'i');
export const cheersFragment = new RegExp('^#cheers(?:-' + routeId + ')?$', 'i');
export const friendFragment = new RegExp('^#(chat|request)-' + routeId + '$', 'i');
const todayTask = new RegExp('^#task-' + routeId + '$', 'i');
const todayDate = new RegExp('^#date-((?!0000)\\d{4}-\\d{2}-\\d{2})(?:-(event|routine|task)-' + routeId + ')?$', 'i');
const personalRoute = new RegExp('^/personal-reminders/' + routeId + '$', 'i');
export function personalReminderPath(id: string | undefined) {
  const path = '/personal-reminders/' + id;
  return personalRoute.test(path) ? path : undefined;
}

const todayReturn = (path: string) => {
  const index = path.indexOf('#');
  const page = index < 0 ? path : path.slice(0, index);
  return (page === '/today' || page === plannerPath)
    && (index < 0 || todayTask.test(path.slice(index)) || todayDate.test(path.slice(index)));
};
const teamReturn = (path: string) => {
  const [pathname, hash] = path.split('#');
  return path === '/teams' || path === invitePath || path === notificationsPath || path === profilePath || path === inboxPath
    || path === supportPath || path === operationsPath || path === studyPath || (pathname === friendsPath && (!hash || friendFragment.test('#' + hash)))
    || personalRoute.test(path) || todayReturn(path) || (teamRoute.test(pathname)
      && (!hash || ['team-notices', 'team-reminders', 'team-chat', 'team-invites', 'team-settings'].includes(hash)
        || cheersFragment.test('#' + hash)))
    || (meetingRoute.test(pathname) && (!hash || minutesFragment.test('#' + hash)
      || ((hash === 'live-stage' || hash === 'meeting-chat') && !pathname.endsWith('/finalize'))));
};
const tokenPattern = /^[A-Za-z0-9_-]{32,256}$/;
let pageInvite: string | null = null;

export const teamNavigation = 'shareroom:navigate';

export function workspaceLink(url: URL) {
  return url.origin === window.location.origin && !url.search
    && (url.pathname === '/' || url.pathname === '/teams' || url.pathname === notificationsPath || url.pathname === profilePath || url.pathname === inboxPath
      || url.pathname === supportPath || url.pathname === operationsPath || url.pathname === friendsPath || url.pathname === studyPath
      || personalRoute.test(url.pathname) || todayReturn(url.pathname + url.hash)
      || teamRoute.test(url.pathname) || meetingRoute.test(url.pathname));
}

export function navigateTo(path: string, { replace = false, guide }: { replace?: boolean; guide?: 'leader' | 'member' } = {}) {
  if (path === window.location.pathname + window.location.search + window.location.hash) return;
  const state = guide ? { guide } : null;
  if (replace) window.history.replaceState(state, '', path);
  else window.history.pushState(state, '', path);
  window.scrollTo(0, 0);
  window.dispatchEvent(new Event(teamNavigation));
}

function readTab(key: string): string | null {
  try {
    return window.sessionStorage.getItem(key);
  } catch {
    return null;
  }
}

function writeTab(key: string, value: string | null) {
  try {
    if (value === null) window.sessionStorage.removeItem(key);
    else window.sessionStorage.setItem(key, value);
  } catch {
    // The current page can still use the invite if tab storage is unavailable.
  }
}

export function captureInvite() {
  const url = new URL(window.location.href);
  if (url.pathname === friendsPath && friendFragment.test(url.hash)) {
    clearFriendInvite();
    return;
  }
  if (url.pathname === friendsPath && url.hash) {
    const values = new URLSearchParams(url.hash.slice(1)).getAll('invite');
    friendToken = values.length === 1 && tokenPattern.test(values[0]) ? values[0] : null;
    writeTab(friendKey, friendToken);
    url.hash = '';
    window.history.replaceState(window.history.state, '', url);
    return;
  }
  if (url.pathname !== invitePath || !url.hash) return;
  const tokens = new URLSearchParams(url.hash.slice(1)).getAll('token');
  pageInvite = tokens.length === 1 && tokenPattern.test(tokens[0]) ? tokens[0] : null;
  writeTab(inviteKey, pageInvite);
  url.hash = '';
  window.history.replaceState(window.history.state, '', url);
}

export function clearInvite() {
  pageInvite = null;
  writeTab(inviteKey, null);
}

export function rememberTeamReturn() {
  const { pathname, hash } = window.location;
  const path = teamReturn(pathname + hash) ? pathname + hash : pathname;
  writeTab(returnKey, teamReturn(path) ? path : null);
}

export function clearTeamReturn() {
  writeTab(returnKey, null);
}

export function restoreTeamReturn() {
  const url = new URL(window.location.href);
  const path = readTab(returnKey);
  clearTeamReturn();
  if (url.pathname === '/' && path && teamReturn(path)) {
    const destination = new URL(path, url.origin);
    url.pathname = destination.pathname;
    url.hash = destination.hash;
    window.history.replaceState(window.history.state, '', url);
  }
  if (url.pathname !== invitePath) clearInvite();
  if (url.pathname !== friendsPath) clearFriendInvite();
}

export function teamPath(id: string) {
  return '/teams/' + encodeURIComponent(id);
}

export function meetingPath(teamId: string, meetingId: string) {
  return teamPath(teamId) + '/meetings/' + encodeURIComponent(meetingId);
}

export function readTeamEntry() {
  const path = window.location.pathname;
  const personal = personalRoute.exec(path);
  if (personal) return { kind: 'personal-reminder', id: personal[1] } as const;
  if (path === notificationsPath) return { kind: 'notifications' } as const;
  if (path === inboxPath) return { kind: 'inbox' } as const;
  if (path === supportPath) return { kind: 'support' } as const;
  if (path === operationsPath) return { kind: 'operations' } as const;
  if (path === profilePath) return { kind: 'profile' } as const;
  if (path === friendsPath) return { kind: 'friends' } as const;
  if (path === studyPath) return { kind: 'study' } as const;
  if (path === '/' || path === '/today' || path === plannerPath) {
    const hash = window.location.hash;
    const day = todayDate.exec(hash);
    const taskId = day?.[2]?.toLowerCase() === 'task' ? day[3] : todayTask.exec(hash)?.[1];
    return { kind: path === plannerPath ? 'planner' : 'today', taskId: taskId?.toLowerCase() ?? null, date: day?.[1] ?? null } as const;
  }
  if (path === invitePath) {
    const saved = pageInvite ?? readTab(inviteKey);
    const token = saved && tokenPattern.test(saved) ? saved : null;
    return { kind: 'invite', token } as const;
  }
  const directTeam = teamRoute.exec(path);
  if (directTeam) return { kind: 'detail', id: directTeam[1] } as const;
  const directMeeting = meetingRoute.exec(path);
  if (directMeeting) return {
    kind: 'meeting', id: directMeeting[1], meetingId: directMeeting[2], finalize: Boolean(directMeeting[3]),
  } as const;
  if (path.startsWith('/teams/')) return { kind: 'not-found' } as const;
  return { kind: 'list' } as const;
}
