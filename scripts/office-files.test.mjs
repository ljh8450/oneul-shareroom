import test from 'node:test';
import assert from 'node:assert/strict';
import { crc32, deflateRawSync, inflateRawSync } from 'node:zlib';
import { openArchive, rawDeflate } from '../frontend/src/features/meeting/office/archive.ts';
import { compound } from '../frontend/src/features/meeting/office/compound.ts';
import { openHwp } from '../frontend/src/features/meeting/office/hwp.ts';
import { mergedContinuation } from '../frontend/src/features/meeting/office/xml.ts';
import { numberFormat, sheetColumns, tableHeaders } from '../frontend/src/features/meeting/office/xmlSpreadsheet.ts';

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

test('HWP keeps protected cells and their nested paragraphs unchanged when editing adjacent text', async () => {
  const doc = compound(hangul()), path = 'BodyText/Section0';
  const body = inflateRawSync(doc.streams.get(path));
  const record = (tag, level, bytes) => {
    const header = Buffer.alloc(4);
    header.writeUInt32LE((bytes.length << 20) | (level << 10) | tag);
    return Buffer.concat([header, bytes]);
  };
  const cell = (level, protectedCell, value) => {
    const list = Buffer.alloc(47);
    list[0] = 1;
    list[6] = protectedCell ? 2 : 0;
    const meta = Buffer.from(body.subarray(4, 28));
    meta.writeUInt16LE(0, 16);
    return Buffer.concat([record(72, level, list), record(66, level, meta),
      record(67, level + 1, Buffer.from(value + '\r', 'utf16le')), record(68, level + 1, Buffer.alloc(8))]);
  };
  const locked = Buffer.concat([cell(2, true, '보호'), cell(4, false, '중첩')]);
  const data = Buffer.concat([locked, cell(2, false, '장소'), body]);
  const opened = await openHwp(doc.write(new Map([[path, deflateRawSync(data)]])));
  const [sibling, outside] = opened.sections[0].fields;
  assert.deepEqual(opened.sections[0].fields.map(f => f.value), ['장소', '한글']);
  const saved = await opened.save(new Map([[sibling.id, '광장'], [outside.id, '본문']]));
  assert.deepEqual(inflateRawSync(compound(saved).streams.get(path)).subarray(0, locked.length), locked);
  assert.deepEqual((await openHwp(saved)).sections[0].fields.map(f => f.value), ['광장', '본문']);
});

test('Hangul-only substitutions retain cached line placement without keeping stale wrap points', async () => {
  const { sameHangulLayout } = await import('../frontend/src/features/meeting/office/model.ts');
  assert.equal(sameHangulLayout('중앙 광장', '북문 정원'), true);
  for (const text of ['북 문정원', '북문 정', '북문 정원역', '북문 AB', '북문 🙂']) {
    assert.equal(sameHangulLayout('중앙 광장', text), false);
  }
  const original = hangul();
  const opened = await openHwp(original);
  const field = opened.sections[0].fields[0];
  const body = bytes => inflateRawSync(compound(bytes).streams.get('BodyText/Section0'));
  const edit = async value => body(await opened.save(new Map([[field.id, value]])));
  const expected = body(original);
  expected.write('수정', expected.indexOf('한글', 0, 'utf16le'), 'utf16le');
  assert.deepEqual(await edit('수정'), expected);
  assert.equal((await edit('AB')).readUInt16LE(20), 0);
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

// The browser uses the XML DOM. Keep these format rules runnable in offline
// Node checks with just the relevant elements and relationship attributes.
function element(localName, attrs = {}, ...children) {
  return {
    localName, children, namespaceURI: 'urn:test',
    attributes: Object.keys(attrs).map(key => ({localName:key, namespaceURI:'urn:test', value:attrs[key]})),
    getAttribute: key => attrs[key] ?? null,
    getAttributeNS: (ns, key) => ns === 'urn:test' ? attrs[key] ?? null : null,
    hasAttribute: key => Object.hasOwn(attrs, key),
    getElementsByTagNameNS: (_, tag) => children.filter(e => e.localName === tag),
  };
}

test('merged DOCX and PPTX tables expose only the visible cell', () => {
  const tc = (flag, attrs) => element('tc', {}, element('tcPr', {}, element(flag, attrs)));
  for (const flag of ['vMerge', 'hMerge']) {
    assert.equal(mergedContinuation(tc(flag, {}), 'docx'), true);
    assert.equal(mergedContinuation(tc(flag, {val:'continue'}), 'docx'), true);
    assert.equal(mergedContinuation(tc(flag, {val:'restart'}), 'docx'), false);
    assert.equal(mergedContinuation(element('tc', {[flag]:'1'}), 'pptx'), true);
    assert.equal(mergedContinuation(element('tc', {[flag]:'true'}), 'pptx'), true);
    assert.equal(mergedContinuation(element('tc', {[flag]:'0'}), 'pptx'), false);
  }
  assert.equal(mergedContinuation(element('tc', {gridSpan:'2'}), 'pptx'), false);
});

test('XLSX date and time markers ignore literals, colours and currency text', () => {
  for (const id of [14, 22, 31, 46, 58]) assert.equal(numberFormat(id), 'date');
  for (const code of ['yyyy"년" m"월" d"일"', '[$-409]m/d/yy', '[h]:mm', 'hh:mm:ss']) {
    assert.equal(numberFormat(164, code), 'date');
  }
  for (const code of ['[Red]#,##0', '[$USD]0.00', '0" days"', '0.00E+00', '0\\m', '0"%"']) {
    assert.equal(numberFormat(164, code), undefined);
  }
  assert.equal(numberFormat(9), 'percent');
  assert.equal(numberFormat(164, '0.00%'), 'percent');
});

test('hidden columns and column styles include the gaps between sparse XLSX cells', () => {
  const sheet = element('worksheet', {}, element('col', {min:'4', max:'6', hidden:'1'}),
    element('col', {min:'7', max:'9', width:'0'}), element('col', {min:'10', max:'11', style:'3'}));
  const {hidden, styles} = sheetColumns(sheet);
  assert.deepEqual(Array.from(hidden.slice(3, 11)), [0, 1, 1, 1, 1, 1, 1, 0]);
  assert.equal(styles[11], 3);
  assert.throws(() => sheetColumns(element('worksheet', {}, element('col', {min:'1', max:'9999999'}))));
});

test('XLSX header protection follows local table references and skips tables without headers', () => {
  const sheet = element('worksheet', {}, element('tablePart', {id:'A'}), element('tablePart', {id:'B'}));
  const files = new Map([
    ['xl/worksheets/_rels/sheet2.xml.rels', element('Relationships', {},
      element('Relationship', {Id:'A', Target:'../tables/table2.xml', Type:'urn:test/table'}),
      element('Relationship', {Id:'B', Target:'/xl/tables/table1.xml', Type:'urn:test/table'}))],
    ['xl/tables/table2.xml', {documentElement:element('table', {ref:'D2:G9'})}],
    ['xl/tables/table1.xml', {documentElement:element('table', {ref:'A1:C9', headerRowCount:'0'})}],
  ]);
  const read = path => files.get(path);
  const header = tableHeaders({read}, 'xl/worksheets/sheet2.xml', sheet);
  assert.equal(header(3, 2), false);
  assert.equal(header(4, 2), true);
  assert.equal(header(7, 2), true);
  assert.equal(header(8, 2), false);
  assert.equal(header(4, 3), false);
  assert.equal(header(2, 1), false);
  const external = element('worksheet', {}, element('tablePart', {id:'unknown'}));
  assert.throws(() => tableHeaders({read}, 'xl/worksheets/sheet2.xml', external));
});
