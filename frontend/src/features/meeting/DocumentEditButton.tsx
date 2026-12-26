import { lazy, Suspense, useState } from 'react';
import type { EditTarget } from './editExcerpt';

const DocumentEdit = lazy(() => import('./DocumentEdit').catch(() => ({
  default: () => <p role="alert">AI 수정 도구를 열지 못했어요. 수정본을 보관한 뒤 다시 열어 주세요.</p>,
})));

export function DocumentEditButton({ accountId, checking, target }: {
  accountId: string; checking: boolean; target: () => EditTarget;
}) {
  const [opened, open] = useState<EditTarget | null>();
  // Keep the same idempotency keys when the user closes and reopens the assistant.
  return <>
    <button type="button" className="team-text-button document-edit-trigger" aria-haspopup="dialog" hidden={checking} disabled={checking}
      onClick={() => open(target())}>AI 수정 요청</button>
    {opened !== undefined && <Suspense fallback={<span role="status">도구 여는 중…</span>}>
      <DocumentEdit key={accountId} accountId={accountId} checking={checking} target={opened} close={() => open(null)} />
    </Suspense>}
  </>;
}
