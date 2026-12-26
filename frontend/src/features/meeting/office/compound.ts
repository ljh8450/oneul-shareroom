import { fileLimit, join, view } from './archive.ts';

// MS-CFB v3 (512-byte sectors, 64-byte mini sectors). Only the small, single
// header DIFAT layout is accepted. The original directory tree and CLSIDs stay intact.
const end = 0xfffffffe, fatMark = 0xfffffffd, free = 0xffffffff;
function ensure(ok: boolean) {
  if (!ok) throw new Error('이 한글 파일은 구조를 확인하기 어려워 기기에서 수정해야 해요.');
}

function allocation(bytes: Uint8Array) {
  const data = view(bytes);
  return Array.from({ length: bytes.length / 4 }, (_, i) => data.getUint32(i * 4, true));
}

function chainReader(source: Uint8Array, table: number[], unit: number, used = new Set<number>()) {
  return (start: number, length?: number) => {
    const chunks: Uint8Array[] = [];
    if (length === 0) return new Uint8Array(0);
    for (let n = start; n !== end; n = table[n]) {
      ensure(n < table.length && (n + 1) * unit <= source.length && !used.has(n));
      used.add(n);
      chunks.push(source.subarray(n * unit, (n + 1) * unit));
    }
    if (length !== undefined) ensure(chunks.length === Math.ceil(length / unit));
    return join(chunks).subarray(0, length);
  };
}

function writer(unit: number) {
  const blocks: Uint8Array[] = [], links: number[] = [];
  function append(value: Uint8Array) {
    if (!value.length) return end;
    const start = links.length;
    blocks.push(value);
    if (value.length % unit) blocks.push(new Uint8Array(unit - value.length % unit));
    for (let i = 0; i < value.length; i += unit) links.push(i + unit < value.length ? links.length + 1 : end);
    return start;
  }
  function table() {
    const bytes = new Uint8Array(Math.ceil(links.length / 128) * 512).fill(255);
    const dst = view(bytes);
    links.forEach((next, i) => dst.setUint32(i * 4, next, true));
    return bytes;
  }
  return { append, links, blocks, table };
}

export function compound(bytes: Uint8Array) {
  ensure(bytes.length >= 1536 && bytes.length <= fileLimit && bytes.length % 512 === 0);
  const head = view(bytes), u32 = (p: number) => head.getUint32(p, true);
  ensure(u32(0) === 0xe011cfd0 && u32(4) === 0xe11ab1a1 && head.getUint16(26, true) === 3 &&
    head.getUint16(28, true) === 0xfffe && head.getUint16(30, true) === 9 &&
    head.getUint16(32, true) === 6 && u32(56) === 4096 && u32(72) === 0);
  const fatCount = u32(44);
  ensure(fatCount > 0 && fatCount <= 109);
  const sectors = bytes.subarray(512);
  const taken = new Set<number>();
  const fat: number[] = [];
  for (let i = 0; i < fatCount; i++) {
    const n = u32(76 + i * 4);
    ensure(!taken.has(n) && (n + 1) * 512 <= sectors.length);
    taken.add(n);
    fat.push(...allocation(sectors.subarray(n * 512, (n + 1) * 512)));
  }
  for (const i of taken) ensure(fat[i] === fatMark);
  const read = chainReader(sectors, fat, 512, taken);
  const directory = read(u32(48)), dir = view(directory);
  const at = (i: number, pos: number) => dir.getUint32(i * 128 + pos, true);
  ensure(directory.length > 0 && directory[66] === 5 && directory.length <= 2048 * 128);
  const mini = chainReader(read(at(0, 116), at(0, 120)), allocation(read(u32(60), u32(64) * 512)), 64);

  const streams = new Map<string, Uint8Array>(), positions = new Map<string, number>();
  const visited = new Set<number>();
  const decoder = new TextDecoder('utf-16le', { fatal: true });
  function visit(i: number, prefix: string, depth: number) {
    if (i === free) return;
    ensure(i > 0 && i < directory.length / 128 && !visited.has(i) && depth < 100);
    visited.add(i);
    const p = i * 128, len = dir.getUint16(p + 64, true), type = directory[p + 66];
    ensure((type === 1 || type === 2) && len >= 4 && len <= 64 && len % 2 === 0);
    const segment = decoder.decode(directory.subarray(p, p + len - 2));
    ensure(!/[\/\\\0]/.test(segment));
    const path = prefix + segment;
    if (type === 1) visit(at(i, 76), path + '/', depth + 1);
    else {
      const size = at(i, 120);
      ensure(size <= bytes.length && !positions.has(path));
      positions.set(path, i);
      streams.set(path, (size < 4096 ? mini : read)(at(i, 116), size));
    }
    visit(at(i, 68), prefix, depth + 1);
    visit(at(i, 72), prefix, depth + 1);
  }
  visit(at(0, 76), '', 0);
  for (let i = 1; i < directory.length / 128; i++) ensure(!directory[i * 128 + 66] || visited.has(i));

  function write(changes: ReadonlyMap<string, Uint8Array>) {
    const regular = writer(512), small = writer(64);
    const next = directory.slice(), dest = view(next);
    function put(index: number, value: Uint8Array) {
      const bank = index > 0 && value.length < 4096 ? small : regular;
      dest.setUint32(index * 128 + 116, bank.append(value), true);
      dest.setUint32(index * 128 + 120, value.length, true);
      dest.setUint32(index * 128 + 124, 0, true);
    }
    for (const [path, index] of positions) put(index, changes.get(path) ?? streams.get(path)!);
    put(0, join(small.blocks));
    const header = bytes.slice(0, 512), out = view(header);
    const miniTable = small.table();
    out.setUint32(60, regular.append(miniTable), true);
    out.setUint32(64, miniTable.length / 512, true);
    out.setUint32(48, regular.append(next), true);
    header.fill(255, 76);
    // Each FAT sector describes itself as well as 127 other sectors.
    const count = Math.ceil(regular.links.length / 127);
    ensure(count <= 109);
    out.setUint32(44, count, true);
    for (let i = 0; i < count; i++) {
      out.setUint32(76 + i * 4, regular.links.length, true);
      regular.links.push(fatMark);
    }
    return join([header, ...regular.blocks, regular.table()]);
  }
  return { streams, write };
}
