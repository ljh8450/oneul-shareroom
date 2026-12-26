import type { OfficeSection } from './model';
import { child, elements, linkedPath, makeChild, protectedFile, relationships, setText, unsupported, XmlParts } from './xmlParts.ts';

type Copy = (source: Element) => Element;
const numberPattern = /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/;

// ST_Xstring reserves _xHHHH_ sequences. Escape the first underscore of
// literal strings rather than turning user input into an Excel control code.
function literal(text: string) {
  return text.replace(/_(?=x[\da-f]{4}_)/gi, '_x005F_');
}

function coordinate(address: string) {
  const match = address.match(/^([A-Z]{1,3})([1-9]\d{0,6})$/);
  if (!match) throw new Error(unsupported);
  let column = 0;
  for (const letter of match[1]) column = column * 26 + letter.charCodeAt(0) - 64;
  return { column, row: Number(match[2]) };
}

function columnName(column: number) {
  let name = '';
  while (column) {
    column--;
    name = String.fromCharCode(65 + column % 26) + name;
    column = Math.floor(column / 26);
  }
  return name;
}

function range(address: string) {
  const [first, last = first] = address.split(':');
  const from = coordinate(first);
  const to = coordinate(last);
  return (column: number, row: number) =>
    (column !== from.column || row !== from.row) && column >= from.column && row >= from.row &&
    column <= to.column && row <= to.row;
}

function insert(cell: Element, node: Element) {
  return cell.insertBefore(node, child(cell, 'extLst') ?? null);
}

function writeScalar(cell: Element, input: string, asNumber: boolean) {
  child(cell, 'v')?.remove();
  cell.removeAttribute('t');
  if (input === '') return;
  if (asNumber) {
    const value = input.trim();
    const significant = value.split(/[eE]/)[0].replace(/\D/g, '').replace(/^0+|0+$/g, '');
    if (!numberPattern.test(value) || !Number.isFinite(Number(value)) ||
        (Number(value) === 0 && significant.length > 0) || significant.length > 15) {
      throw new Error(cell.getAttribute('r') + ' 셀에는 유효 숫자 15자리 이내의 숫자를 입력해 주세요.');
    }
    insert(cell, makeChild(cell, 'v')).textContent = value;
  } else {
    cell.setAttribute('t', 'inlineStr');
    const inline = insert(cell, makeChild(cell, 'is'));
    setText(inline.appendChild(makeChild(inline, 't')), literal(input));
  }
}

function textRuns(parent: Element) {
  return elements(parent, 't').filter(node => node.parentElement === parent || node.parentElement?.localName === 'r');
}

function stringFields(parts: XmlParts, section: OfficeSection, address: string, source: Element,
    shared?: { ref: Element; index: number; usages: Map<number, number> }) {
  const runs = textRuns(source);
  if (!runs.length && !source.childElementCount && !shared) {
    parts.add(section, { label: address, value: '', kind: 'text', multiline: true },
      (copy, value) => setText(copy(source).appendChild(makeChild(source, 't')), literal(value)));
  }
  for (const [i, run] of runs.entries()) {
    const label = address + (i ? ' · 구간 ' + (i + 1) : '');
    const raw = run.textContent ?? '';
    const escaped = /_x[\da-f]{4}_/i.test(raw);
    const update = (copy: Copy, text: string) => {
      let item = copy(source);
      if (shared && (shared.usages.get(shared.index) ?? 0) > 1) {
        // Copy on write. Shared strings (including styled runs) in another
        // worksheet must not silently change with this one cell.
        const ref = copy(shared.ref);
        const table = item.parentElement!;
        if (Number(ref.textContent) === shared.index) {
          const count = table.children.length - (table.lastElementChild?.localName === 'extLst' ? 1 : 0);
          item = insert(table, item.cloneNode(true) as Element);
          ref.textContent = String(count);
          if (table.hasAttribute('uniqueCount')) table.setAttribute('uniqueCount', String(count + 1));
        } else {
          item = table.children[Number(ref.textContent)];
        }
      }
      setText(textRuns(item)[i], literal(text));
      if ((item.textContent ?? '').length > 32767) throw new Error(address + ' 셀을 32,767자 이하로 줄여 주세요.');
    };
    parts.add(section, { label, value: raw, multiline: true, kind: 'text', maxLength: 32767 },
      escaped || child(source, 'rPh') ? undefined : update);
  }
}

// An Excel date is normally a serial number in a cell with a date style.
// Do not let 20261226 replace a serial or infer a date system from a locale.
export function numberFormat(id: number, code?: string) {
  if (code !== undefined) {
    if (code.length > 1024) throw new Error(unsupported);
    // Ignore quoted suffixes, escaped characters, colour and locale tags.
    const tokens = code.replace(/"[^"]*"|[\\_*].|\[[^\]]*\]/g, m => /^\[[hms]+\]$/i.test(m) ? m : '');
    if (/[ymdhs]/i.test(tokens)) return 'date';
    if (tokens.includes('%')) return 'percent';
  } else {
    if ((id >= 14 && id <= 22) || (id >= 27 && id <= 36) || (id >= 45 && id <= 47) ||
        (id >= 50 && id <= 58) || (id >= 71 && id <= 81)) return 'date';
    if (id === 9 || id === 10) return 'percent';
  }
}

function formats(styles?: XMLDocument) {
  if (!styles) return [];
  const codes = new Map<number, ReturnType<typeof numberFormat>>();
  const list = child(styles.documentElement, 'numFmts');
  if (list) for (const fmt of elements(list, 'numFmt')) {
    const id = Number(fmt.getAttribute('numFmtId'));
    codes.set(id, numberFormat(id, fmt.getAttribute('formatCode') ?? ''));
  }
  const cells = child(styles.documentElement, 'cellXfs');
  if (!cells) return [];
  const base = child(styles.documentElement, 'cellStyleXfs')?.children;
  return elements(cells, 'xf').map(xf => {
    const parent = base?.[Number(xf.getAttribute('xfId'))];
    const id = Number(xf.getAttribute('numFmtId') ?? parent?.getAttribute('numFmtId') ?? 0);
    return codes.has(id) ? codes.get(id) : numberFormat(id);
  });
}

// A table column's name also occurs in the table definition and possibly in
// formulas. Only protect the header on the sheet owning this relationship.
export function tableHeaders(parts: XmlParts, path: string, sheet: XMLDocument) {
  const headers = new Map<number, { first: number; last: number }[]>();
  const refs = elements(sheet, 'tablePart');
  if (refs.length > 512) throw new Error(unsupported);
  if (refs.length) {
    const rels = parts.read(path.replace(/([^/]+)$/, '_rels/$1.rels'));
    const links = new Map<string, string>();
    for (const rel of elements(rels, 'Relationship')) {
      const target = rel.getAttribute('Target')?.match(/^(?:\.\.\/|\/xl\/)(tables\/[^\\/:?#]+\.xml)$/);
      const id = rel.getAttribute('Id');
      if (!target || !id || rel.getAttribute('TargetMode') === 'External' || !rel.getAttribute('Type')?.endsWith('/table')) continue;
      if (links.has(id)) throw new Error(unsupported);
      links.set(id, 'xl/' + target[1]);
    }
    for (const ref of refs) {
      const table = parts.read(linkedPath(ref, links)).documentElement;
      if (table.localName !== 'table') throw new Error(unsupported);
      if (table.getAttribute('headerRowCount') === '0') continue;
      const [first, last = first] = (table.getAttribute('ref') ?? '').split(':');
      const start = coordinate(first);
      const columns = headers.get(start.row) ?? [];
      columns.push({ first: start.column, last: coordinate(last).column });
      headers.set(start.row, columns);
    }
  }
  return (column: number, row: number) =>
    headers.get(row)?.some(h => h.first <= column && column <= h.last) ?? false;
}

export function sheetColumns(sheet: XMLDocument) {
  const hidden = new Uint8Array(16385);
  const styles = new Uint32Array(hidden.length);
  let span = 0;
  for (const col of elements(sheet, 'col')) {
    const first = Number(col.getAttribute('min'));
    const last = Number(col.getAttribute('max'));
    span += last - first + 1;
    if (!Number.isInteger(first) || !Number.isInteger(last) || first < 1 || last < first ||
        last >= hidden.length || span > 32768) throw new Error(unsupported);
    if (/^(1|true)$/.test(col.getAttribute('hidden') ?? '') ||
        (col.hasAttribute('width') && Number(col.getAttribute('width')) === 0)) {
      hidden.fill(1, first, last + 1);
    }
    styles.fill(Number(col.getAttribute('style')), first, last + 1);
  }
  return { hidden, styles };
}

function requestRecalculation(book: Element) {
  let calc = child(book, 'calcPr');
  if (!calc) {
    const later = ['oleSize', 'customWorkbookViews', 'pivotCaches', 'smartTagPr', 'smartTagTypes', 'webPublishing',
      'fileRecoveryPr', 'webPublishObjects', 'extLst'];
    calc = book.insertBefore(makeChild(book, 'calcPr'), Array.from(book.children).find(node => later.includes(node.localName)) ?? null);
  }
  calc.setAttribute('fullCalcOnLoad', '1');
  calc.setAttribute('forceFullCalc', '1');
}

export function spreadsheet(parts: XmlParts, archive: ReadonlyMap<string, Uint8Array>) {
  const book = parts.read('xl/workbook.xml');
  if (elements(book, 'workbookProtection').some(node => node.attributes.length) || elements(book, 'fileSharing').length) {
    throw new Error(protectedFile);
  }
  const links = relationships(parts.read('xl/_rels/workbook.xml.rels'), 'xl');
  const shared = archive.has('xl/sharedStrings.xml') ? elements(parts.read('xl/sharedStrings.xml'), 'si') : [];
  const styles = formats(archive.has('xl/styles.xml') ? parts.read('xl/styles.xml') : undefined);
  const usages = new Map<number, number>();
  const formulas: Element[] = [];
  for (const entry of elements(book, 'sheet')) {
    const path = linkedPath(entry, links);
    if (/^xl\/chartsheets\//.test(path)) continue;
    if (!/^xl\/worksheets\/[^/]+\.xml$/.test(path)) throw new Error(unsupported);
    const sheet = parts.read(path);
    if (elements(sheet, 'sheetProtection').length) throw new Error(protectedFile);
    const section = parts.section(entry.getAttribute('name') || '시트 ' + (parts.sections.length + 1));
    const hidden = ['hidden', 'veryHidden'].includes(entry.getAttribute('state') ?? '');
    const data = child(sheet.documentElement, 'sheetData');
    if (!data) throw new Error(unsupported);
    const columns = sheetColumns(sheet);
    const header = tableHeaders(parts, path, sheet);
    // A merged region's first cell is the only visible value. Other cells,
    // including cells populated by array formulas, are never editable.
    const ranges = [...elements(sheet, 'mergeCell'), ...elements(data, 'f').filter(f => f.hasAttribute('ref'))]
      .map(node => range(node.getAttribute('ref') ?? ''));
    const cells = elements(data, 'c');
    if (ranges.length * cells.length > 5_000_000) throw new Error('표의 병합 구간이 너무 많아요. 기기에서 수정해 주세요.');
    let previousRow: Element | null = null;
    let previousColumn = 0;
    let blanks = 0;
    for (const cell of cells) {
      const address = cell.getAttribute('r');
      if (!address || cell.parentElement?.localName !== 'row') continue;
      const type = cell.getAttribute('t') ?? 'n';
      const v = child(cell, 'v');
      const value = v?.textContent ?? '';
      const f = child(cell, 'f');
      if (f) formulas.push(cell);
      if (type === 's') usages.set(Number(value), (usages.get(Number(value)) ?? 0) + 1);
      if (hidden || /^(1|true)$/.test(cell.parentElement.getAttribute('hidden') ?? '') ||
          (cell.parentElement.hasAttribute('ht') && Number(cell.parentElement.getAttribute('ht')) === 0)) continue;
      const { column, row } = coordinate(address);
      const rowStyle = cell.parentElement.getAttribute('s');
      const format = (col: number, style?: string | null) => styles[Number(style ?? rowStyle ?? columns.styles[col])];
      // Only expose short gaps between two explicit cells on the same row.
      // Never materialize the entire dimension of a sparse workbook.
      if (previousRow === cell.parentElement && column - previousColumn <= 9 &&
          cell.parentElement.getAttribute('r') === String(row) && ranges.length < 1000) {
        for (let col = previousColumn + 1; col < column && blanks < 256; col++) {
          if (columns.hidden[col] || format(col) === 'date' || header(col, row) || ranges.some(inRange => inRange(col, row))) continue;
          const label = columnName(col) + row;
          blanks++;
          parts.add(section, { label, value: '', kind: 'text', multiline: true }, (copy, input) => {
            const next = copy(cell);
            const rowNode = next.parentElement!;
            let before = next;
            // More than one gap can be filled in arbitrary input order.
            while (before.previousElementSibling?.localName === 'c' &&
                   coordinate(before.previousElementSibling.getAttribute('r') ?? '').column > col) {
              before = before.previousElementSibling;
            }
            const inserted = rowNode.insertBefore(makeChild(rowNode, 'c'), before);
            inserted.setAttribute('r', label);
            writeScalar(inserted, input, numberPattern.test(input) && !/^0\d/.test(input));
          });
        }
      }
      previousRow = cell.parentElement;
      previousColumn = column;
      if (columns.hidden[column]) continue;
      const display = format(column, cell.getAttribute('s'));
      if (f) {
        parts.add(section, { label: address, value: f.textContent ? '=' + f.textContent : '공유 수식', kind: 'formula' });
      } else if (ranges.some(inRange => inRange(column, row)) || cell.hasAttribute('cm') || cell.hasAttribute('vm')) {
        continue;
      } else if (header(column, row) || type === 'd' || display === 'date') {
        const text = type === 's' ? shared[Number(value)] : child(cell, 'is');
        const kind = header(column, row) ? '표 머리글' : '날짜/시간';
        parts.add(section, { label: address + ' · ' + kind, value: text?.textContent ?? value });
      } else if (type === 's') {
        const index = Number(value);
        if (!v || !/^\d+$/.test(value) || !shared[index]) throw new Error(unsupported);
        stringFields(parts, section, address, shared[index], { ref: v, index, usages });
      } else if (type === 'inlineStr' && child(cell, 'is')) {
        stringFields(parts, section, address, child(cell, 'is')!);
      } else if (type === 'n' || type === 'str' || type === 'inlineStr') {
        const numeric = type === 'n' && value !== '';
        parts.add(section, { label: address, value, kind: numeric ? 'number' : 'text', multiline: !numeric },
          (copy, input) => writeScalar(copy(cell), input, numeric || (!value && numberPattern.test(input) && !/^0\d/.test(input))));
      } else {
        parts.add(section, { label: address, value: type === 'b' ? (value === '1' ? 'TRUE' : 'FALSE') : value });
      }
    }
  }

  const hint = styles.includes('percent') ? '백분율은 25% 대신 0.25처럼 입력하세요. ' : '';
  return parts.model(hint + '표 머리글·날짜/시간·수식은 읽기 전용이에요. 날짜는 일련번호로 보일 수 있고, 수식은 엑셀에서 열 때 다시 계산해요.',
    copy => {
      if (!formulas.length) return;
      // A cached result could be stale after an edit on any sheet.
      for (const cell of formulas) {
        const cached = child(cell, 'v');
        if (cached) copy(cached).remove();
      }
      requestRecalculation(copy(book.documentElement));
    });
}
