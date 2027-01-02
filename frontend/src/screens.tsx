import { useEffect, useState, type ComponentType, type ReactNode } from 'react';

// Only code is shared. Never put session results, user data or page state here.
// Render synchronously on a warm hit and directly on module resolution otherwise.
export function screen<P extends object>(load: () => Promise<ComponentType<P>>) {
  let ready: ComponentType<P> | undefined;
  let pending: Promise<void> | undefined;
  function warm() {
    return pending ??= load().then(component => { ready = component; }).catch(() => {
      pending = undefined;
    });
  }
  function Screen({ fallback, ...props }: P & { fallback: ReactNode }) {
    const [View, setView] = useState(() => ready);
    const [failed, setFailed] = useState(false);
    useEffect(() => {
      if (View) return;
      let disposed = false;
      void warm().then(() => {
        if (disposed) return;
        if (ready) setView(() => ready);
        else setFailed(true);
      });
      return () => { disposed = true; };
    }, [View]);
    if (View) return <View {...props as P} />;
    if (!failed) return fallback;
    return <section className="screen-retry">
      <p role="alert">화면을 불러오지 못했어요. 연결을 확인하고 작성 중인 내용을 보관한 뒤 새로고침해 주세요.</p>
      <button className="secondary-button" type="button" onClick={() => location.reload()}>새로고침</button>
    </section>;
  }
  return { Screen, warm };
}

export const workspace = screen(() => import('./TeamWorkspace').then(module => module.TeamWorkspace));
export const today = screen(() => import('./features/today/TodayPage').then(module => module.TodayPage));
export const dashboard = screen(() => import('./features/today/PlannerDashboard').then(module => module.PlannerDashboard));
