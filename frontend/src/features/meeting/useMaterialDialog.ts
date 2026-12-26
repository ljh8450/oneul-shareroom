import { useEffect, useRef } from 'react';

// Keep the editor inside the part of the page left visible by the phone keyboard.
export function useMaterialDialog(dirty: boolean) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const element = dialog.current;
    const origin = document.activeElement;
    const viewport = window.visualViewport;
    function fitKeyboard() {
      if (!viewport || !element) return;
      element.style.setProperty('--editor-viewport', viewport.height + 'px');
      element.style.setProperty('--editor-offset', viewport.offsetTop + 'px');
    }
    fitKeyboard();
    viewport?.addEventListener('resize', fitKeyboard);
    viewport?.addEventListener('scroll', fitKeyboard);
    element?.showModal();
    return () => {
      viewport?.removeEventListener('resize', fitKeyboard);
      viewport?.removeEventListener('scroll', fitKeyboard);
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
