const invitePath = '/invite';
const inviteKey = 'shareroom:pending-invite';
const returnKey = 'shareroom:team-return';
const teamRoute = /^\/teams\/([\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12})$/i;
const tokenPattern = /^[A-Za-z0-9_-]{32,256}$/;
let pageInvite: string | null = null;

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
  const path = window.location.pathname;
  writeTab(returnKey, path === invitePath || teamRoute.test(path) ? path : null);
}

export function clearTeamReturn() {
  writeTab(returnKey, null);
}

export function restoreTeamReturn() {
  const url = new URL(window.location.href);
  const path = readTab(returnKey);
  clearTeamReturn();
  if (url.pathname === '/' && path && (path === invitePath || teamRoute.test(path))) {
    url.pathname = path;
    window.history.replaceState(window.history.state, '', url);
  }
  if (url.pathname !== invitePath) clearInvite();
}

export function teamPath(id: string) {
  return '/teams/' + encodeURIComponent(id);
}

export function readTeamEntry() {
  const path = window.location.pathname;
  if (path === invitePath) {
    const saved = pageInvite ?? readTab(inviteKey);
    const token = saved && tokenPattern.test(saved) ? saved : null;
    return { kind: 'invite', token } as const;
  }
  const directTeam = teamRoute.exec(path);
  if (directTeam) return { kind: 'detail', id: directTeam[1] } as const;
  if (path.startsWith('/teams/')) return { kind: 'not-found' } as const;
  return { kind: 'list' } as const;
}
