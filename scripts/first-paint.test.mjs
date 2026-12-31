// Run against the actual output of npm run build, after Vite has resolved @import.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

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
