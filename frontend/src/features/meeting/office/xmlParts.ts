import type { OfficeField, OfficeModel, OfficeSection } from './model';

type Part = { path: string; declaration: string; document: XMLDocument };
type Update = (copy: (source: Element) => Element, value: string) => void;
const tooLarge = '문서의 항목이 너무 많아요. 기기에서 수정한 뒤 새 버전으로 올려 주세요.';
export const protectedFile = '보호 설정이나 전자 서명이 있는 문서는 기기에서 수정해 주세요.';
export const unsupported = '문서 구성이 복잡하거나 올바르지 않아요. 기기에서 수정한 뒤 새 버전으로 올려 주세요.';
const encoder = new TextEncoder();

export const elements = (root: Document | Element, name: string) =>
  Array.from(root.getElementsByTagNameNS('*', name));

export const child = (root: Element, name: string) =>
  Array.from(root.children).find(element => element.localName === name);

export function makeChild(parent: Element, name: string) {
  return parent.ownerDocument.createElementNS(parent.namespaceURI, parent.prefix ? parent.prefix + ':' + name : name);
}

export function setText(node: Element, text: string) {
  node.textContent = text;
  if (/^\s|\s$/.test(text)) node.setAttributeNS('http://www.w3.org/XML/1998/namespace', 'xml:space', 'preserve');
}

// Read only local OPC relationships, never dereference a URL from an attachment.
export function relationships(doc: XMLDocument, directory: string) {
  const links = new Map<string, string>();
  for (const rel of elements(doc, 'Relationship')) {
    const id = rel.getAttribute('Id');
    const target = rel.getAttribute('Target');
    if (!id || !target || rel.getAttribute('TargetMode') === 'External' || /[:\\?#]|(^|\/)\.\.(\/|$)/.test(target)) continue;
    if (links.has(id)) throw new Error(unsupported);
    links.set(id, target.startsWith('/') ? target.slice(1) : directory + '/' + target.replace(/^\.\//, ''));
  }
  return links;
}

export function linkedPath(entry: Element, links: Map<string, string>) {
  const id = Array.from(entry.attributes).find(a => a.localName === 'id' && a.namespaceURI)?.value;
  const path = id && links.get(id);
  if (!path) throw new Error(unsupported);
  return path;
}

export class XmlParts {
  private readonly parts = new Map<string, Part>();
  private readonly fields = new Map<string, { field: OfficeField; update?: Update }>();
  readonly sections: OfficeSection[] = [];
  private tags = 0;
  private characters = 0;
  private readonly archive: ReadonlyMap<string, Uint8Array>;

  constructor(archive: ReadonlyMap<string, Uint8Array>) {
    this.archive = archive;
    for (const name of archive.keys()) {
      if (/(^|\/)_xmlsignatures\/|^META-INF\/.*signatures?.*\.xml$|(^|\/)vbaProject\.bin$/i.test(name)) {
        throw new Error(protectedFile);
      }
    }
  }

  read(path: string) {
    const existing = this.parts.get(path);
    if (existing) return existing.document;
    const bytes = this.archive.get(path);
    if (!bytes) throw new Error(unsupported);
    if (bytes.byteLength > 6 * 1024 * 1024 || this.parts.size >= 512) throw new Error(tooLarge);
    let xml;
    try {
      xml = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    } catch {
      throw new Error('UTF-8 형식의 문서만 웹에서 편집할 수 있어요.');
    }
    const declaration = xml.match(/^<\?xml\s[^?]*\?>/)?.[0] ?? '';
    if (/encoding\s*=/i.test(declaration) && !/encoding\s*=\s*['"]UTF-?8['"]/i.test(declaration)) throw new Error(unsupported);
    if (/<!DOCTYPE|<!ENTITY|<\?xml-stylesheet/i.test(xml)) throw new Error(unsupported);
    this.tags += (xml.match(/<(?![!?/])/g) ?? []).length;
    if (this.tags > 125000) throw new Error(tooLarge);
    const document = new DOMParser().parseFromString(xml, 'application/xml');
    if (!document.documentElement || document.getElementsByTagNameNS('*', 'parsererror').length) throw new Error(unsupported);
    this.parts.set(path, { path, declaration, document });
    return document;
  }

  section(label: string) {
    const section: OfficeSection = { label, fields: [] };
    this.sections.push(section);
    return section;
  }

  add(section: OfficeSection, options: Omit<OfficeField, 'id'>, update?: Update) {
    this.characters += options.value.length;
    if (this.fields.size >= 10000 || this.characters > 2_000_000) throw new Error(tooLarge);
    const field: OfficeField = { id: 'xml-' + this.fields.size, ...options };
    if (!update) field.readOnly = true;
    this.fields.set(field.id, { field, update });
    section.fields.push(field);
  }

  model(note: string, finish?: (copy: (source: Element) => Element) => void): OfficeModel {
    if (![...this.fields.values()].some(record => record.update)) {
      throw new Error('웹에서 바꿀 수 있는 본문이나 셀이 없어요. 기기에서 수정한 뒤 새 버전으로 올려 주세요.');
    }
    return {
      sections: this.sections.filter(section => section.fields.length),
      note,
      apply: changes => {
        // Every operation starts with pristine parts. A failed validation, a local
        // download and a later save must not mutate each other's editing basis.
        const copies = new Map<XMLDocument, XMLDocument>();
        const nodes = new Map<Element, Element>();
        const copy = (source: Element) => {
          const doc = source.ownerDocument;
          if (!copies.has(doc)) {
            const clone = doc.cloneNode(true) as XMLDocument;
            const originals = doc.querySelectorAll('*');
            const cloned = clone.querySelectorAll('*');
            originals.forEach((element, i) => nodes.set(element, cloned[i]));
            copies.set(doc, clone);
          }
          const node = nodes.get(source);
          if (!node) throw new Error(unsupported);
          return node;
        };
        let length = 0;
        for (const [id, value] of changes) {
          const record = this.fields.get(id);
          if (!record) throw new Error(unsupported);
          const { field, update } = record;
          if (field.value === value) continue;
          if (field.readOnly || !update) throw new Error('읽기 전용 항목은 바꿀 수 없어요.');
          if (value.length > (field.maxLength ?? 32767)) throw new Error(field.label + '의 입력 길이를 줄여 주세요.');
          length += value.length;
          if (length > 2_000_000) throw new Error(tooLarge);
          if (/[\u0000-\u0008\u000B-\u001F\uFFFE\uFFFF\uD800-\uDFFF]/u.test(value) ||
              (!field.multiline && /[\t\n]/.test(value))) throw new Error(field.label + '에 사용할 수 없는 문자가 있어요.');
          update(copy, value);
        }
        if (copies.size) finish?.(copy);
        const result = new Map<string, Uint8Array>();
        for (const { path, declaration, document } of this.parts.values()) {
          const clone = copies.get(document);
          if (!clone) continue;
          const xml = new XMLSerializer().serializeToString(clone);
          result.set(path, encoder.encode(declaration + xml.replace(/^<\?xml\s[^?]*\?>/, '')));
        }
        return result;
      },
    };
  }
}
