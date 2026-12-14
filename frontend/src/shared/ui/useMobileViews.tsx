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

  function navigation(label: string, options: string[], onChange?: () => void) {
    const main = options.slice(0, 3);
    const rest = options.slice(3);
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
      {main.map(id => <button key={id} data-view={id} type="button" aria-pressed={current === id}
        onClick={() => change(id)}>{id}</button>)}
      {rest.length > 0 && <select aria-label={label + ' 더보기'} value={rest.includes(current) ? current : ''}
        data-active={rest.includes(current)} onChange={event => change(event.target.value)}>
        <option value="" disabled>더보기</option>
        {rest.map(id => <option key={id}>{id}</option>)}
      </select>}
    </div>;
  }

  return { current, select, panel, navigation };
}
