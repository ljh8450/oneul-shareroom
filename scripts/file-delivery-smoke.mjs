// Run from the repository root after building frontend. All browser requests are intercepted.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(resolve(process.argv[2])));
const dist = resolve(process.argv[3] ?? 'frontend/dist');
const browser = await chromium.launch({ channel: 'chrome' });
try {
  const page = await browser.newPage({ serviceWorkers: 'block' });
  page.setDefaultTimeout(7000);
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  const me = '11111111-1111-4111-8111-111111111111', peer = '22222222-2222-4222-8222-222222222222';
  const chat = '/api/friends/' + peer + '/chat';
  const png = async width => Buffer.from(await page.evaluate(width => {
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = width;
    const draw = canvas.getContext('2d');
    const pixels = draw.createImageData(width, width);
    let seed = 278;
    for (let i = 0; i < pixels.data.length; i++) {
      seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
      pixels.data[i] = i % 4 === 3 ? 255 : seed >>> 24;
    }
    draw.putImageData(pixels, 0, 0);
    return canvas.toDataURL().split(',')[1];
  }, width), 'base64');
  const full = await png(1024), small = await png(512);
  const data = {
    '/api/me': { id: me, displayName: '가', timeZone: 'Asia/Seoul', today: '2026-12-25' },
    '/api/csrf': { token: 'fixture', headerName: 'X-CSRF-TOKEN' },
    '/api/inbox/unread-count': { viewer: me, notices: 0, interactions: 0 },
    '/api/friends': { viewer: me, items: [{ id: peer, displayName: '나', note: null, status: 'FRIEND' }] },
    [chat]: { viewer: me, items: [{ id: 'entry', sequence: 1, mine: false, name: '나', body: 'sample',
      createdAt: '2026-12-25T04:00:00Z', file: { name: 'sample.png', size: full.length, contentType: 'image/png' } }],
      nextCursor: null },
  };
  const reads = [];
  let revoked = false, fallback = false;
  await page.context().addCookies([{ name: 'sr_analytics_v1', value: 'no', url: 'https://qa.invalid' }]);
  await page.route('**/*', route => {
    const req = route.request();
    const url = new URL(req.url()), path = url.pathname;
    if (url.host !== 'qa.invalid') return route.abort();
    if (path === chat + '/files/entry') {
      const preview = url.searchParams.get('preview') === 'true';
      const etag = preview ? 'W/"preview"' : '"original"';
      const prior = req.headers()['if-none-match'];
      const headers = { ETag: etag, 'Cache-Control': 'private, no-store' };
      const status = revoked ? 404 : prior === etag ? 304 : 200;
      reads.push([preview, prior ?? null, status]);
      if (status === 404) return route.fulfill({ status, json: { code: 'NOT_FOUND' } });
      if (status === 304) return route.fulfill({ status, headers });
      const reduced = preview && !fallback;
      return route.fulfill({ headers, body: reduced ? small : full,
        contentType: reduced ? 'image/png' : 'application/octet-stream' });
    }
    if (path.startsWith('/api/interactions/read-chat/')) return route.fulfill({ status: 204 });
    if (req.isNavigationRequest()) return route.fulfill({ path: resolve(dist, 'index.html') });
    if (path.startsWith('/assets/') || path.startsWith('/icons/')) return route.fulfill({ path: resolve(dist, path.slice(1)) });
    return route.fulfill({ status: data[path] ? 200 : 404, json: data[path] ?? {} });
  });
  await page.goto('https://qa.invalid/friends');
  await page.locator('.friend-contact').first().click();
  const button = name => page.getByRole('button', { name, exact: true });
  const open = () => button('sample.png 열기').click();
  const close = () => button('첨부 미리보기 닫기').click();
  const width = () => page.locator('.chat-media img').evaluate(async image => {
    await image.decode();
    return image.naturalWidth;
  });
  async function download() {
    const event = page.waitForEvent('download');
    await button('원본 내려받기').click();
    const file = await event;
    assert.equal(file.suggestedFilename(), 'sample.png');
    assert.deepEqual(await readFile(await file.path()), full);
  }
  await open();
  assert.equal(await width(), 512);
  await close();
  await open();
  assert.equal(await width(), 512);
  await download();
  await close();
  await open();
  assert.equal(await width(), 512);
  await download();
  await close();
  revoked = true;
  await open();
  await page.getByText('팀이나 항목을 열 수 없어요.').waitFor();
  assert.equal(await page.locator('.chat-media').count(), 0);
  revoked = false;
  fallback = true;
  await open();
  assert.equal(await width(), 1024);
  await download();
  await close();
  assert.deepEqual(reads, [[true,null,200], [true,'W/"preview"',304], [false,null,200],
    [true,'W/"preview"',304], [false,'"original"',304], [true,'W/"preview"',404], [true,null,200]]);
  assert.deepEqual(errors, []);
  console.log(JSON.stringify({ browser: browser.version(), reads, originalDownloads: 3,
    avoidedRepeatBytes: full.length + small.length, errors }));
} finally {
  await browser.close();
}
