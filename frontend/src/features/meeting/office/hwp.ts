// 본 제품은 한글과컴퓨터의 한/글 문서 파일(.hwp) 공개 문서를 참고하여 개발하였습니다.
// HWP 5.0 §§3.2.1, 4.3.1–4.3.5. Preserve records and offsets we cannot safely change.
import { fileLimit, join, rawDeflate, view } from './archive.ts';
import { compound } from './compound.ts';
import type { OfficeField, OfficeSection } from './model.ts';
import { sameHangulLayout } from './model.ts';

const bad = '한글 문서의 문단 구조를 확인할 수 없어요.';
type RecordPart = { tag: number; level: number; bytes: Uint8Array; body: Uint8Array };
function records(bytes: Uint8Array) {
  const data = view(bytes), list: RecordPart[] = [];
  for (let pos = 0; pos < bytes.length;) {
    const start = pos;
    if (pos + 4 > bytes.length || list.length >= 60000) throw new Error(bad);
    const mark = data.getUint32(pos, true);
    pos += 4;
    let length = mark >>> 20;
    if (length === 4095) {
      if (pos + 4 > bytes.length) throw new Error(bad);
      length = data.getUint32(pos, true);
      pos += 4;
    }
    if (pos + length > bytes.length) throw new Error(bad);
    const body = bytes.subarray(pos, pos + length);
    pos += length;
    list.push({ tag: mark & 1023, level: (mark >>> 10) & 1023, bytes: bytes.subarray(start, pos), body });
  }
  return list;
}
function encode(record: RecordPart, body: Uint8Array) {
  const header = new Uint8Array(body.length >= 4095 ? 8 : 4);
  const data = view(header);
  data.setUint32(0, record.tag | (record.level << 10) | (Math.min(4095, body.length) << 20), true);
  if (body.length >= 4095) data.setUint32(4, body.length, true);
  return join([header, body]);
}

function utf16(text: string) {
  const bytes = new Uint8Array(text.length * 2), data = view(bytes);
  for (let i = 0; i < text.length; i++) data.setUint16(i * 2, text.charCodeAt(i), true);
  return bytes;
}

function paragraphs(list: RecordPart[], part: string) {
  const editable: { id: string; start: number; prefix: number; line?: number; value: string }[] = [];
  const fields: OfficeField[] = [];
  const decoder = new TextDecoder('utf-16le', { fatal: true, ignoreBOM: true });
  let protectedLevel: number | undefined;
  for (let i = 0; i < list.length; i++) {
    const head = list[i], text = list[i + 1], shape = list[i + 2];
    // A protected cell covers all its paragraphs, including nested lists.
    // Protection ends at a sibling LIST_HEADER or on leaving the enclosing table.
    if (protectedLevel !== undefined) {
      if (head.level > protectedLevel || (head.level === protectedLevel && head.tag !== 72)) continue;
      protectedLevel = undefined;
    }
    // Cell LIST_HEADER: bit 17 of the four-byte list attributes at offset 4.
    if (head.tag === 72 && head.body.length >= 34 && (head.body[6] & 2)) {
      protectedLevel = head.level;
      continue;
    }
    if (head.tag !== 66 || head.body.length < 22 || text?.tag !== 67 || shape?.tag !== 68 ||
        text.level !== head.level + 1 || shape.level !== text.level || shape.body.length !== 8 ||
        view(shape.body).getUint32(0, true) !== 0) continue;
    const h = view(head.body), t = view(text.body);
    // Only a single style, no tracked edits, fields, bookmarks or range tags.
    if (h.getUint16(12, true) !== 1 || h.getUint16(14, true) !== 0 ||
        (head.body.length >= 24 && h.getUint16(22, true)) ||
        (h.getUint32(0, true) & 0x7fffffff) * 2 !== text.body.length || text.body.length < 4 ||
        t.getUint16(text.body.length - 2, true) !== 13) continue;
    const lines = h.getUint16(16, true), next = list[i + 3];
    if (lines && (next?.tag !== 69 || next.body.length !== lines * 36)) continue;
    if (!lines && next?.tag === 69) continue;
    if (list[i + 3 + (lines ? 1 : 0)]?.tag === 70) continue;
    // Initial section and column definitions are fixed 8-WCHAR controls.
    let prefix = 0;
    while (prefix + 16 < text.body.length && t.getUint16(prefix, true) === 2 &&
           t.getUint16(prefix + 14, true) === 2) prefix += 16;
    const value = decoder.decode(text.body.subarray(prefix, -2));
    if (!value.trim() || /[\x00-\x1f]/.test(value) || value.length > 16384) continue;
    const id = part + ':' + i;
    editable.push({ id, value, start: i, prefix, line: lines ? i + 3 : undefined });
    fields.push({ id, label: (head.level ? '표·개체 안 문단 ' : '문단 ') + (fields.length + 1), value, maxLength: 16384 });
  }
  return { fields, build(changes: ReadonlyMap<string, string>) {
    if (!editable.some(item => changes.has(item.id))) return;
    const blocks = list.map(r => r.bytes);
    for (const { id, start, prefix, line, value: original } of editable) {
      const value = changes.get(id);
      if (value === undefined) continue;
      if (value.length > 16384 || /[\x00-\x1f]/.test(value)) throw new Error('한글 문단은 줄바꿈 없이 16,384자까지 입력할 수 있어요.');
      const head = list[start], text = list[start + 1], header = head.body.slice(), h = view(header);
      const newText = join([text.body.subarray(0, prefix), utf16(value + '\r')]);
      h.setUint32(0, (h.getUint32(0, true) & 0x80000000) | (newText.length / 2), true);
      // Preserve custom vertical cell placement when only Hangul syllables change.
      if (line !== undefined && !sameHangulLayout(original, value)) {
        h.setUint16(16, 0, true);
        blocks[line] = new Uint8Array();
      }
      blocks[start] = encode(head, header);
      blocks[start + 1] = encode(text, newText);
    }
    return join(blocks);
  } };
}

export async function openHwp(bytes: Uint8Array) {
  const doc = compound(bytes);
  const header = doc.streams.get('FileHeader');
  if (!header || header.length < 40 || header[35] !== 5 ||
      new TextDecoder().decode(header.subarray(0, 17)) !== 'HWP Document File') throw new Error(bad);
  const flags = view(header).getUint32(36, true);
  // The upload validator admits only Hancom's empty script initializer. Keep
  // this stream opaque. No document scripts are interpreted or executed.
  if (flags & ~9) throw new Error('보호·이력·추가 기능을 포함한 한글 문서는 전용 앱에서 수정해 주세요.');
  const paths = [...doc.streams.keys()].filter(p => /^BodyText\/Section\d+$/.test(p))
    .sort((a, b) => Number(a.slice(16)) - Number(b.slice(16)));
  if (!paths.length || paths.length > 128) throw new Error(bad);
  const builds = new Map<string, ReturnType<typeof paragraphs>>();
  const sections: OfficeSection[] = [];
  let budget = 8 * 1024 * 1024, count = 0;
  for (const path of paths) {
    const source = doc.streams.get(path)!;
    const plain = flags & 1 ? await rawDeflate(source, 'read', budget) : source;
    budget -= plain.length;
    const parsed = records(plain);
    count += parsed.length;
    if (count > 60000) throw new Error('한글 문단이 너무 많아요. 기기에서 편집해 주세요.');
    const group = paragraphs(parsed, path);
    if (!group.fields.length) continue;
    sections.push({ label: '구역 ' + (Number(path.slice(16)) + 1), fields: group.fields });
    builds.set(path, group);
  }
  return {
    sections, note: '단일 서식 문단과 표 안의 글을 수정해요. 보호된 셀과 복합 서식은 건너뛰며 미리보기 그림은 갱신되지 않아요.',
    async save(changes: ReadonlyMap<string, string>) {
      const updates = new Map<string, Uint8Array>();
      for (const [path, section] of builds) {
        const body = section.build(changes);
        if (body) updates.set(path, flags & 1 ? await rawDeflate(body, 'write', fileLimit) : body);
      }
      if (!updates.size) throw new Error('수정할 문단을 확인해 주세요.');
      if (doc.streams.has('PrvText')) {
        const preview = sections.flatMap(s => s.fields).map(f => changes.get(f.id) ?? f.value).join('\r\n');
        updates.set('PrvText', utf16(preview.slice(0, 1024)));
      }
      return doc.write(updates);
    },
  };
}
