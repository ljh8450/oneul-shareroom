import assert from 'node:assert/strict';
import { readFile, readdir } from 'node:fs/promises';
import { resolve } from 'node:path';

// Run after node scripts/build-public-site.mjs for the production origin.
const root = resolve('public-site');
const read = file => readFile(resolve(root,file),'utf8');
const site = 'https://oneul-shareroom-guide.dev-miniberry.workers.dev';
const sitemap = await read('sitemap.xml');
assert.ok((await read('robots.txt')).includes('Allow: /\n\nSitemap: '+site+'/sitemap.xml'));
const routes = ['/', '/study', '/daily'];
assert.equal(sitemap.match(/<url>/g)?.length, routes.length);
for (const path of routes) {
  const html = await read((path.slice(1) || 'index')+'.html');
  assert.ok(html.includes('rel="canonical" href="'+site+path+'"'));
  assert.doesNotMatch(html,/noindex|nofollow/i);
  assert.ok(sitemap.includes('<loc>'+site+path+'</loc><lastmod>'));
  for (const target of routes.filter(t => t !== path)) {
    assert.ok(html.includes('href="'+target+'"'));
  }
  if (path === '/') assert.equal(html.match(/name="google-site-verification" content="[^"]+"/g)?.length,1);
}
const files = (await readdir(root)).filter(f => /^[a-f0-9]{32}\.txt$/.test(f));
assert.equal(files.length,1);
assert.equal(await read(files[0]),files[0].slice(0,-4));
console.log('Guide checks passed');
