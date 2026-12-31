import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempDisposableSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { brotliDecompressSync } from 'node:zlib';

test('only content-hashed scripts and styles get smaller, lossless private variants', () => {
  const temp = mkdtempDisposableSync(join(tmpdir(), 'oneul-assets-'));
  try {
    const source = join(temp.path, 'assets');
    const output = join(temp.path, 'private');
    mkdirSync(source);
    const expected = ['Today-1234ABCD.css', 'index-Qw7F9_aZ.js'];
    const excluded = ['index.html', 'sw.js', 'plain.css', 'index-Qw7F9_aZ.js.map',
      'index-1234567.js', 'avatar-12345678.png', 'index-Qw7F9_aZ.js.br'];
    for (const name of [...expected, ...excluded]) {
      writeFileSync(join(source, name), '/* 한글 자산 */'.repeat(100));
    }
    writeFileSync(join(source, 'tiny-12345678.js'), '0');
    const before = readdirSync(source);
    const demo = join(temp.path, 'demo.html');
    writeFileSync(demo, '<html>오늘, 공유함</html>'.repeat(120));
    execFileSync(process.execPath, [fileURLToPath(new URL('../frontend/compress-assets.mjs', import.meta.url)),
      source, output, demo]);
    assert.deepEqual(readdirSync(source), before);
    assert.deepEqual(readdirSync(output).sort(), [...expected,'demo.html'].map(name => name + '.br').sort());
    assert.deepEqual(brotliDecompressSync(readFileSync(join(output,'demo.html.br'))), readFileSync(demo));
    for (const name of expected) {
      const encoded = readFileSync(join(output, name + '.br'));
      const raw = readFileSync(join(source, name));
      assert.ok(encoded.length < raw.length);
      assert.deepEqual(brotliDecompressSync(encoded), raw);
    }
  } finally {
    temp.remove();
  }
});
