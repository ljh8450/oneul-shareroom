export function exceedsAiLimit(value: string) {
  let points = 0;
  for (const char of value) {
    const point = char.codePointAt(0)!;
    if (!point || (point >= 0xd800 && point <= 0xdfff) || ++points > 12000) return true;
  }
  return false;
}

// A slow request owns the next tick. Hiding the document invalidates late responses
// and returning schedules one fresh read, even if a canceled read is still settling.
export function pollVisible(delay: number, check: (signal: AbortSignal) => Promise<void>,
                            failed: (error: unknown) => void) {
  let timer: number | undefined;
  let request: AbortController | undefined;
  let stopped = false;
  async function tick() {
    if (stopped || document.hidden || request) return;
    const ctrl = new AbortController();
    request = ctrl;
    try {
      await check(ctrl.signal);
    } catch (error) {
      if (!ctrl.signal.aborted) failed(error);
    } finally {
      request = undefined;
      if (!stopped && !document.hidden) timer = window.setTimeout(tick,ctrl.signal.aborted ? 0 : delay);
    }
  }
  function visibility() {
    window.clearTimeout(timer);
    if (document.hidden) request?.abort();
    else void tick();
  }
  document.addEventListener('visibilitychange',visibility);
  void tick();
  return () => {
    stopped = true;
    document.removeEventListener('visibilitychange',visibility);
    window.clearTimeout(timer);
    request?.abort();
  };
}
