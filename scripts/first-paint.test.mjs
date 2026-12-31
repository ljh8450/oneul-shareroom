// Run against the actual output of npm run build, after Vite has resolved @import.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { runInNewContext } from 'node:vm';

const read = file => readFileSync(new URL('../frontend/dist/' + file, import.meta.url), 'utf8');

test('the opening screen and sign-in controls have styles without a second request', () => {
  const html = read('index.html');
  const head = html.slice(0, html.indexOf('</head>'));
  const css = head.match(/<style id="entry-styles">([\s\S]*?)<\/style>/)?.[1];
  assert.ok(css, 'Expected the compiled entry styles in the HTML head');
  assert.doesNotMatch(css, /@import\b/i);
  assert.doesNotMatch(head, /<link\b[^>]*\brel=["']stylesheet["']/i);
  for (const selector of ['.start-view', '.start-track', '.demo-entry', '.google-sign-in', '.app-consent']) {
    assert.ok(css.includes(selector), 'Missing initial style for ' + selector);
  }
  assert.match(html, /<a\b[^>]*href="\/demo\.html"/);
  assert.match(html, /<noscript>[\s\S]*?JavaScript[\s\S]*?<\/noscript>/);
});

test('the standalone demo retains its separate stylesheet', () => {
  const demo = read('demo.html');
  assert.doesNotMatch(demo, /id="entry-styles"/);
  assert.match(demo, /<link\b[^>]*\brel="stylesheet"[^>]*\bhref="\/assets\/demo-[^"]+\.css"/);
});

function start(pathname = '/', options = {}) {
  const script = [...read('index.html').matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/g)]
    .find(([, code]) => code.includes('window.takeOpeningSession'))?.[1];
  assert.ok(script, 'The entry request must be part of the initial document');
  const window = new EventTarget();
  const document = new EventTarget();
  const requests = [];
  let timeout;
  document.hidden = options.hidden;
  const location = { pathname, hash: options.hash ?? '' };
  runInNewContext(script, {
    window: Object.assign(window, { AbortController }), location, document, performance,
    addEventListener: window.addEventListener.bind(window),
    removeEventListener: window.removeEventListener.bind(window),
    AbortController,
    sessionStorage: { getItem: key => key === 'shareroom:team-return' && options.returnTo },
    setTimeout: fn => { timeout = fn; }, clearTimeout: () => { timeout = undefined; },
    fetch: (url, init) => { requests.push({ url, init }); return Promise.resolve({status:401}); },
  });
  return { window, document, location, requests, expire: () => timeout?.() };
}

test('the opening GET is private, abortable and single use', async () => {
  for (const path of ['/', '/today', '/teams']) {
    const { window, requests, expire } = start(path);
    const header = path === '/teams' ? 'X-Include-Teams' : 'X-Include-Today';
    assert.equal(requests.length, 1);
    const [{ url, init }] = requests;
    assert.equal(url, '/api/me');
    assert.equal(init.cache, 'no-store');
    assert.equal(init.credentials, 'same-origin');
    assert.equal(init.headers[header], '1');
    const controller = new AbortController();
    assert.equal((await window.takeOpeningSession(header, controller.signal)).status, 401);
    assert.equal(window.takeOpeningSession, undefined);
    expire();
    assert.equal(init.signal.aborted, false);
    controller.abort();
    assert.equal(init.signal.aborted, true);
  }
});

test('skip return destinations and discard provisional reads when context changes', () => {
  for (const [path, options] of [['/friends'], ['/invite'], ['/today', {hash:'#schedule'}],
    ['/', {returnTo:'/teams'}], ['/', {hidden:true}]]) assert.equal(start(path, options).requests.length, 0);
  for (const change of [
    s => s.expire(),
    s => s.window.dispatchEvent(new Event('pagehide')),
    s => s.document.dispatchEvent(new Event('visibilitychange')),
    s => s.window.dispatchEvent(Object.assign(new Event('storage'), {key:'shareroom:session-changed'})),
    s => s.window.takeOpeningSession('X-Include-Teams', new AbortController().signal),
  ]) {
    const state = start();
    change(state);
    assert.equal(state.requests[0].init.signal.aborted, true);
    assert.equal(state.window.takeOpeningSession, undefined);
  }
});
