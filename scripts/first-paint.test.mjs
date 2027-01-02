// Run against the actual output of npm run build, after Vite has resolved @import.
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import test from 'node:test';
import { runInNewContext } from 'node:vm';
import { brotliCompressSync } from 'node:zlib';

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

test('shared workspace styles arrive in one stylesheet in their original cascade order', () => {
  const files = readdirSync(new URL('../frontend/dist/assets/', import.meta.url));
  const styles = files.filter(name => /^(TeamWorkspace|teamLabels)-[\w-]+\.css$/.test(name));
  assert.equal(styles.length, 1);
  const css = read('assets/' + styles[0]);
  let last = -1;
  for (const selector of ['.field-assist-trigger', '.formatted-text', '.friend-picker', '.today-date', '.cheer-choices']) {
    const next = css.indexOf(selector);
    assert.ok(next > last, 'Missing or reordered ' + selector);
    last = next;
  }
});

test('the hosted demo has its own complete script and styles in the first response', () => {
  const demo = read('demo.html');
  assert.doesNotMatch(demo, /id="entry-styles"/);
  assert.doesNotMatch(demo, /<link\b[^>]*rel="(?:stylesheet|modulepreload)"|<script\b[^>]*src=/i);
  assert.match(demo, /<style>[^<]*\.task\b/);
  assert.match(demo, /<script type="module">[\s\S]*체험 초기화/);
});

test('linked demo reuses the home renderer and only requests the QR encoder on demand', () => {
  const home = read('index.html');
  const linked = read('demo-app.html');
  const imports = [...linked.matchAll(/import\([`'"](\/assets\/[\w-]+\.js)[`'"]\)/g)];
  assert.equal(imports.length, 2);
  assert.ok(home.includes('rel="modulepreload" crossorigin href="' + imports[0][1] + '"'));
  assert.ok(!home.includes('href="' + imports[1][1] + '"'));
  assert.ok(read(imports[1][1].slice(1)).includes('QRCodeSVG'));
  assert.doesNotMatch(linked, /<link\b[^>]*rel="(?:stylesheet|modulepreload)"|<script\b[^>]*src=/i);
  assert.match(linked, /<style>[^<]*\.task\b/);
  assert.match(linked, /체험 초기화/);
  assert.match(linked, /'\/demo\.html'\s*\+\s*location\.hash/);
  assert.ok(linked.indexOf('import(') < linked.indexOf('<style>'));
  assert.ok(linked.indexOf('demoRuntime.then(') > linked.indexOf('<div id="root">'));
  // The offline export has a smaller renderer. Bound both initial responses
  // by their previous production sizes, independent of the other's size.
  for (const [html, budget] of [[linked, 26481], [read('demo.html'), 84838]]) {
    assert.match(html, /#planner/);
    assert.ok(brotliCompressSync(html).length <= budget);
  }
  assert.match(home, /href="\/demo\.html#planner"/);
});

test('opening and guest images are in HTML without a separate logo request or duplicate entry JS copy', () => {
  const home = read('index.html');
  const [opening, guest] = home.split('<template id="guest-home">');
  const logo = /class="brand-logo" src="(data:image\/svg\+xml;[^"]+)"/;
  assert.match(opening, logo);
  assert.equal(guest.match(logo)?.[1], opening.match(logo)[1]);
  assert.doesNotMatch(home, /src="\/icons\/wordmark\.svg"/);
  const entry = read(home.match(/src="\/(assets\/index-[\w-]+\.js)"/)[1]);
  const images = [...guest.matchAll(/src="(data:image\/[^"]+)"/g)];
  assert.ok(images.length >= 3);
  for (const [, src] of images) assert.ok(!entry.includes(src));
});

function start(pathname = '/', options = {}) {
  const script = [...read('index.html').matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/g)]
    .find(([, code]) => code.includes('window.takeOpeningSession'))?.[1];
  assert.ok(script, 'The entry request must be part of the initial document');
  const window = new EventTarget();
  const document = new EventTarget();
  document.importNode = (source, deep) => { assert.equal(deep, true); return source.cloneNode(deep); };
  const link = new EventTarget();
  const root = {
    childNodes: ['opening'], contains: () => !!options.focused,
    replaceChildren(...nodes) { this.childNodes = nodes.map(node => node.querySelector ? 'guest' : node); },
    querySelector: () => link,
  };
  document.getElementById = id => id === 'root' ? root : {content:{cloneNode: () => ({
    querySelector: () => options.missing ? null : link,
  })}};
  const requests = [];
  let timeout;
  let frame, queued;
  document.readyState = 'loading';
  document.hidden = options.hidden;
  const location = { pathname, hash: options.hash ?? '', search: options.search ?? '' };
  const storage = new Map(options.storage);
  runInNewContext(script, {
    window: Object.assign(window, { AbortController, scheduler: options.scheduler && {
      postTask(fn, {priority}) { assert.equal(priority, 'user-blocking'); queued = fn; },
    }}), location, document,
    performance: { now: () => performance.now(), getEntriesByType: () => [
      { serverTiming: options.publicHome ? [{name:'guest-home'}] : [] },
    ] },
    addEventListener: window.addEventListener.bind(window),
    removeEventListener: window.removeEventListener.bind(window),
    AbortController,
    sessionStorage: {
      getItem: key => storage.get(key) || (key === 'shareroom:team-return' && options.returnTo),
      setItem: (key, value) => storage.set(key, value),
    },
    requestAnimationFrame: fn => { frame = fn; },
    setTimeout: (fn, delay) => { if (delay === 0) queued = fn; else timeout = fn; },
    clearTimeout: () => { timeout = undefined; },
    fetch: (url, init) => { requests.push({ url, init }); return options.pending ?? Promise.resolve(options.response ?? {status:401}); },
  });
  const parsed = () => {
    document.readyState = 'interactive';
    document.dispatchEvent(new Event('readystatechange'));
  };
  if (!options.streaming) parsed();
  return { window, document, location, requests, root, link, storage, expire: () => timeout?.(), parsed,
    frame: () => frame?.(), flush: () => queued?.() };
}

test('a fast anonymous response cannot mount a partially parsed template', async () => {
  for (const missing of [true, false]) {
    const s = start('/', {missing, streaming:true});
    await Promise.resolve();
    assert.deepEqual(s.root.childNodes, ['opening']);
    s.parsed();
    assert.deepEqual(s.root.childNodes, [missing ? 'opening' : 'guest']);
    assert.equal(s.window.claimGuestHome(), !missing);
  }
});

test('a fast 401 does not preempt the first frame or replace a queued guest preview', async () => {
  for (const scheduler of [true, false]) {
    const s = start('/', {publicHome:true, streaming:true, scheduler});
    await Promise.resolve();
    s.parsed();
    s.frame();
    assert.deepEqual(s.root.childNodes, ['opening']);
    s.flush();
    assert.deepEqual(s.root.childNodes, ['guest']);
    assert.equal(s.requests.length, 1);
  }
});

test('a queued login preview cannot replace a session, error or newer page', async () => {
  for (const event of ['pagehide','storage','timeout','claim','error','account']) {
    const {promise,resolve} = Promise.withResolvers();
    const s = start('/', {publicHome:true, pending:promise, streaming:true});
    s.parsed();
    s.frame();
    assert.deepEqual(s.root.childNodes, ['opening']);
    if (event === 'timeout') s.expire();
    else if (event === 'claim') assert.equal(s.window.claimGuestHome(), false);
    else if (event === 'error' || event === 'account') resolve({status:event === 'error' ? 503 : 200});
    else s.window.dispatchEvent(new Event(event));
    await Promise.resolve();
    s.flush();
    assert.deepEqual(s.root.childNodes, ['opening']);
  }
});

test('the public document can offer native links during the session check without granting a session', async () => {
  for (const options of [{}, {publicHome:true, focused:true}, {publicHome:true,search:'?login=failed'},
    ...['shareroom:has-session','shareroom:login-attempt','shareroom:team-return']
      .map(key => ({publicHome:true,storage:[[key,'1']]}))]) {
    const s = start('/', options);
    s.frame();
    s.flush();
    assert.deepEqual(s.root.childNodes, ['opening']);
  }
  for (const reply of [{status:200}, {status:503}, {status:401,redirected:true}, null]) {
    const {promise,resolve,reject} = Promise.withResolvers();
    const s = start('/', {publicHome:true, pending:promise, streaming:true});
    assert.deepEqual(s.root.childNodes, ['opening']);
    s.parsed();
    s.frame();
    s.flush();
    assert.deepEqual(s.root.childNodes, ['guest']);
    if (reply) resolve(reply);
    else reject(new TypeError('offline'));
    await Promise.resolve();
    assert.deepEqual(s.root.childNodes, ['opening']);
    assert.equal(s.window.claimGuestHome(), false);
  }
  const s = start('/', {publicHome:true});
  s.frame();
  s.flush();
  assert.equal(s.window.claimGuestHome(), true);
  assert.equal((await s.window.takeOpeningSession('X-Include-Today', new AbortController().signal)).status,401);
  assert.equal(s.requests.length,1);
});

test('without the header only a confirmed anonymous home can expose native links before the client starts', async () => {
  const guest = read('index.html').match(/<template id="guest-home">([\s\S]*?)<\/template>/)?.[1];
  assert.match(guest, /class="google-sign-in" href="\/oauth2\/authorization\/google"/);
  assert.doesNotMatch(guest, /<button|<script/);
  for (const options of [
    {response:{status:200}}, {response:{status:500}}, {response:{status:401,redirected:true}},
    {search:'?login=failed'}, {focused:true}, {storage:[['shareroom:has-session','1']]},
    {storage:[['shareroom:login-attempt','1']]},
  ]) {
    const s = start('/', options);
    await Promise.resolve();
    assert.deepEqual(s.root.childNodes, ['opening']);
  }
  const state = start();
  assert.equal(state.requests[0].init.priority, 'high');
  await Promise.resolve();
  assert.deepEqual(state.root.childNodes, ['guest']);
  state.link.dispatchEvent(new Event('click'));
  assert.equal(state.storage.get('shareroom:login-attempt'), '1');
  assert.equal(state.window.claimGuestHome(), true);
  assert.equal(state.window.claimGuestHome, undefined);
});

test('late replies never replace the client and stale guest links are discarded', async () => {
  const claimed = start();
  assert.equal(claimed.window.claimGuestHome(), false);
  await Promise.resolve();
  assert.deepEqual(claimed.root.childNodes, ['opening']);
  for (const event of ['storage','pagehide','hashchange','popstate','timeout']) {
    const s = start();
    await Promise.resolve();
    assert.deepEqual(s.root.childNodes, ['guest']);
    if (event === 'timeout') s.expire();
    else s.window.dispatchEvent(new Event(event));
    assert.deepEqual(s.root.childNodes, ['opening']);
    assert.equal(s.window.claimGuestHome, undefined);
    assert.equal(s.window.takeOpeningSession, undefined);
  }
});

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
