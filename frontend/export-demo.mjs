import { mkdir, writeFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import react from '@vitejs/plugin-react';
import { build } from 'vite';

const target = resolve(process.argv[2] ?? '');
if (!target.endsWith('.html') || [resolve('demo.html'), resolve('index.html')].includes(target)) {
  throw new Error('Usage: npm run export:demo -- <output-file.html>');
}

// Build the demo alone in memory. A file:// page cannot import the web build's shared chunks.
const { output } = await build({
  configFile: false,
  plugins: [react()],
  // Direct visits and the file:// export need their own renderer. Keep the
  // full React runtime shared by the site and the linked demo out of this file.
  resolve: {
    alias: [
      { find: /^react-dom\/client$/, replacement: 'preact/compat/client' },
      { find: /^react(-dom)?$/, replacement: 'preact/compat' },
      { find: /^react\/jsx-runtime$/, replacement: 'preact/jsx-runtime' },
    ],
  },
  build: {
    write: false,
    modulePreload: false,
    assetsInlineLimit: () => true,
    rolldownOptions: { input: 'demo.html', output: { codeSplitting: false } },
  },
});

const page = output.find(file => file.fileName === 'demo.html');
const script = output.find(file => file.type === 'chunk');
const style = output.find(file => file.fileName.endsWith('.css'));
if (!page || !style || !script || output.length !== 3 || script.imports.length || script.dynamicImports.length) {
  throw new Error('Expected a self-contained demo with one script and one stylesheet.');
}
const html = page.source
  .replace(/<script [^>]*src="[^"]+"><\/script>/, () => '<script type="module">' + script.code.replace(/<\/script/gi, '<\\/script') + '</script>')
  .replace(/<link [^>]*rel="stylesheet"[^>]*>/, () => '<style>' + style.source.replace(/<\/style/gi, '<\\/style') + '</style>');
if (html.includes(script.fileName) || html.includes(style.fileName)) {
  throw new Error('Demo assets were not inlined.');
}
await mkdir(dirname(target), { recursive: true });
await writeFile(target, html);
console.log(target);
