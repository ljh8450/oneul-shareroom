// Run between the multi-entry build and export-demo.mjs. Keep the standalone
// entry intact for direct visits and for tabs opened before the app is ready.
import { readFileSync, writeFileSync } from 'node:fs';
import { basename, resolve } from 'node:path';
import { rolldown } from 'rolldown';

const read = path => readFileSync(resolve('dist', '.' + path), 'utf8');
const page = read('/demo.html');
const home = read('/index.html');
const script = page.match(/<script [^>]*src="(\/assets\/demo-[\w-]+\.js)"[^>]*><\/script>/);
const style = page.match(/<link [^>]*rel="stylesheet"[^>]*href="(\/assets\/demo-[\w-]+\.css)"[^>]*>/);
const preloads = html => [...html.matchAll(/<link [^>]*rel="modulepreload"[^>]*href="(\/assets\/[\w-]+\.js)"[^>]*>/g)];
const shared = preloads(page).filter(([, path]) => preloads(home).some(link => link[1] === path));
if (!script || !style || shared.length !== 1) throw Error('Expected the demo entry, CSS and one shared home runtime');
const runtime = shared[0][1];
const external = './' + basename(runtime);

// The QR module stays in its existing hashed file. Resolve that optional
// import relative to /assets/ even after the caller is inlined at /demo.html.
const optional = [...read(script[1]).matchAll(/import\([`'"](\.\/[\w-]+\.js)[`'"]\)/g)].map(m => m[1]);
if (optional.length !== 1) throw Error('Expected a single on-demand QR encoder');
const qr = '/assets/' + basename(optional[0]);
const bundle = await rolldown({
  input: resolve('dist', '.' + script[1]),
  external: [external],
  plugins: [{
    name: 'linked-qr',
    resolveId(id) {
      if (id === optional[0]) return { id: qr, external: 'absolute' };
    },
  }],
});
const { output } = await bundle.generate({
  format: 'iife', codeSplitting: false, minify: true,
  globals(id) {
    if (basename(id) !== basename(runtime)) throw Error('Unexpected runtime dependency: ' + id);
    return 'homeRuntime';
  },
});
await bundle.close();
const [chunk] = output;
if (output.length !== 1 || chunk.type !== 'chunk' || !chunk.code.includes('homeRuntime') ||
    ![...chunk.code.matchAll(/import\([`'"]([^`'"]+)[`'"]\)/g)].some(m => m[1] === qr) ||
    chunk.dynamicImports.length > 1)
  throw Error('Expected one demo script using the external home runtime');

// A stale tab, evicted cache or a deployment can leave the old module
// unavailable. Return to the independent document, keeping the chosen tab.
// Start the shared import while the rest of the document arrives. Handle
// rejection now, even if the parser hasn't reached the application yet.
const start = `<script>const demoRuntime=import('${runtime}').catch(()=>null)</script>`;
// Parse the stylesheet while the shared runtime is on its way. The bundle is
// already an IIFE. Running it after #root avoids queueing a second module.
if (!page.includes('<div id="root"></div>') || !page.includes('</body>') || chunk.code.includes('import.meta'))
  throw Error('Expected a root and a self-contained classic script');
const code = `
"use strict";
const direct='/demo.html'+location.hash;
let timeout=setTimeout(fallback,3000);
function fallback() {
  if (!timeout) return;
  clearTimeout(timeout);
  timeout=0;
  location.replace(direct);
}
demoRuntime.then(homeRuntime=>{
  if (!timeout) return;
  if (!homeRuntime) return fallback();
  clearTimeout(timeout);
  history.replaceState(null,'',direct);
  ${chunk.code}
}).catch(fallback);
`;
let html = page;
for (const [tag] of preloads(page)) html = html.replace(tag, '');
html = html
  .replace(script[0], () => start)
  .replace(style[0], () => '<style>' + read(style[1]).replace(/<\/style/gi, '<\\/style') + '</style>')
  .replace('</body>', () => '<script>' + code.replace(/<\/script/gi, '<\\/script') + '</script></body>');
if (/<(?:link|script)\b[^>]*(?:href|src)="\/assets\//.test(html)) throw Error('Unexpected external demo assets');
writeFileSync('dist/demo-app.html', html);
