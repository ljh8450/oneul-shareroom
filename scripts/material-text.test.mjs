import assert from 'node:assert/strict';
import test from 'node:test';
import { fileRevision, fileTextProblem, parseFileText, textLimit } from '../frontend/src/features/meeting/fileText.ts';
import { templateFile } from '../frontend/src/features/meeting/TemplateWorkText.ts';

const bytes = value => new TextEncoder().encode(value);
const parse = value => parseFileText(bytes(value).buffer);
const textFile = { name: '보고서.txt', contentType: 'text/plain' };

test('UTF-8 revisions preserve BOM, original newline convention, spaces and terminal newline', async () => {
  for (const newline of ['\r\n', '\n', '\r']) {
    for (const bom of ['', '\ufeff']) {
      const plain = '  항목\t값\n✅\n\n';
      const input = bom + plain.replaceAll('\n', newline);
      const original = parse(input);
      assert.deepEqual(original, { text: plain, newline, bom: !!bom });
      const file = fileRevision(textFile, original, plain + '추가\n');
      assert.equal(file.name, textFile.name);
      assert.equal(file.type, textFile.contentType);
      assert.deepEqual(new Uint8Array(await file.arrayBuffer()), bytes(input + '추가' + newline));
    }
  }
  assert.equal(parse('한 줄').newline, '\n');
  assert.equal(parse('\ufeff\ufeff내용').text, '\ufeff내용');
});

test('mixed newlines, invalid UTF-8, empty data and control characters are rejected', () => {
  for (const input of ['a\rb\n', 'a\nb\r\n', '\r\nb\r', '\r\r\n', '\n\r']) {
    assert.match(parse(input).error, /줄바꿈/);
  }
  assert.match(parseFileText(Uint8Array.of(0xc3, 0x28).buffer).error, /UTF-8/);
  assert.ok(parse('').error);
  for (const input of ['a\x00', '\x0b', '\x7f', '\x9f']) {
    assert.match(parse(input).error, /제어/);
    assert.match(fileTextProblem(fileRevision(textFile, parse('a'), input), input), /제어/);
  }
});

test('256 KiB is enforced in UTF-8 bytes on import and after restoring CRLF and BOM', () => {
  assert.equal(textLimit, 256 * 1024);
  const input = '\ufeff' + '가'.repeat(Math.floor((textLimit - 5) / 3));
  const full = input + 'a'.repeat(textLimit - 2 - bytes(input).length) + '\r\n';
  const original = parse(full);
  assert.equal(bytes(full).length, textLimit);
  assert.equal(fileTextProblem(fileRevision(textFile, original, original.text), original.text), '');
  assert.match(parse(full + 'a').error, /256 KiB/);
  const edited = original.text + '\n';
  const file = fileRevision(textFile, original, edited);
  assert.equal(file.size, textLimit + 2);
  assert.match(fileTextProblem(file, edited), /256 KiB/);
  assert.ok(fileTextProblem(fileRevision(textFile, original, ''), ''));
});

test('JSON is validated as a whole without formatting or losing precision', async () => {
  const source = { name: '결과.JSON', contentType: 'application/json' };
  const original = parse('{}');
  for (const invalid of ['{', '{} {}', '[] // comment', '{ "key": 1, }']) {
    assert.match(fileTextProblem(fileRevision(source, original, invalid), invalid), /JSON/);
    assert.equal(fileTextProblem(fileRevision(textFile, original, invalid), invalid), '');
  }
  const text = '  { "id": 9007199254740993 }\n';
  const file = fileRevision(source, original, text);
  assert.equal(fileTextProblem(file, text), '');
  assert.equal(await file.text(), text);
});

test('template filename generation keeps content, extension, safe characters and a local name', async () => {
  const body = '  # 제목\n원문 ✅\n';
  for (const [name, format, expected] of [
    ['정리.txt', 'md', '정리.md'], ['보고서/검토', 'txt', '보고서_검토.txt'],
    ['CON', 'md', '_CON.md'], ['A\\B:테스트', 'txt', 'A_B_테스트.txt'],
    ['  .md', 'txt', '양식.txt'], ['보고서.MD', 'md', '보고서.md'],
  ]) {
    const file = templateFile(name, body, format);
    assert.equal(file.name, expected);
    assert.equal(file.type, format === 'md' ? 'text/markdown' : 'text/plain');
    assert.equal(await file.text(), body);
  }
  const long = templateFile('📒'.repeat(400), body, 'md');
  assert.ok(bytes(long.name).length <= 255);
  assert.match(long.name, /^📒+\.md$/u);
  assert.equal(await long.text(), body);
});
