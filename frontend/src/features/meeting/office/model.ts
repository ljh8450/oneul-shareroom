export type OfficeField = {
  id: string;
  label: string;
  value: string;
  kind?: 'text' | 'number' | 'formula';
  readOnly?: boolean;
  multiline?: boolean;
  maxLength?: number;
};

export type OfficeSection = { label: string; fields: OfficeField[] };

// A Hangul syllable replacing another at the same offset keeps the line
// anchors. Moving a space or changing any other character requires reflow.
export function sameHangulLayout(before: string, after: string) {
  return before.length === after.length && before.replace(/[가-힣]/g, '가') === after.replace(/[가-힣]/g, '가');
}

export type OfficeModel = {
  sections: OfficeSection[];
  note?: string;
  // Always apply changes to the original. Keys are part names, never server URLs.
  apply: (changes: ReadonlyMap<string, string>) => Map<string, Uint8Array>;
};
