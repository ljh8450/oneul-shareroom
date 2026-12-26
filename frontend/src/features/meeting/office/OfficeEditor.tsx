import { useMemo, useState } from 'react';
import { RevisionEditor } from '../FileTextEditor';
import { DocumentEditButton } from '../DocumentEditButton';
import { editableExcerpt } from '../editExcerpt';
import type { EditorProps } from '../FileTextEditor';
import type { OfficeField, OfficeSection } from './model';
import { fileLimit, openArchive } from './archive.ts';
import './editor.css';

type Document = {
  sections: OfficeSection[];
  note?: string;
  save: (changes: ReadonlyMap<string, string>) => Promise<Uint8Array>;
};
type Initial = { document: Document } | { error: string };
const pageSize = 30;

async function read(format: string, bytes: Uint8Array): Promise<Document> {
  if (format === 'hwp') return (await import('./hwp.ts')).openHwp(bytes);
  if (format !== 'docx' && format !== 'xlsx' && format !== 'pptx' && format !== 'hwpx') {
    throw new Error('이 형식은 웹에서 수정할 수 없어요.');
  }
  const [archive, { openXml }] = await Promise.all([openArchive(bytes), import('./xml')]);
  const { sections, note, apply } = openXml(format, archive.parts);
  return { sections, note, save: changes => archive.write(apply(changes)) };
}

export async function openOffice(name: string, data: Blob): Promise<Initial> {
  try {
    if (data.size > fileLimit) throw new Error('웹에서는 3 MiB까지 열 수 있어요.');
    const doc = await read(name.split('.').pop()!.toLowerCase(), new Uint8Array(await data.arrayBuffer()));
    if (!doc.sections.length) throw new Error('수정할 수 있는 문단이 없어요.');
    return { document: doc };
  } catch (error) {
    return { error: error instanceof Error && /[가-힣]/.test(error.message)
      ? error.message : '이 문서의 구조를 안전하게 읽을 수 없어요.' };
  }
}

export default function OfficeEditor({ initial, preview, ...props }: EditorProps & { initial: Initial; preview: boolean }) {
  const doc = 'document' in initial ? initial.document : undefined;
  const { source } = props;
  // Keep the selected section and search when entering the editor. Neither
  // orientation changes nor keyboard resize should discard an in-progress edit.
  const [reading, setReading] = useState(preview);
  const [section, select] = useState(0);
  const [query, search] = useState('');
  const [page, showPage] = useState(0);
  const [changes, update] = useState(new Map<string, string>());
  const current = doc?.sections[section];
  // Search original text and addresses, so the active input stays put while typing.
  const fields = useMemo(() => {
    const term = query.trim().toLowerCase();
    const all = current?.fields ?? [];
    return term ? all.filter(f => f.label.toLowerCase().includes(term) || f.value.toLowerCase().includes(term)) : all;
  }, [current, query]);
  const pages = Math.ceil(fields.length / pageSize);
  const visible = fields.slice(page * pageSize, (page + 1) * pageSize);
  const candidates = visible.map(field => changes.has(field.id)
    ? { ...field, value: changes.get(field.id)! } : field).filter(editableExcerpt);
  const format = source.name.split('.').pop()!.toUpperCase();
  const invalid = useMemo(() => {
    let n = 0;
    for (const value of changes.values()) {
      n += value.length;
      if (n > 1_000_000) return '한 번에 바꿀 수 있는 글자 수를 넘었어요. 내용을 줄여 주세요.';
      if (format !== 'XLSX' && /[\n\t]/.test(value)) return '기존 문단 안에서는 줄바꿈이나 탭을 추가할 수 없어요.';
      if (/[\u0000-\u0008\u000B-\u001F\uFFFE\uFFFF\uD800-\uDFFF]/u.test(value)) return '사용할 수 없는 문자를 지워 주세요.';
    }
  }, [changes, format]);

  function edit(field: OfficeField, value: string) {
    const copy = new Map(changes);
    if (field.value === value) copy.delete(field.id);
    else copy.set(field.id, value);
    update(copy);
  }
  async function build() {
    if (!doc || invalid || !changes.size) throw new Error(invalid ?? '변경할 내용을 확인해 주세요.');
    const bytes = await doc.save(changes);
    if (bytes.length > fileLimit) throw new Error('수정본이 3 MiB를 넘었어요. 입력 내용을 줄여 주세요.');
    return new File([bytes.slice()], source.name, { type: source.contentType });
  }

  const sectionLabel = reading ? '볼 구역' : '편집할 구역';
  return <RevisionEditor {...props} office error={'error' in initial ? initial.error : undefined}
    onEdit={reading ? () => setReading(false) : undefined}
    dirty={!!changes.size} build={build} invalid={invalid}>
    {({ locked, change }) => doc && current && <>
      <div className="office-tools">
        <p className="team-meta">{format} · v{source.version} · {Math.ceil(source.size / 1024).toLocaleString('ko-KR')} KiB</p>
        {(!locked || props.checking) && candidates.length > 0 && <DocumentEditButton
          accountId={props.accountId} checking={props.checking} target={() => ({
          fields: candidates,
          apply(selected, value) {
            const field = visible.find(f => f.id === selected.id);
            if (!field || field.readOnly || (changes.get(field.id) ?? field.value) !== selected.value) return;
            change(); edit(field, value); setReading(false);
          },
        })} />}
      </div>
      <p className="office-hint">{reading
        ? (format === 'XLSX' ? '셀 원본 값과 수식을 보여요. 계산 결과와 서식은 엑셀에서 확인하세요.'
          : '글과 표 내용을 읽기 쉽게 표시해요. 그림과 실제 배치는 원본에서 확인하세요.')
        : doc.note}</p>
      <div className="office-filters">
        <label>{sectionLabel}
          <select aria-label={sectionLabel} value={section} onChange={e => {
            select(Number(e.target.value)); search(''); showPage(0);
          }}>{doc.sections.map((item, index) => <option value={index} key={index}>{item.label}</option>)}</select>
        </label>
        <label>구역 안에서 찾기
          <input type="search" autoComplete="off" value={query} placeholder={format === 'XLSX' ? '셀 주소 또는 원래 값' : '원래 문구 또는 문단 번호'}
            onChange={e => { search(e.target.value); showPage(0); }} />
        </label>
      </div>
      <div className={'office-fields' + (reading ? ' office-preview' : '')} key={section + ':' + query + ':' + page}
        role="group" aria-label={current.label}>
        {!fields.length && <p role="status">해당하는 항목이 없어요.</p>}
        {visible.map(field => {
          if (reading) return <div className="office-line" key={field.id}>
            <span>{field.label}{field.kind === 'formula' && ' · 수식'}</span>
            <p>{field.value || <em>빈칸</em>}</p>
          </div>;
          const modified = changes.has(field.id);
          const value = changes.get(field.id) ?? field.value;
          const input = { value, readOnly: field.readOnly || locked, maxLength: field.maxLength ?? 32767,
            spellCheck: false, autoComplete: 'off', autoCapitalize: 'off', autoCorrect: 'off',
            onChange: (e: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) => {
              if (!locked && !field.readOnly) { change(); edit(field, e.target.value); }
            } };
          return <div className="office-field" data-modified={modified || undefined} key={field.id}>
            <label>{field.label}{field.readOnly ? field.kind === 'formula' ? ' · 수식 (읽기 전용)' : ' · 읽기 전용'
              : field.kind === 'number' ? ' · 숫자' : ''}
              {field.multiline || field.value.length > 32
                ? <textarea rows={value.length > 32 || value.includes('\n') ? 3 : 1} {...input} />
                : <input type="text" {...input} />}
            </label>
            {modified && <button className="team-text-button" type="button" disabled={locked}
              aria-label={field.label + ' 되돌리기'} onClick={() => { change(); edit(field, field.value); }}>되돌리기</button>}
          </div>;
        })}
      </div>
      {pages > 1 && <div className="office-paging">
        <button className="team-text-button" type="button" disabled={!page} onClick={() => showPage(page - 1)}>이전</button>
        <span>{page + 1} / {pages} · {fields.length.toLocaleString('ko-KR')}개</span>
        <button className="team-text-button" type="button" disabled={page >= pages - 1} onClick={() => showPage(page + 1)}>다음</button>
      </div>}
      {!reading && <p className="team-meta" role="status">{changes.size ? '수정한 항목 ' + changes.size + '개 · 저장 전' : '수정한 뒤 저장하거나 기기에 내려받을 수 있어요.'}</p>}
      {(format === 'HWP' || format === 'HWPX') && <details className="office-credit">
        <summary>한글 문서 안내</summary>본 제품은 한글과컴퓨터의 한/글 문서 파일(.hwp) 공개 문서를 참고하여 개발하였습니다.
      </details>}
    </>}
  </RevisionEditor>;
}
