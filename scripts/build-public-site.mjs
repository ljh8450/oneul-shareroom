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
for (const asset of ['icons/icon-192.png','icons/icon-512.png','guide.js','guide.css']) {
  await copyFile(resolve(root,asset), resolve(output,asset));
}
const pages = { about: '', daily: 'daily', study: 'study' };
for (const [name,slug] of Object.entries(pages)) {
  let html = await readFile(resolve(root,name+'.html'),'utf8');
  html = html.replaceAll(deployed, origin);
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
