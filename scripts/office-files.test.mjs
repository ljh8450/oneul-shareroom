import test from 'node:test';
import assert from 'node:assert/strict';
import { crc32, deflateRawSync, inflateRawSync } from 'node:zlib';
import { openArchive, rawDeflate } from '../frontend/src/features/meeting/office/archive.ts';
import { compound } from '../frontend/src/features/meeting/office/compound.ts';
import { openHwp } from '../frontend/src/features/meeting/office/hwp.ts';

function zip(parts) {
  const headers = [], directory = [];
  let offset = 0;
  for (const [key, value, method = 8] of parts) {
    const name = Buffer.from(key), data = Buffer.from(value);
    const bytes = method ? deflateRawSync(data) : data;
    const h = Buffer.alloc(30);
    h.writeUInt32LE(0x04034b50);
    h.writeUInt16LE(20, 4);
    h.writeUInt16LE(method, 8);
    h.writeUInt32LE(crc32(data), 14);
    h.writeUInt32LE(bytes.length, 18);
    h.writeUInt32LE(data.length, 22);
    h.writeUInt16LE(name.length, 26);
    const c = Buffer.alloc(46);
    c.writeUInt32LE(0x02014b50);
    h.copy(c, 6, 4);
    c.writeUInt32LE(offset, 42);
    headers.push(h, name, bytes);
    directory.push(c, name);
    offset += 30 + name.length + bytes.length;
  }
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50);
  end.writeUInt16LE(parts.length, 8);
  end.writeUInt16LE(parts.length, 10);
  end.writeUInt32LE(Buffer.concat(directory).length, 12);
  end.writeUInt32LE(offset, 16);
  return new Uint8Array(Buffer.concat([...headers, ...directory, end]));
}

test('archive leaves original and untouched media intact and supports repeated saves', async () => {
  const input = zip([['mimetype', 'application/hwp+zip', 0], ['Contents/section0.xml', '한글'], ['media/file.jpg', [0, 7, 255]]]);
  const original = input.slice();
  const doc = await openArchive(input);
  const save = async text => doc.write(new Map([['Contents/section0.xml', new TextEncoder().encode(text)]]));
  const a = await save('첫 수정');
  const b = await save('문장 길이가 다른 두 번째 수정');
  assert.deepEqual(input, original);
  const read = async source => (await openArchive(source)).parts;
  assert.equal(new TextDecoder().decode((await read(a)).get('Contents/section0.xml')), '첫 수정');
  assert.equal(new TextDecoder().decode((await read(b)).get('Contents/section0.xml')), '문장 길이가 다른 두 번째 수정');
  assert.equal(b[8], 0);
  assert.deepEqual((await read(b)).get('media/file.jpg'), new Uint8Array([0, 7, 255]));
  assert.deepEqual(await save('첫 수정'), a);
});

test('invalid archive, ambiguous part names, unsafe document types and excess expansion are rejected', async () => {
  await assert.rejects(openArchive(new Uint8Array(15)));
  await assert.rejects(openArchive(zip([['a', 'x'], ['A', 'y']])));
  await assert.rejects(openArchive(zip([['word/vbaProject.bin', '']])));
  const corrupt = zip([['image', 'before', 0]]);
  corrupt[35] ^= 1;
  await assert.rejects(openArchive(corrupt));
  await assert.rejects(rawDeflate(deflateRawSync(Buffer.alloc(8193)), 'read', 8192));
  await assert.rejects((await openArchive(zip([['x', 'x']]))).write(new Map([['y', new Uint8Array()]])));
});

// Tiny synthetic CFB v3 with a compressed, single-style paragraph and cached layout.
function hangul() {
  const file = Buffer.alloc(512 * 5);
  file.set(Buffer.from('d0cf11e0a1b11ae1','hex'));
  for (const [p,n] of [[26,3],[28,65534],[30,9],[32,6]]) file.writeUInt16LE(n,p);
  file.fill(255,76,512);
  const end = 0xfffffffe, free = 0xffffffff;
  for (const [p,n] of [[44,1],[48,1],[56,4096],[60,2],[64,1],[68,end],[76,0]]) file.writeUInt32LE(n,p);
  file.fill(255,512,1024);
  file.fill(255,1536,2048);
  [0xfffffffd,end,end,end].forEach((n,i) => file.writeUInt32LE(n,512 + i*4));
  [1,2,3,end,end].forEach((n,i) => file.writeUInt32LE(n,1536 + i*4));
  const entry = (n,name,type,child,right,first,length) => {
    const p = 1024 + n*128;
    file.write(name,p,'utf16le');
    file.writeUInt16LE(2*(name.length+1),p+64);
    file[p+66] = type;
    file[p+67] = 1;
    for (const [idx,v] of [[68,free],[72,right],[76,child],[116,first],[120,length]]) file.writeUInt32LE(v,p+idx);
  };
  const record = (tag,bytes) => {
    const head = Buffer.alloc(4);
    head.writeUInt32LE((bytes.length<<20) + (tag===66?0:1024) + tag);
    return Buffer.concat([head,bytes]);
  };
  const meta = Buffer.alloc(24);
  meta.writeUInt32LE(0x80000003);
  meta.writeUInt16LE(1,12);
  meta.writeUInt16LE(1,16);
  const packed = deflateRawSync(Buffer.concat([record(66,meta),record(67,Buffer.from('한글\r','utf16le')),
    record(68,Buffer.alloc(8)), record(69,Buffer.alloc(36))]));
  assert.ok(packed.length <= 64);
  entry(0,'Root Entry',5,1,free,3,320);
  entry(1,'FileHeader',2,free,2,0,256);
  entry(2,'BodyText',1,3,free,0,0);
  entry(3,'Section0',2,free,free,4,packed.length);
  file.write('HWP Document File',2048);
  file[2083] = 5;
  file[2084] = 1;
  packed.copy(file,2304);
  return new Uint8Array(file);
}

test('HWP 5.0 keeps unedited streams and recalculates record size, paragraph length and layout', async () => {
  const original = hangul();
  const opened = await openHwp(original);
  const field = opened.sections[0].fields[0];
  assert.equal(field.value, '한글');
  const value = Array.from({length:5500}, (_,n) => String.fromCharCode(0xac00 + n)).join('');
  const saved = await opened.save(new Map([[field.id, value]]));
  assert.equal((await openHwp(saved)).sections[0].fields[0].value, value);
  const streams = compound(saved).streams;
  assert.deepEqual(streams.get('FileHeader'), compound(original).streams.get('FileHeader'));
  const body = inflateRawSync(streams.get('BodyText/Section0'));
  assert.equal(body.readUInt32LE(4), 0x80000000 + value.length + 1);
  assert.equal(body.readUInt16LE(20), 0);
  assert.equal(body.readUInt32LE(32), (value.length + 1) * 2);
  assert.equal((await openHwp(original)).sections[0].fields[0].value, '한글');
});

test('HWP signed, protected and invalid stream allocations are refused', async () => {
  const protectedDoc = hangul();
  protectedDoc[2084] |= 2;
  await assert.rejects(openHwp(protectedDoc));
  protectedDoc[2084] = 129;
  await assert.rejects(openHwp(protectedDoc));
  const invalid = hangul();
  new DataView(invalid.buffer).setUint32(1536,0,true);
  await assert.rejects(openHwp(invalid));
});
