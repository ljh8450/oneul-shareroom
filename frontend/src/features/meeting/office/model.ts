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

export type OfficeModel = {
  sections: OfficeSection[];
  note?: string;
  // Always apply changes to the original. Keys are part names, never server URLs.
  apply: (changes: ReadonlyMap<string, string>) => Map<string, Uint8Array>;
};
