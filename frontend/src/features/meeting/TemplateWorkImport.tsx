import { useId, useState } from 'react';
import { parseFileText, textLimit } from './fileText';
import type { TextFormat } from './TemplateWorkText';

export default function TextImport({ body, maxLength, apply, onPending }: {
  body: string; maxLength?: number; apply: (text: string, format: TextFormat) => void;
  onPending: (pending: boolean) => void;
}) {
  const id = useId();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [replacement, setReplacement] = useState<{ text: string; format: TextFormat } | null>(null);

  async function read(file: File) {
    setError('');
    const format = file.name.toLowerCase().split('.').pop();
    if (!file.name.includes('.') || (format !== 'txt' && format !== 'md')) {
      setError('TXT 또는 MD 파일을 선택해 주세요.');
      return;
    }
    if (file.size > textLimit) {
      setError('256 KiB 이하의 텍스트 파일을 선택해 주세요.');
      return;
    }
    setBusy(true);
    onPending(true);
    let confirm = false;
    try {
      const result = parseFileText(await file.arrayBuffer());
      if ('error' in result) {
        setError(result.error);
        return;
      }
      const { text } = result;
      if (!text.trim()) {
        setError('내용이 있는 파일을 선택해 주세요.');
        return;
      }
      if (maxLength && text.length > maxLength) {
        setError('양식 본문은 4,000자까지 가져올 수 있어요. 파일 내용을 줄여 주세요.');
        return;
      }
      confirm = !!body && body !== text;
      if (confirm) setReplacement({ text, format });
      else apply(text, format);
    } catch {
      setError('파일을 읽지 못했어요. 파일을 확인하고 다시 선택해 주세요.');
    } finally {
      setBusy(false);
      if (!confirm) onPending(false);
    }
  }

  return <div className="meeting-field">
    <label htmlFor={id}>TXT·MD 가져오기</label>
    <input id={id} type="file" accept=".txt,.md" disabled={busy || !!replacement} onChange={event => {
      const file = event.target.files?.[0];
      event.target.value = '';
      if (file) void read(file);
    }} />
    {busy && <span role="status">파일을 읽고 있어요.</span>}
    {error && <span role="alert" className="team-message team-error">{error}</span>}
    {replacement && <div className="team-message">
      <span role="status">현재 본문을 파일 내용으로 바꿀까요? 기기의 파일은 그대로 남아요.</span>
      <div className="team-actions">
        <button type="button" className="team-secondary" onClick={() => {
          setReplacement(null);
          onPending(false);
        }}>취소</button>
        <button type="button" className="team-primary" onClick={() => {
          apply(replacement.text, replacement.format);
          setReplacement(null);
          onPending(false);
        }}>본문 바꾸기</button>
      </div>
    </div>}
  </div>;
}
