import { useRef, useState } from 'react';

// Keep drafts and live subscriptions mounted. Desktop shows the original layout.
export function useMobileViews(initial: string, route = location.hash) {
  const [choice, setChoice] = useState({ route, id: '' });
  if (route !== choice.route) setChoice({ route, id: '' });
  const current = choice.route === route && choice.id || initial;
  const bar = useRef<HTMLDivElement>(null);

  function select(id: string) {
    setChoice({ route, id });
  }

  function panel(...ids: string[]) {
    return { 'data-mobile-hidden': !ids.includes(current) || undefined };
  }

  function navigation(label: string, options: (string | [string, string[]])[], onChange?: () => void) {
    const groups = options.map(item => typeof item === 'string'
      ? { name: item, items: [item] } : { name: item[0], items: item[1] }).filter(group => group.items.length);
    const group = groups.find(entry => entry.items.includes(current));
    function change(id: string) {
      onChange?.();
      select(id);
      requestAnimationFrame(() => {
        const top = bar.current?.getBoundingClientRect().top;
        if (top != null && (top <= 1 || top > innerHeight * .32)) {
          bar.current?.scrollIntoView({ block: 'start' });
        }
      });
    }
    return <div className="mobile-views" data-current={current} ref={bar} role="group" aria-label={label}>
      <div className="view-choices" style={{ gridTemplateColumns: 'repeat(' + (groups.length > 5 ? Math.ceil(groups.length / 2) : groups.length) + ',minmax(0,1fr))' }}>
        {groups.map(entry => <button key={entry.name} data-view={entry.items[0]} type="button"
          aria-pressed={entry === group} onClick={() => change(entry.items[0])}>{entry.name}</button>)}
      </div>
      {group && group.items.length > 1 && <div className="view-sections" role="group" aria-label={group.name + ' 메뉴'}>
        {group.items.map(id => <button type="button" key={id} data-view={id} aria-pressed={current === id}
          onClick={() => change(id)}>{id === group.name ? ({
            '멤버':'멤버 목록', '회차':'현재 회차', '자료':'링크', '실시간':'통화·발표', '일정':'회차 정보', '준비':'준비 목록',
          } as Record<string, string>)[id] ?? id : id}</button>)}
      </div>}
    </div>;
  }

  return { current, select, panel, navigation };
}
