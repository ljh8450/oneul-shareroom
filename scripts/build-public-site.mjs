// Standalone Cloudflare Workers static assets. Set the production origin for canonical URLs.
import { readFile, writeFile, mkdir, copyFile } from 'node:fs/promises';
import { resolve } from 'node:path';

const deployed = 'https://oneul-shareroom-guide.dev-miniberry.workers.dev';
const origin = process.argv[2] ?? process.env.PUBLIC_SITE_ORIGIN ?? deployed;
if (!origin || new URL(origin).origin !== origin || !origin.startsWith('https://')) {
  throw Error('Supply the public HTTPS origin without a path or trailing slash');
}
const output = resolve(process.argv[3] ?? 'public-site');
const app = 'https://oneul-shareroom.onrender.com';
const root = resolve('frontend/public');
await mkdir(resolve(output, 'icons'), {recursive:true});
for (const asset of [
  'icons/app-icon.svg', 'icons/apple-touch-icon.png', 'icons/wordmark.svg', 'icons/study-share.png',
  'icons/icon-192.png', 'icons/icon-512.png', 'guide.js', 'guide.css',
  'about.css', 'about.js', 'icons/about-hills.svg',
]) {
  await copyFile(resolve(root,asset), resolve(output,asset));
}
if (origin === deployed) await copyFile(resolve('ops/public-site/analytics.js'), resolve(output,'analytics.js'));
const cookies = await readFile(resolve(root,'cookies.html'),'utf8');
await writeFile(resolve(output,'cookies.html'), cookies.replace('href="about.html"', 'href="/"'));
const settings = `<button id="analytics-settings" type="button" aria-haspopup="dialog" hidden>방문 분석 설정 · <span></span></button>
`;
const consent = `<dialog id="analytics" aria-labelledby="cookie-title" aria-describedby="cookie-purpose cookie-data">
      <form method="dialog"><button aria-label="닫기">×</button></form>
      <strong>공개 가이드 · 선택 사항</strong>
      <h2 id="cookie-title">분석 쿠키를 허용할까요?</h2>
      <p id="cookie-purpose">어떤 가이드가 플래너를 시작하는 데 도움이 되는지 알아보고, 설명을 개선하는 데 써요.</p>
      <p id="cookie-data">허용하면 Google Analytics에 페이지 조회, 유입 경로 분류, 시작 버튼 클릭을 보내요. Google은 기기·브라우저 정보를 처리하고 분석 쿠키를 최대 30일간 저장해요.</p>
      <a href="/cookies">쿠키 및 개인정보 안내</a>
      <div class="choices">
        <button type="button" value="yes">허용</button>
        <button type="button" value="no">거절</button>
      </div>
      <p role="status"></p>
    </dialog>`;
// Public ownership proofs for the production guide only.
const googleMeta = '<meta name="google-site-verification" content="qcX-OA_JW9eAQr6GwUGJEjJQ7gQAlQU6RUSk6iZemrI" />';
const indexNow = 'b408fdfbc4014a5b8203c2e6b4098b3f';
if (origin === deployed) await writeFile(resolve(output, indexNow + '.txt'), indexNow);

// Update only when the corresponding page content or links change.
const modified = { about: '2027-01-01', daily: '2027-01-01', study: '2027-01-01' };
const pages = { about: '', daily: 'daily', study: 'study' };
for (const [name,slug] of Object.entries(pages)) {
  let html = await readFile(resolve(root,name+'.html'),'utf8');
  html = html.replaceAll(deployed, origin).replace('href="cookies.html"', 'href="/cookies"');
  // The standalone guide has no planner bundle. Keep the demo's section fragments.
  html = html.replaceAll('href="/demo.html', 'href="'+app+'/demo.html');
  if (origin === deployed) {
    if (name === 'about') html = html.replace('</head>', '  ' + googleMeta + '\n</head>');
    html = html.replace('</footer>', settings + '</footer>').replace('</head>', '<script defer src="/analytics.js"></script>\n</head>')
      .replace('</main>',consent + '\n  </main>');
  }
  for (const [key,route] of Object.entries(pages)) {
    html = html.replaceAll('href="'+key+'.html"', 'href="/'+route+'"');
  }
  if (!html.includes('href="'+app+'/?utm_source=guide"')) throw Error('App link missing');
  await writeFile(resolve(output,(slug || 'index')+'.html'),html);
}
await writeFile(resolve(output,'404.html'),'<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="robots" content="noindex"><title>페이지를 찾을 수 없어요</title><h1>페이지를 찾을 수 없어요</h1><a href="/">오늘, 공유함 소개</a></html>');
await writeFile(resolve(output,'robots.txt'),'User-agent: *\nAllow: /\n\nSitemap: '+origin+'/sitemap.xml\n');
await writeFile(resolve(output,'sitemap.xml'),'<?xml version="1.0" encoding="UTF-8"?>\n<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n'+
  Object.entries(pages).map(([name,route]) => '  <url><loc>'+origin+'/'+route+'</loc><lastmod>'+modified[name]+'</lastmod></url>').join('\n')+'\n</urlset>\n');
await writeFile(resolve(output,'_headers'),'/*\n  Referrer-Policy: strict-origin-when-cross-origin\n  X-Content-Type-Options: nosniff\n  X-Robots-Tag: index, follow\n');
console.log('Public site:', output, origin);
