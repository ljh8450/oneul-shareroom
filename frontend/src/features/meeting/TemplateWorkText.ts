export type TextFormat = 'txt' | 'md';

export function templateFile(name: string, body: string, format: TextFormat) {
  // A template title can include path separators or be too long for a local filesystem.
  const clean = name.trim().replace(/\.(txt|md)$/i, '').replace(/[\x00-\x1f\x7f-\x9f\\/:*?"<>|]/g, '_');
  const stem = Array.from(clean).slice(0, 60).join('').replace(/[. ]+$/, '') || '양식';
  const prefix = /^(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)/i.test(stem) ? '_' : '';
  return new File([body], prefix + stem + '.' + format, { type: format === 'md' ? 'text/markdown' : 'text/plain' });
}

export function downloadText(file: File) {
  const url = URL.createObjectURL(file);
  const link = document.createElement('a');
  link.href = url;
  link.download = file.name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
