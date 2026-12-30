import { type CSSProperties, type ReactNode, useEffect, useRef, useState } from 'react';

// Do not fetch a hidden phone catalog until it is needed. Once opened, keep its
// editor and selection alive on tab changes and when returning to a narrow layout.
export function OnFirstView({ selected, children }: { selected: boolean; children: ReactNode }) {
  const [opened, setOpened] = useState(() => selected || !matchMedia('(max-width: 640px)').matches);
  useEffect(() => {
    if (opened) return;
    const phone = matchMedia('(max-width: 640px)');
    const update = () => {
      if (selected || !phone.matches) setOpened(true);
    };
    update();
    phone.addEventListener('change', update);
    return () => phone.removeEventListener('change', update);
  }, [opened, selected]);
  return selected || opened ? children : null;
}

// The same choices switch panels on phones and jump within the full desktop layout.
function jumpToSection(bar: HTMLElement, id: string) {
  const panels = bar.parentElement?.querySelectorAll<HTMLElement>('[data-view-anchor]');
  // A display:contents wrapper has no box to scroll or focus.
  let target: HTMLElement | undefined;
  for (const panel of panels ?? []) {
    if (panel.dataset.viewAnchor !== id) continue;
    target = panel.getClientRects().length ? panel :
      Array.from(panel.querySelectorAll<HTMLElement>('*')).find(node => node.getClientRects().length);
    if (target) break;
  }
  if (!target) return;
  const inset = getComputedStyle(bar).position === 'sticky' ? bar.offsetHeight : 0;
  const top = target.getBoundingClientRect().top + window.scrollY - inset - 16;
  window.scrollTo({ top });
  if (!target.matches('a, button, input, select, textarea, [tabindex]')) {
    target.tabIndex = -1;
    target.addEventListener('blur', () => target?.removeAttribute('tabindex'), { once: true });
  }
  target.focus({ preventScroll: true });
}

export function useMobileViews(initial: string, route = location.hash) {
  const [choice, setChoice] = useState({ route, id: '' });
  if (route !== choice.route) setChoice({ route, id: '' });
  const current = choice.route === route && choice.id || initial;
  const origin = useRef<HTMLSpanElement>(null);
  const bar = useRef<HTMLDivElement>(null);

  function select(id: string) {
    setChoice({ route, id });
  }

  function panel(...ids: string[]) {
    return { 'data-view-anchor': ids.length === 1 ? ids[0] : undefined, 'data-mobile-hidden': !ids.includes(current) || undefined };
  }

  function goTo(id: string, shortcuts = true) {
    select(id);
    requestAnimationFrame(() => {
      if (shortcuts && bar.current && matchMedia('(min-width: 641px)').matches) {
        jumpToSection(bar.current, id);
        return;
      }
      // The sticky bar's own rectangle no longer tells us where the panel begins.
      if (shortcuts && origin.current && matchMedia('(max-width: 640px)').matches) {
        window.scrollBy({ top: origin.current.getBoundingClientRect().top });
        return;
      }
      const top = bar.current?.getBoundingClientRect().top;
      if (top != null && (top <= 1 || top > innerHeight * .32)) {
        bar.current?.scrollIntoView({ block: 'start' });
      }
    });
  }

  function navigation(label: string, options: (string | [string, string[]])[], {
    onChange, shortcuts = false, layoutControl,
  }: { onChange?: () => void; shortcuts?: boolean; layoutControl?: ReactNode } = {}) {
    const groups = options.map(item => typeof item === 'string'
      ? { name: item, items: [item] } : { name: item[0], items: item[1] }).filter(group => group.items.length);
    const group = groups.find(entry => entry.items.includes(current));
    function change(id: string) {
      onChange?.();
      goTo(id, shortcuts);
    }
    return <>{shortcuts && <span ref={origin} className="view-origin" aria-hidden="true" />}
    <div className="mobile-views" data-shortcuts={shortcuts || undefined} data-current={current} ref={bar} role="group" aria-label={label}>
      <div className="view-choices" style={{
        '--view-count': groups.length,
        '--view-columns': groups.length > 5 ? Math.ceil(groups.length / 2) : groups.length,
      } as CSSProperties}>
        {groups.map(entry => <button key={entry.name} data-view={entry.items[0]} type="button"
          aria-pressed={entry === group} onClick={() => change(entry.items[0])}>{entry.name}{shortcuts && <span className="jump-label"> 바로가기</span>}</button>)}
      </div>
      {layoutControl}
      {group && group.items.length > 1 && <div className="view-sections" role="group" aria-label={group.name + ' 메뉴'}>
        {group.items.map(id => <button type="button" key={id} data-view={id} aria-pressed={current === id}
          onClick={() => change(id)}>{id === group.name ? ({
            '멤버':'멤버 목록', '회차':'현재 회차', '자료':'링크', '실시간':'통화·발표', '일정':'회차 정보', '준비':'준비 목록',
          } as Record<string, string>)[id] ?? id : id}{shortcuts && <span className="jump-label"> 바로가기</span>}</button>)}
      </div>}
    </div></>;
  }

  return { current, select, goTo, panel, navigation };
}
