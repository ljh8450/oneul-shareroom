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
]) {
  await copyFile(resolve(root,asset), resolve(output,asset));
}
if (origin === deployed) await copyFile(resolve('ops/public-site/analytics.js'), resolve(output,'analytics.js'));
const consent = `<details id="analytics" hidden>
      <summary>공개 가이드 방문 분석 설정 (선택)</summary>
      <p>가이드 개선을 위해 동의하면 Google Analytics에 공개 페이지 조회, 유입 분류와 플래너 시작 클릭을 보냅니다. Google이 기기·브라우저 정보를 처리하고 이 사이트에 분석 쿠키를 최대 30일간 저장합니다. 로그인한 앱에는 이 태그를 넣지 않습니다. <a href="https://policies.google.com/technologies/partner-sites?hl=ko" rel="noreferrer">Google의 데이터 사용 안내</a></p>
      <button type="button" value="yes">허용</button> <button type="button" value="no">거부 또는 철회</button>
      <p role="status"></p>
    </details>`;
const pages = { about: '', daily: 'daily', study: 'study' };
for (const [name,slug] of Object.entries(pages)) {
  let html = await readFile(resolve(root,name+'.html'),'utf8');
  html = html.replaceAll(deployed, origin);
  if (origin === deployed) {
    html = html.replace('</head>', '<script defer src="/analytics.js"></script>\n</head>')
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
  Object.values(pages).map(route => '  <url><loc>'+origin+'/'+route+'</loc></url>').join('\n')+'\n</urlset>\n');
await writeFile(resolve(output,'_headers'),'/*\n  Referrer-Policy: strict-origin-when-cross-origin\n  X-Content-Type-Options: nosniff\n  X-Robots-Tag: index, follow\n');
console.log('Public site:', output, origin);
