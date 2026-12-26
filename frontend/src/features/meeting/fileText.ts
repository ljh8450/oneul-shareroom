export const textLimit = 256 * 1024;
const tooLarge = '웹에서는 256 KiB까지 수정할 수 있어요.';
export const controls = /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]/;
type DocumentText = { text: string; newline: string; bom: boolean };

// A textarea always exposes LF. Preserve the original format when serializing a revision.
export function parseFileText(bytes: ArrayBuffer): DocumentText | { error: string } {
  if (!bytes.byteLength) return { error: '파일에 내용이 없어요.' };
  if (bytes.byteLength > textLimit) return { error: tooLarge };
  let raw;
  try {
    raw = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
  } catch {
    return { error: 'UTF-8로 저장한 텍스트 파일만 열 수 있어요.' };
  }
  if (controls.test(raw)) return { error: '화면에서 수정할 수 없는 제어 문자가 있어요.' };
  const bom = raw.startsWith('\ufeff');
  const body = bom ? raw.slice(1) : raw;
  const newline = body.match(/\r\n?|\n/)?.[0] ?? '\n';
  if (/[\r\n]/.test(body.replaceAll(newline, ''))) {
    return { error: '줄바꿈 방식이 섞여 있어요. 기기에서 한 가지 방식으로 맞춰 주세요.' };
  }
  return { text: body.replaceAll(newline, '\n'), newline, bom };
}

export function fileRevision(source: { name: string; contentType: string }, original: DocumentText, text: string) {
  const encoded = (original.bom ? '\ufeff' : '') + text.replaceAll('\n', original.newline);
  return new File([encoded], source.name, { type: source.contentType });
}

export function fileTextProblem(file: File, text: string) {
  if (!text) return '내용을 입력해 주세요.';
  if (file.size > textLimit) return tooLarge;
  if (controls.test(text)) return '제어 문자를 지워 주세요. 탭과 줄바꿈은 사용할 수 있어요.';
  if (/\.json$/i.test(file.name)) {
    try { JSON.parse(text); } catch { return 'JSON 형식을 확인해 주세요.'; }
  }
  return '';
}
