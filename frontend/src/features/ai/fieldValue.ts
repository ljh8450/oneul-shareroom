const formats = {
  date: 'YYYY-MM-DD',
  time: 'HH:mm',
  'datetime-local': 'YYYY-MM-DDTHH:mm',
};

export type TemporalKind = keyof typeof formats;
type AssistKind = TemporalKind | 'title' | 'number' | 'text';

export function isTemporal(kind: string): kind is TemporalKind {
  return Object.hasOwn(formats, kind);
}

// Some engines report input.type === 'text' for unsupported date controls.
export function assistKind(field: HTMLInputElement | HTMLTextAreaElement): AssistKind {
  if (field.hasAttribute('data-ai-title')) return 'title';
  const declared = field.getAttribute('type')?.toLowerCase();
  if (declared && isTemporal(declared)) return declared;
  return field.type === 'number' ? 'number' : 'text';
}

export function formatHint(kind: TemporalKind) {
  return formats[kind];
}

function calendarDay(value: string) {
  if (!/^(?!0000)\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  // Round-trip in UTC to reject rollover (e.g. February 30) without local DST.
  const day = new Date(value + 'T00:00:00Z');
  return Number.isFinite(day.getTime()) && day.toISOString().slice(0, 10) === value;
}

const minute = /^(?:[01]\d|2[0-3]):[0-5]\d$/;

function matchesFormat(kind: TemporalKind, value: string) {
  if (kind === 'date') return calendarDay(value);
  if (kind === 'time') return minute.test(value);
  return value.length === 16 && value[10] === 'T'
    && calendarDay(value.slice(0, 10)) && minute.test(value.slice(11));
}

// AI suggestions use fixed-width local dates and minutes, never offsets or seconds.
export function validTemporal(kind: TemporalKind, value: string, min = '', max = '') {
  return matchesFormat(kind, value)
    && (!matchesFormat(kind, min) || value >= min)
    && (!matchesFormat(kind, max) || value <= max);
}
