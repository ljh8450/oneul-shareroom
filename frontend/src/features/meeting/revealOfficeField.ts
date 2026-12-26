// A phone keyboard can resize both the modal and its nested field list after
// Chrome has already scrolled to the input. Move only those two scrollports.
export function revealOfficeField(dialog: HTMLDialogElement, field: HTMLElement) {
  if (!dialog.contains(field) || !field.matches('.office-field input, .office-field textarea, .office-filters input, .document-edit textarea')) return;
  const list = field.closest<HTMLElement>('.office-fields');
  for (const box of [list, dialog]) {
    if (!box || box.scrollHeight <= box.clientHeight) continue;
    const rect = field.getBoundingClientRect();
    const top = box.getBoundingClientRect().top + box.clientTop;
    const height = box.clientHeight;
    if (rect.top >= top + 4 && rect.bottom <= top + height - 4) continue;
    const inset = Math.max(0, (height - rect.height) / 2);
    box.scrollTop += rect.top - top - inset;
  }
}
