import { useEffect, useRef } from 'react';
import { revealOfficeField } from './revealOfficeField';

// Keep the editor inside the part of the page left visible by the phone keyboard.
export function useMaterialDialog(dirty: boolean) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const element = dialog.current;
    const origin = document.activeElement;
    const viewport = window.visualViewport;
    let pending = 0;
    function followInput() {
      if (!viewport || !element?.matches('.office-editor, .document-edit') || pending) return;
      pending = requestAnimationFrame(() => {
        pending = 0;
        const field = document.activeElement;
        if (field instanceof HTMLElement && field.closest('dialog') === element &&
            viewport.scale === 1 && viewport.height < window.innerHeight - 60) {
          revealOfficeField(element, field);
        }
      });
    }
    function fitKeyboard() {
      if (!viewport || !element) return;
      element.style.setProperty('--editor-viewport', viewport.height + 'px');
      element.style.setProperty('--editor-offset', viewport.offsetTop + 'px');
      followInput();
    }
    fitKeyboard();
    viewport?.addEventListener('resize', fitKeyboard);
    viewport?.addEventListener('scroll', fitKeyboard);
    element?.addEventListener('focusin', followInput);
    element?.addEventListener('input', followInput);
    element?.showModal();
    return () => {
      viewport?.removeEventListener('resize', fitKeyboard);
      viewport?.removeEventListener('scroll', fitKeyboard);
      element?.removeEventListener('focusin', followInput);
      element?.removeEventListener('input', followInput);
      cancelAnimationFrame(pending);
      element?.close();
      if (origin instanceof HTMLElement && origin.isConnected) origin.focus();
    };
  }, []);

  useEffect(() => {
    if (!dirty) return;
    function warn(event: BeforeUnloadEvent) {
      event.preventDefault();
      event.returnValue = true;
    }
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);
  return dialog;
}
