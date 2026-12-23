/**
 * Your own markets. Every login trades its own copy of each practice share: the server calls yours TCS~K3F9A2X,
 * with its own order book, bots and dials, so a shock you set off in the Lab moves your TCS and nobody else's.
 * Real markets (NIFTY 50 and the others) are shared by everyone.
 *
 * On screen it is simply TCS. The renaming happens here, at the edge, in both directions: what goes out to the
 * server (paths, `symbol=` in a query, `symbol` in a body) and everything that comes back. No page has to know.
 */
export interface Mine { tag: string; symbols: string[] }

let tag = '';
let shares = new Set<string>(); // the practice shares you have a copy of: TCS, RELIANCE...
let ready: Promise<void> = Promise.resolve();
const listeners = new Set<() => void>();

export function learn(mine: Mine) {
  tag = mine.tag;
  shares = new Set(mine.symbols.map((s) => s.split('~')[0]));
  listeners.forEach((l) => l());
}

export function forget() {
  tag = '';
  shares = new Set();
  listeners.forEach((l) => l());
}

/** Every API call waits for this, so none can ask for the shared TCS before we know yours. */
export function opening(work: Promise<void>) {
  ready = work.catch(() => {}); // without your copies the shared markets still work: never block forever
  return ready;
}
export const whenReady = () => ready;
export const myTag = () => tag;
export const onChange = (l: () => void) => { listeners.add(l); return () => { listeners.delete(l); }; };

/** TCS → TCS~K3F9A2X for a practice share; anything else as it is. */
export function outward(symbol: string): string {
  return tag && shares.has(symbol) ? `${symbol}~${tag}` : symbol;
}

/** /api/sandbox/TCS/dials?symbol=TCS → both renamed. Other parts of the path never equal a share's name. */
export function outwardPath(path: string): string {
  if (!tag) return path;
  const [where, query] = path.split('?', 2);
  const parts = where.split('/').map(outward).join('/');
  if (query === undefined) return parts;
  const q = new URLSearchParams(query);
  const symbol = q.get('symbol');
  if (symbol) q.set('symbol', outward(symbol));
  return `${parts}?${q.toString()}`;
}

/** Renames the value of every `symbol` field, at any depth. */
export function outwardBody(body: unknown): unknown {
  if (!tag || body === null || typeof body !== 'object') return body;
  if (Array.isArray(body)) return body.map(outwardBody);
  return Object.fromEntries(Object.entries(body as Record<string, unknown>).map(([k, v]) =>
    [k, k === 'symbol' && typeof v === 'string' ? outward(v) : outwardBody(v)]));
}

/** TCS~K3F9A2X → TCS everywhere: in values, in keys (prices by symbol) and inside text an agent wrote. */
export function inward<T>(value: T): T {
  if (!tag) return value;
  const mark = `~${tag}`;
  const walk = (v: unknown): unknown => {
    if (typeof v === 'string') return v.includes(mark) ? v.split(mark).join('') : v;
    if (v === null || typeof v !== 'object') return v;
    if (Array.isArray(v)) return v.map(walk);
    return Object.fromEntries(Object.entries(v as Record<string, unknown>).map(([k, x]) => [walk(k) as string, walk(x)]));
  };
  return walk(value) as T;
}
