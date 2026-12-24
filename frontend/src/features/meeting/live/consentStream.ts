// One mounted viewer, membership and room. This carries invalidations, never a
// consent decision. Object identity also fences an earlier HTTP response.
export class ConsentStream {
  private state = {healthy:false, denied:false};
  private listeners = new Set<() => void>();
  private timer?: number;
  private last = 0;

  snapshot = () => this.state;
  subscribe = (notify: () => void) => {
    this.listeners.add(notify);
    return () => { this.listeners.delete(notify); };
  };

  private publish(healthy: boolean, denied = false) {
    this.state = {healthy, denied};
    this.listeners.forEach(notify => notify());
  }

  receive(data: unknown) {
    if (data !== 'check' && data !== 'alive') { this.lost(); return; }
    const now = Date.now();
    // A background tab can deliver a heartbeat before its overdue timeout.
    const gap = now-this.last >= 15_000 || now < this.last;
    this.last = now;
    window.clearTimeout(this.timer);
    this.timer = window.setTimeout(() => this.lost(), 15_000);
    if (data === 'check' || gap || !this.state.healthy) this.publish(true);
  }

  lost(denied = false) {
    window.clearTimeout(this.timer);
    this.timer = undefined;
    if (this.state.healthy || denied) this.publish(false, denied);
  }

  // On reconnect a legacy server may send no named consent events at all.
  reconnected() {
    if (!this.state.healthy && !this.state.denied) this.publish(false);
  }
}
