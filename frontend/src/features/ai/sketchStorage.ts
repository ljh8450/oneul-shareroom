export type Point = [number, number];
export type Area = { x: number; y: number; width: number; height: number };
export type Sketch = { strokes: Point[][]; photo: string; area: Area | null };
export const empty = (): Sketch => ({ strokes: [], photo: '', area: null });
const ttl = 30 * 86_400_000;

function accountSketchPrefix(accountId: string) {
  return 'shareroom.ink.' + accountId + '.';
}

export function sketchKey(accountId: string, memberId?: string, meetingId?: string): string {
  return accountSketchPrefix(accountId) + [memberId, meetingId].join('.');
}

export function clearAccountSketches(accountId: string): void {
  if (!accountId || accountId.includes('.')) return;
  const prefix = accountSketchPrefix(accountId);
  // Storage indexes change on removal. Snapshot only matching names, never the drawings.
  try {
    const storage = localStorage;
    const keys: string[] = [];
    for (let i = 0, length = storage.length; i < length; i++) {
      const key = storage.key(i);
      if (key?.startsWith(prefix)) keys.push(key);
    }
    for (const key of keys) {
      try { storage.removeItem(key); } catch { /* Continue with the other drafts. */ }
    }
  } catch { /* Blocked storage must not interrupt sign-out after confirmed account deletion. */ }
}

function normalized(n: unknown): n is number {
  return typeof n === 'number' && Number.isFinite(n) && n >= 0 && n <= 1;
}

function valid(sketch: Sketch) {
  return sketch && Array.isArray(sketch.strokes) &&
    sketch.strokes.every(stroke => Array.isArray(stroke) && stroke.every(p =>
      Array.isArray(p) && p.length === 2 && p.every(normalized))) &&
    typeof sketch.photo === 'string' && sketch.photo.length <= 4_000_000 && (sketch.photo === '' ||
      /^data:image\/(jpeg|png);base64,[a-zA-Z0-9+/]+=*$/.test(sketch.photo)) &&
    (sketch.area === null || (sketch.area &&
      [sketch.area.x, sketch.area.y, sketch.area.width, sketch.area.height].every(normalized) &&
      sketch.area.width > 0 && sketch.area.height > 0 &&
      sketch.area.x + sketch.area.width <= 1.000001 &&
      sketch.area.y + sketch.area.height <= 1.000001));
}

export function restoreSketch(key: string): Sketch {
  try {
    const raw = localStorage.getItem(key);
    if (raw === null) return empty();
    let saved;
    try { saved = JSON.parse(raw); } catch { saved = null; }
    const now = Date.now();
    if (saved && Number.isSafeInteger(saved.expires) && saved.expires > now &&
        saved.expires <= now + ttl && valid(saved.sketch)) return saved.sketch;
    // Never remove a newer drawing if a second tab replaced the stale value.
    if (localStorage.getItem(key) === raw) localStorage.removeItem(key);
  } catch { /* Storage may be blocked. */ }
  return empty();
}

export function persistSketch(key: string, sketch: Sketch): boolean {
  try {
    if (!sketch.photo && !sketch.strokes.length) localStorage.removeItem(key);
    else localStorage.setItem(key, JSON.stringify({ sketch, expires: Date.now() + ttl }));
    return true;
  } catch {
    // The current drawing stays usable. The prior saved copy may still exist.
    return false;
  }
}
