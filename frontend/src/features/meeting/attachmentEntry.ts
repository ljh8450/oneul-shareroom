import type { CatalogPage, FileAsset } from './catalogApi';

type Page = CatalogPage<FileAsset>;
type Panel = 'attachments' | 'ai';
export type ReadFileEntry = (panel: Panel, signal: AbortSignal) => Promise<Page>;

// The two sibling effects can join during the same synchronous mount only. Never
// reuse a completed page, a second request from the same panel, or a later refresh.
export function fileEntry(read: (signal: AbortSignal) => Promise<Page>): ReadFileEntry {
  type Pending = { first: Panel; controller: AbortController; readers: number; page: Promise<Page> };
  let pending: Pending | undefined;
  return (panel, signal) => {
    if (signal.aborted) return Promise.reject(signal.reason);
    let current = pending;
    if (current && current.first !== panel && !current.controller.signal.aborted) {
      pending = undefined;
    } else {
      const controller = new AbortController();
      current = pending = { first: panel, controller, readers: 0, page: read(controller.signal) };
      queueMicrotask(() => { if (pending === current) pending = undefined; });
    }
    const shared = current;
    shared.readers++;
    return new Promise<Page>((resolve, reject) => {
      const cancel = () => {
        reject(signal.reason);
        if (--shared.readers === 0) shared.controller.abort();
      };
      signal.addEventListener('abort', cancel, { once: true });
      shared.page.then(resolve, reject).then(() => signal.removeEventListener('abort', cancel));
    });
  };
}
