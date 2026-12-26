// Browser-only ZIP editing. Never resolve package paths, links or document code.
// Keep each unchanged entry's compressed bytes and metadata, including HWPX mimetype order.
const maxExpanded = 24 * 1024 * 1024;
export const fileLimit = 3 * 1024 * 1024;
const malformed = '문서의 압축 구조나 무결성을 확인할 수 없어요.';
const tooBig = '압축을 풀면 문서가 너무 커요. 기기에서 수정해 주세요.';

export function view(bytes: Uint8Array) {
  return new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
}
export function join(chunks: Uint8Array[]) {
  const dst = new Uint8Array(chunks.reduce((sum, part) => sum + part.length, 0));
  let pos = 0;
  for (const part of chunks) { dst.set(part, pos); pos += part.length; }
  return dst;
}

export async function rawDeflate(input: Uint8Array, mode: 'read' | 'write', limit: number) {
  let stream;
  try {
    stream = mode === 'read' ? new DecompressionStream('deflate-raw') : new CompressionStream('deflate-raw');
  } catch {
    throw new Error('문서 편집을 지원하는 최신 브라우저에서 열어 주세요.');
  }
  const reader = new Blob([input.slice()]).stream().pipeThrough(stream).getReader();
  const chunks: Uint8Array[] = [];
  let size = 0;
  for (;;) {
    const { value, done } = await reader.read().catch(() => { throw new Error(malformed); });
    if (done) break;
    size += value.length;
    if (size > limit) {
      await reader.cancel().catch(() => {});
      throw new Error(tooBig);
    }
    chunks.push(value);
  }
  return join(chunks);
}

const table = Uint32Array.from({ length: 256 }, (_, i) => {
  for (let j = 0; j < 8; j++) i = (i >>> 1) ^ (i & 1 ? 0xedb88320 : 0);
  return i;
});
function crc32(bytes: Uint8Array) {
  let sum = -1;
  for (const b of bytes) sum = (sum >>> 8) ^ table[(sum ^ b) & 255];
  return ~sum >>> 0;
}
function requireZip(ok: boolean) {
  if (!ok) throw new Error(malformed);
}

export async function openArchive(bytes: Uint8Array) {
  requireZip(bytes.length >= 22 && bytes.length <= fileLimit);
  const data = view(bytes);
  const u16 = (p: number) => data.getUint16(p, true);
  const u32 = (p: number) => data.getUint32(p, true);
  let end = bytes.length - 22;
  while (end >= Math.max(0, bytes.length - 65557) &&
    (u32(end) !== 0x06054b50 || end + 22 + u16(end + 20) !== bytes.length)) end--;
  requireZip(end >= Math.max(0, bytes.length - 65557) && u32(end + 4) === 0);
  const count = u16(end + 10);
  const start = u32(end + 16);
  requireZip(count > 0 && count <= 2048 && u16(end + 8) === count && start + u32(end + 12) === end);
  const entries: { name: string; header: Uint8Array; packed: Uint8Array; central: Uint8Array; method: number }[] = [];
  const parts = new Map<string, Uint8Array>();
  const seen = new Set<string>();
  const decoder = new TextDecoder('utf-8', { fatal: true });
  let offset = start, expanded = 0, compressed = 0;
  for (let i = 0; i < count; i++) {
    const c = offset;
    requireZip(c + 46 <= end && u32(c) === 0x02014b50);
    const flags = u16(c + 8), method = u16(c + 10), length = u16(c + 28);
    const size = u32(c + 24), stored = u32(c + 20), local = u32(c + 42);
    offset = c + 46 + length + u16(c + 30) + u16(c + 32);
    requireZip(offset <= end && local + 30 <= start && u32(local) === 0x04034b50 &&
      u16(local + 6) === flags && !(flags & ~0x80e) && u16(local + 8) === method &&
      (method === 0 || method === 8) && length === u16(local + 26) && length > 0 && length <= 1024);
    const payload = local + 30 + length + u16(local + 28);
    requireZip(payload + stored <= start);
    const name = decoder.decode(bytes.subarray(c + 46, c + 46 + length));
    const key = name.toLowerCase();
    requireZip(name === decoder.decode(bytes.subarray(local + 30, local + 30 + length)) &&
      !name.startsWith('/') && !/[\\:\x00-\x1f]/.test(name) && !name.split('/').includes('..') && !seen.has(key));
    seen.add(key);
    if (/(^|\/)(_xmlsignatures|vbaproject\.bin|vbadata\.xml|activex|encryptioninfo|encryptedpackage)(\/|$)/.test(key)) {
      throw new Error('서명, 매크로 또는 암호화가 있는 문서는 수정할 수 없어요.');
    }
    expanded += size;
    compressed += stored;
    if (expanded > maxExpanded || compressed > bytes.length) throw new Error(tooBig);
    const packed = bytes.subarray(payload, payload + stored);
    const plain = method === 0 ? packed : await rawDeflate(packed, 'read', size);
    requireZip(plain.length === size && crc32(plain) === u32(c + 16));
    entries.push({ name, header: bytes.subarray(local, payload), packed, central: bytes.subarray(c, offset), method });
    parts.set(name, plain);
  }
  requireZip(offset === end);
  return { parts, async write(updates: ReadonlyMap<string, Uint8Array>) {
    requireZip(updates.size > 0 && [...updates.keys()].every(name => parts.has(name)));
    const locals: Uint8Array[] = [], directory: Uint8Array[] = [];
    let pos = 0, total = expanded;
    for (const entry of entries) {
      const { name, method } = entry;
      const header = entry.header.slice(), central = entry.central.slice();
      const h = view(header), d = view(central);
      const changed = updates.get(name);
      if (changed) total += changed.length - parts.get(name)!.length;
      if (total > maxExpanded) throw new Error(tooBig);
      const packed = changed ? (method === 8 ? await rawDeflate(changed, 'write', fileLimit) : changed) : entry.packed;
      // Sizes are known now, so write them into both headers, with no data descriptor.
      h.setUint16(6, h.getUint16(6, true) & ~8, true);
      d.setUint16(8, d.getUint16(8, true) & ~8, true);
      if (changed) {
        d.setUint32(16, crc32(changed), true);
        d.setUint32(20, packed.length, true);
        d.setUint32(24, changed.length, true);
      }
      header.set(central.subarray(16, 28), 14);
      d.setUint32(42, pos, true);
      pos += header.length + packed.length;
      locals.push(header, packed);
      directory.push(central);
    }
    const footer = bytes.slice(end);
    view(footer).setUint32(16, pos, true);
    return join([...locals, ...directory, footer]);
  } };
}
