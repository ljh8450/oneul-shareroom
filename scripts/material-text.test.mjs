import assert from 'node:assert/strict';
import test from 'node:test';
import { fileRevision, fileTextProblem, parseFileText, textLimit } from '../frontend/src/features/meeting/fileText.ts';
import { templateFile } from '../frontend/src/features/meeting/TemplateWorkText.ts';
import { revealOfficeField } from '../frontend/src/features/meeting/revealOfficeField.ts';
import { documentRequest, editableExcerpt, suggestionError } from '../frontend/src/features/meeting/editExcerpt.ts';
import { revisionAccess } from '../frontend/src/features/meeting/revisionAccess.ts';

test('review waits for either response order and closes on lost access or a stale version', () => {
  const pending = { checking: true, verified: false };
  const closed = { checking: false, verified: false };
  assert.deepEqual(revisionAccess(true, true, false, false), pending);
  assert.deepEqual(revisionAccess(true, false, false, true), pending);
  assert.deepEqual(revisionAccess(false, true, false, false), pending);
  assert.deepEqual(revisionAccess(false, false, true, true), { checking: false, verified: true });
  assert.deepEqual(revisionAccess(true, false, false, false), closed);
  assert.deepEqual(revisionAccess(false, false, true, false), closed);
  assert.deepEqual(revisionAccess(false, false, false, true), closed);
});

test('AI edit transfers only one selected value and the explicit instruction after consent', () => {
  const field = { id: 'local-only', label: 'B3', value: '  금요일 회의 ', name: 'private.xlsx', kind: 'text' };
  assert.equal(documentRequest(field, '다듬기', false), undefined);
  assert.equal(documentRequest(field, '  ', true), undefined);
  assert.deepEqual(documentRequest(field, '  다듬기 ', true), {
    kind:'PERSONAL_PLAN', fieldAssist:'document', externalConsent:true, editKind:'text',
    text:'  금요일 회의 ', editInstruction:'다듬기',
  });
  for (const extra of [{readOnly:true}, {kind:'formula'}, {value:'  '}, {value:'\t'}]) {
    const source = {...field, ...extra};
    assert.ok(!editableExcerpt(source));
    assert.ok(!documentRequest(source,'다듬기',true));
    assert.ok(suggestionError(source,'수정본'));
  }
});

test('AI excerpt, instruction and result limits count Unicode points without clipping a sentence', () => {
  const field = { value:'가'.repeat(1499)+'😀' };
  const instruction = '나'.repeat(299)+'🙂';
  const result = '한'.repeat(1999)+'😀';
  assert.ok(documentRequest(field,instruction,true));
  assert.equal(suggestionError(field,result),'');
  assert.equal(documentRequest({...field,value:field.value+'가'},instruction,true), undefined);
  assert.equal(documentRequest(field,instruction+'나',true), undefined);
  assert.equal(documentRequest(field,'\ud800',true), undefined);
  for (const text of [result+'가', field.value, '', 'a\nb', 'a\tb', 'a\0b', '\ud800']) {
    assert.ok(suggestionError(field, text));
  }
  assert.equal(suggestionError({...field,multiline:true},'a\nb'),'');
  assert.ok(suggestionError({...field,maxLength:2}, '세글자'));
});

test('AI cannot turn a number into a formula, a rounded amount or an invalid spreadsheet value', () => {
  const cell = { value:'12000', kind:'number' };
  assert.equal(documentRequest(cell, '10% 늘려 줘', true).editKind, 'number');
  for (const text of ['=B3', '12,000원', '2e8', '1'.repeat(16), '9'.repeat(309), '0.'+'0'.repeat(400)+'1', '1+1']) {
    assert.ok(suggestionError(cell,text));
  }
  for (const text of ['13200','-0.1','0','123456789012345']) assert.equal(suggestionError(cell,text),'');
});

test('phone keyboard keeps the edited field inside both the scrolled list and the dialog', () => {
  // Android Chrome at 360px: the keyboard leaves 272px, then the app reserves
  // 16px on each side. The field was initially below the visible dialog.
  const dialog = { contains: () => true, clientTop: 0, clientHeight: 240, scrollHeight: 650,
    scrollTop: 0, getBoundingClientRect: () => ({ top: 189 }) };
  const list = { clientTop: 1, clientHeight: 126, scrollHeight: 500,
    scrollTop: 0, getBoundingClientRect: () => ({ top: 421 - dialog.scrollTop }) };
  const field = {
    matches: () => true, closest: () => list,
    getBoundingClientRect() {
      const top = 600 - dialog.scrollTop - list.scrollTop;
      return { top, bottom: top + 44, height: 44 };
    },
  };
  revealOfficeField(dialog, field);
  const { top, bottom } = field.getBoundingClientRect();
  for (const box of [dialog, list]) {
    assert.ok(box.scrollTop > 0);
    const start = box.getBoundingClientRect().top + box.clientTop;
    assert.ok(top >= start && bottom <= start + box.clientHeight);
  }
  const positions = [dialog.scrollTop, list.scrollTop];
  revealOfficeField(dialog, field);
  assert.deepEqual([dialog.scrollTop, list.scrollTop], positions);
});

test('office search follows the keyboard without scrolling other inputs or detached fields', () => {
  const dialog = { contains: () => true, clientTop: 0, clientHeight: 240, scrollHeight: 650,
    scrollTop: 150, getBoundingClientRect: () => ({ top: 16 }) };
  const search = { matches: () => true, closest: () => null,
    getBoundingClientRect: () => ({ top: -10, bottom: 34, height: 44 }) };
  revealOfficeField(dialog, { ...search, matches: () => false });
  assert.equal(dialog.scrollTop, 150);
  revealOfficeField({ ...dialog, contains: () => false }, { matches: assert.fail });
  revealOfficeField(dialog, search);
  assert.equal(dialog.scrollTop, 26);
});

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
