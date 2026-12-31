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
const code = `
const direct = '/demo.html' + location.hash;
let leaving = false;
function fallback() {
  if (leaving) return;
  leaving = true;
  location.replace(direct);
}
const timeout = setTimeout(fallback, 3000);
try {
  const homeRuntime = await demoRuntime;
  clearTimeout(timeout);
  if (!homeRuntime) fallback();
  else if (!leaving) {
    history.replaceState(null, '', direct);
    ${chunk.code}
  }
} catch {
  clearTimeout(timeout);
  fallback();
}
`;
let html = page;
for (const [tag] of preloads(page)) html = html.replace(tag, '');
html = html
  .replace(script[0], () => start + '<script type="module">' + code.replace(/<\/script/gi, '<\\/script') + '</script>')
  .replace(style[0], () => '<style>' + read(style[1]).replace(/<\/style/gi, '<\\/style') + '</style>');
if (/<(?:link|script)\b[^>]*(?:href|src)="\/assets\//.test(html)) throw Error('Unexpected external demo assets');
writeFileSync('dist/demo-app.html', html);
