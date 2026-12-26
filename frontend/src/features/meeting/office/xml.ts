import type { OfficeModel, OfficeSection } from './model';
import { sameHangulLayout } from './model.ts';
import { child, elements, linkedPath, makeChild, protectedFile, relationships, setText, unsupported, XmlParts } from './xmlParts.ts';
import { spreadsheet } from './xmlSpreadsheet.ts';

type Format = 'docx' | 'xlsx' | 'pptx' | 'hwpx';

function blockProtection(doc: XMLDocument, tags: string[]) {
  if (tags.some(tag => doc.getElementsByTagNameNS('*', tag).length)) throw new Error(protectedFile);
}

function ancestor(node: Element, name: string) {
  for (let parent = node.parentElement; parent; parent = parent.parentElement) {
    if (parent.localName === name) return parent;
  }
}

// Continuation cells still contain real paragraphs, even though typing in
// them cannot change the visible text of the merged region.
export function mergedContinuation(cell: Element, format: 'docx' | 'pptx') {
  const flags = ['vMerge', 'hMerge'];
  if (format === 'pptx') return flags.some(name => /^(1|true)$/.test(cell.getAttribute(name) ?? ''));
  const properties = child(cell, 'tcPr');
  return !!properties && flags.some(name => {
    const flag = child(properties, name);
    return flag && flag.getAttributeNS(cell.namespaceURI, 'val') !== 'restart';
  });
}

// Each field belongs to one existing formatted run. No flattening of paragraphs,
// tables, slide shapes or Hancom control codes into a new document.
function paragraphs(parts: XmlParts, section: OfficeSection, doc: XMLDocument, format: Format) {
  const numbers = new Map<Element, number>();
  const within = new Map<Element, number>();
  const skipped = new Set<Element>();
  // A styled blank paragraph is visited before its run, so collect hidden
  // runs first. An empty hidden run is not a fillable table field either.
  if (format === 'docx') for (const marker of elements(doc, 'vanish')) {
    if (/^(0|false|off)$/.test(marker.getAttributeNS(marker.namespaceURI, 'val') ?? '')) continue;
    const run = ancestor(marker, 'r');
    if (run) skipped.add(run);
  }
  let fieldDepth = 0;
  for (const node of doc.querySelectorAll('*')) {
    if (format === 'pptx' && node.localName === 'cNvPr' && /^(1|true)$/.test(node.getAttribute('hidden') ?? '')) {
      const shape = node.parentElement?.parentElement;
      if (shape) skipped.add(shape);
    }
    if ((format === 'pptx' || format === 'docx') && node.localName === 'tc' && mergedContinuation(node, format)) {
      skipped.add(node);
    }
    if (format === 'hwpx' && node.localName === 'tc' && /^(1|true)$/i.test(node.getAttribute('protect')?.trim() ?? '')) {
      skipped.add(node);
    }
    if (node.localName === 'fldChar') {
      const role = Array.from(node.attributes).find(a => a.localName === 'fldCharType')?.value;
      if (role === 'begin') fieldDepth++;
      if (role === 'end' && fieldDepth) fieldDepth--;
    }
    if (node.localName === 'fieldBegin') fieldDepth++;
    if (node.localName === 'fieldEnd' && fieldDepth) fieldDepth--;
    if (fieldDepth || !['p', 't'].includes(node.localName)) continue;
    if (skipped.size) {
      let parent = node.parentElement;
      while (parent && !skipped.has(parent)) parent = parent.parentElement;
      if (parent) continue;
    }
    const namespace = node.namespaceURI ?? '';
    if (format === 'docx' && !namespace.includes('/wordprocessingml/')) continue;
    if (format === 'pptx' && !namespace.includes('/drawingml/')) continue;
    if (format === 'hwpx' && !namespace.endsWith('/paragraph')) continue;
    if (ancestor(node, 'fldSimple') || ancestor(node, 'del') || ancestor(node, 'sdt') ||
        ancestor(node, 'AlternateContent') || ancestor(node, 'moveFrom') || ancestor(node, 'ctrl')) continue;
    const runName = format === 'hwpx' ? 'run' : 'r';
    if (node.localName === 'p') {
      // Templates commonly leave the cell as just a paragraph or an empty styled
      // run. Do not invent a Hancom character style or replace an existing object.
      if (!ancestor(node, 'tc')) continue;
      const runs = Array.from(node.children).filter(c => c.localName === runName);
      if (runs.length > 1 || skipped.has(runs[0]) || (format === 'hwpx' && !runs.length) ||
          Array.from(node.children).some(c => ![runName, 'pPr', 'endParaRPr', 'linesegarray'].includes(c.localName)) ||
          (runs[0] && Array.from(runs[0].children).some(c => c.localName !== 'rPr'))) continue;
      numbers.set(node, numbers.size + 1);
      parts.add(section, { label: '표 · 문단 ' + numbers.get(node), value: '', kind: 'text' }, (copy, value) => {
        const p = copy(node);
        const run = runs[0] ? copy(runs[0]) : p.insertBefore(makeChild(p, runName), child(p, 'endParaRPr') ?? null);
        const t = run.appendChild(makeChild(run, 't'));
        if (format === 'docx') setText(t, value);
        else t.textContent = value;
        if (format === 'hwpx') child(p, 'linesegarray')?.remove();
      });
      continue;
    }
    if (node.parentElement?.localName !== runName) continue;
    const paragraph = ancestor(node, 'p');
    if (!paragraph) continue;
    if (!numbers.has(paragraph)) numbers.set(paragraph, numbers.size + 1);
    // HWPX text may contain inline controls (tab or line break). Keep them
    // between the editable text fragments instead of replacing the parent.
    const fragments = Array.from(node.childNodes);
    const plain = !fragments.length || (fragments.length === 1 && fragments[0].nodeType === Node.TEXT_NODE);
    for (const [index, fragment] of (plain ? [node] : fragments).entries()) {
      if (!plain && fragment.nodeType !== Node.TEXT_NODE) continue;
      const value = fragment.textContent ?? '';
      const position = (within.get(paragraph) ?? 0) + 1;
      within.set(paragraph, position);
      const label = (ancestor(node, 'tc') ? '표 · ' : '') + '문단 ' + numbers.get(paragraph)
        + (position > 1 ? ' · 구간 ' + position : '');
      const update = (copy: (source: Element) => Element, text: string) => {
        if (!plain) copy(node).childNodes[index].textContent = text;
        else if (format === 'docx') setText(copy(node), text);
        else copy(node).textContent = text;
        if (format === 'hwpx' && !sameHangulLayout(value, text)) {
          // The stored line offsets can point beyond the shortened paragraph.
          // Let Hancom lay out the edited paragraph again.
          child(copy(paragraph), 'linesegarray')?.remove();
        }
      };
      parts.add(section, { label, value, kind: 'text', maxLength: 32767 }, /[\n\t]/.test(value) ? undefined : update);
    }
  }
}

function slides(parts: XmlParts) {
  const presentation = parts.read('ppt/presentation.xml');
  blockProtection(presentation, ['modifyVerifier']);
  const links = relationships(parts.read('ppt/_rels/presentation.xml.rels'), 'ppt');
  const order = elements(presentation, 'sldIdLst')[0];
  if (!order) throw new Error(unsupported);
  for (const [index, entry] of elements(order, 'sldId').entries()) {
    const path = linkedPath(entry, links);
    if (!/^ppt\/slides\/[^/]+\.xml$/.test(path)) throw new Error(unsupported);
    const slide = parts.read(path);
    if (/^(0|false)$/.test(slide.documentElement.getAttribute('show') ?? '')) continue;
    if (elements(slide, 'spLocks').some(lock => /^(1|true)$/.test(lock.getAttribute('noTextEdit') ?? ''))) {
      throw new Error(protectedFile);
    }
    paragraphs(parts, parts.section('슬라이드 ' + (index + 1)), slide, 'pptx');
  }
}

function hancom(parts: XmlParts, archive: ReadonlyMap<string, Uint8Array>) {
  for (const path of ['META-INF/manifest.xml', 'Contents/header.xml', 'settings.xml']) {
    if (archive.has(path)) blockProtection(parts.read(path), ['encryption-data', 'documentProtection', 'writeProtection']);
  }
  const manifest = parts.read('Contents/content.hpf');
  const entries = new Map(elements(manifest, 'item').map(item => [item.getAttribute('id'), item.getAttribute('href')]));
  let count = 0;
  for (const ref of elements(manifest, 'itemref')) {
    const target = entries.get(ref.getAttribute('idref'));
    if (!target) throw new Error(unsupported);
    const match = target.match(/^(?:\.\/|\/)?(?:Contents\/)?(section\d+\.xml)$/);
    if (match) paragraphs(parts, parts.section('구역 ' + ++count), parts.read('Contents/' + match[1]), 'hwpx');
  }
  if (!count) throw new Error(unsupported);
}

export function openXml(format: Format, archive: ReadonlyMap<string, Uint8Array>): OfficeModel {
  const parts = new XmlParts(archive);
  if (format === 'xlsx') return spreadsheet(parts, archive);
  if (format === 'hwpx') hancom(parts, archive);
  if (format === 'pptx') slides(parts);
  if (format === 'docx') {
    if (archive.has('word/settings.xml')) {
      blockProtection(parts.read('word/settings.xml'), ['documentProtection', 'writeProtection', 'trackRevisions']);
    }
    const doc = parts.read('word/document.xml');
    blockProtection(doc, ['ins', 'del', 'moveFrom', 'moveTo']);
    paragraphs(parts, parts.section('본문'), doc, 'docx');
  }
  return parts.model('본문과 표를 원래 서식 구간별로 고쳐요. 그림과 배치는 유지되지만 글 길이에 따라 줄이 달라질 수 있어요.');
}
