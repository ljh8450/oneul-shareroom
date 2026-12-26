import type { OfficeField } from './office/model';

export function editableExcerpt(field: OfficeField) {
  return !field.readOnly && field.kind !== 'formula' && !!field.value.trim();
}

export function documentRequest(field: OfficeField, instruction: string, consent: boolean) {
  const text = field.value;
  const editInstruction = instruction.trim();
  if (!consent || !editableExcerpt(field) || !editInstruction || [...text].length > 1500 ||
      [...editInstruction].length > 300 || badCharacters.test(text) || badCharacters.test(editInstruction)) return;
  // Never forward the file record, field label, address, surrounding text or other edits.
  return { kind: 'PERSONAL_PLAN', fieldAssist: 'document', externalConsent: true,
    text, editInstruction, editKind: field.kind === 'number' ? 'number' : 'text' };
}

const badCharacters = /[\u0000-\u0008\u000B-\u001F\u007F-\u009F\uFFFE\uFFFF\uD800-\uDFFF]/u;

export function suggestionError(field: OfficeField, value: string) {
  if (!editableExcerpt(field) || !value.trim()) return '적용할 내용을 확인해 주세요.';
  if (value === field.value) return '원문과 같아요. 요청이나 제안을 수정해 주세요.';
  if ([...value].length > 2000 || value.length > (field.maxLength ?? 32767)) return '제안을 입력칸 길이에 맞게 줄여 주세요.';
  if (badCharacters.test(value) || (!field.multiline && /[\n\t]/.test(value))) return '줄바꿈이나 특수 제어 문자를 지워 주세요.';
  if (field.kind === 'number') {
    const digits = value.replace(/\D/g, '').replace(/^0+|0+$/g, '');
    if (!/^-?\d+(?:\.\d+)?$/.test(value) || digits.length > 15 ||
        !Number.isFinite(Number(value)) || (Number(value) === 0 && digits.length)) {
      return '수식과 단위를 빼고 유효 숫자 15자리 이내로 적어 주세요.';
    }
  }
  return '';
}

export type EditTarget = { fields: OfficeField[]; apply: (field: OfficeField, value: string) => void };
