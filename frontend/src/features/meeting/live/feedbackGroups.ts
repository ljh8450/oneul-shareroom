import type {Feedback} from './liveMeetingApi';

export type FeedbackOrder = 'TEXT' | 'LOCATION' | 'STATUS';

// A group checkbox must only select the same kind and wording. Location and
// status add sections, never a bulk action over unrelated comments.
export function groupFeedback(items: Feedback[], order: FeedbackOrder) {
  const sections = new Map<string, Map<string,Feedback[]>>();
  for (const item of items) {
    const a = item.anchor;
    const section = order === 'TEXT' ? '' : order === 'STATUS' ? item.status
      : JSON.stringify([a.kind,a.referenceId,a.versionId,a.sourceVersion,a.pageOrSlide,a.paragraph,a.x,a.y]);
    const groups = sections.get(section) ?? new Map<string,Feedback[]>();
    sections.set(section,groups);
    const text = JSON.stringify([item.kind,item.body]);
    const group = groups.get(text);
    if (group) group.push(item);
    else groups.set(text,[item]);
  }
  const keys = order === 'STATUS' ? ['OPEN','RESOLVED'] : [...sections.keys()];
  return keys.flatMap(section => {
    const groups = sections.get(section);
    if (!groups) return [];
    return [...groups].map(([key,group],index) => ({
      key: JSON.stringify([section,key]), group, heading: index === 0 && order !== 'TEXT',
    }));
  });
}
