import { mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { basename, join } from 'node:path';
import { brotliCompressSync, brotliDecompressSync, constants } from 'node:zlib';

// Write only to the build's private classpath directory, never inside Vite's public assets.
const [, , source, output, ...pages] = process.argv;
if (!source || !output) throw new Error('Expected assets and output directories');
mkdirSync(output, { recursive: true });
const todayFiles = [];
for (const file of readdirSync(source, { withFileTypes: true })) {
  if (!file.isFile() || !/^[A-Za-z0-9_-]+-[A-Za-z0-9_-]{8}\.(?:js|css)$/.test(file.name)) continue;
  compress(file.name, readFileSync(join(source, file.name)));
  if (/^(TeamWorkspace|teamLabels|TodayPage|FocusTimer|TemplateWorkText)-[\w-]{8}\.(js|css)$/.test(file.name)) {
    todayFiles.push('/assets/' + file.name);
  }
}
for (const page of pages) {
  const name = basename(page);
  if (!['demo.html','demo-app.html','index.html'].includes(name)) throw Error('Unexpected page: ' + name);
  compress(name, readFileSync(page));
  if (name === 'index.html') {
    // Start after the inline account fetch so the preload scanner cannot queue
    // these chunks ahead of /api/me. Vite still owns loading and applying CSS.
    const hints = `<script>for(const f of ${JSON.stringify(todayFiles.sort())}){let l=document.createElement("link");l.rel=f.endsWith("js")?"modulepreload":"preload";if(l.rel==="preload")l.as="style";l.crossOrigin="";l.href=f;document.head.append(l)}</script>`;
    const html = readFileSync(page, 'utf8');
    const member = html.replace(/<template id="guest-home">[\s\S]*?<\/template>/, '');
    if (member !== html && todayFiles.length && member.includes('</head>')) {
      compress('member.html', Buffer.from(member.replace('</head>', () => hints + '</head>')));
    }
  }
}

function compress(name, raw) {
  const br = brotliCompressSync(raw, { params: {
    [constants.BROTLI_PARAM_MODE]: constants.BROTLI_MODE_TEXT,
    [constants.BROTLI_PARAM_QUALITY]: 11,
    [constants.BROTLI_PARAM_SIZE_HINT]: raw.length,
  } });
  if (!brotliDecompressSync(br).equals(raw)) throw new Error('Invalid Brotli output');
  if (br.length < raw.length) writeFileSync(join(output, name + '.br'), br, { flag: 'wx' });
}
