import { inward, outwardBody, outwardPath, whenReady, type Mine } from './personal';

/** source: the real index or share it follows. null = a practice share; you trade your own copy of it (personal.ts). */
export interface Instrument { symbol: string; name: string | null; source: string | null; lower: number; upper: number; tickSize: number }
export interface Position { symbol: string; available: number; held: number; cost: number }
/** NORMAL = your own shares. SHORT = borrowed and sold. COVER = bought back to return borrowed ones. */
export type Purpose = 'NORMAL' | 'SHORT' | 'COVER';
/** purpose is missing in trades from the history service: the engine never knew it. */
export interface Trade { tradeId: string; orderId: number; symbol: string; side: 'BUY' | 'SELL'; purpose?: Purpose; quantity: number; pricePaise: number; at: string }
/**
 * Borrowed shares that were sold. In paise: proceeds = what the sale brought in, collateral = that plus the deposit,
 * locked until the shares are back. At limitPaise the exchange buys them back. closing = of them, being bought back now.
 */
export interface Short { symbol: string; quantity: number; closing: number; proceeds: number; collateral: number; limitPaise: number }
/** cashMargin: the security for borrowed shares, still yours. */
export interface Portfolio {
  trader: string; cashAvailable: number; cashHeld: number; cashMargin: number; realisedPnl: number;
  positions: Position[]; shorts: Short[]; recentFills: Trade[];
}
export interface Order {
  id: number; symbol: string; side: 'BUY' | 'SELL'; purpose: Purpose; type: 'LIMIT' | 'MARKET'; price: number | null; quantity: number;
  filledQuantity: number; status: 'PENDING_NEW' | 'OPEN' | 'PARTIALLY_FILLED' | 'FILLED' | 'CANCELLED' | 'EXPIRED' | 'REJECTED';
  rejectReason: string | null; createdAt: string;
}
/** Prices in rupees. One of the two may be missing. */
export interface Trigger {
  id: number; symbol: string; side: 'BUY' | 'SELL'; purpose: Purpose; quantity: number; lower: number | null; upper: number | null;
  /** set by the exchange to buy back borrowed shares in time: nobody can change or cancel it */
  forced: boolean;
  status: 'WAITING' | 'FIRED' | 'DONE' | 'FAILED' | 'CANCELLED'; firedPrice: number | null; orderId: number | null;
  reason: string | null; updatedAt: string;
}
export interface NewTrigger { symbol: string; side: string; purpose?: Purpose; quantity: number; lower?: string; upper?: string }
/** A real market we follow. REPLAY = it is closed and its last session runs again. `at` is the moment the price is from. */
export interface Listing { symbol: string; name: string; state: 'LIVE' | 'REPLAY' | 'LATE'; price: number; previousClose: number; at: string }
export type Stage = 'RESERVE' | 'SAVE' | 'LINE_UP' | 'TRAVEL' | 'MATCH' | 'RETURN' | 'TOTAL';
/** Times in microseconds, of the last minute. */
export interface StageTimes { stage: Stage; count: number; p50: number; p99: number }
export interface SpeedReport { stages: StageTimes[]; ordersPerSecond: number[]; tradesPerSecond: number[] }
export type Rule = { type: 'CROSSOVER'; fast: number; slow: number } | { type: 'DIP'; average: number; percent: number } | { type: 'BREAKOUT'; high: number; low: number };
export type Period = 'FIVE_YEARS' | 'ONE_YEAR' | 'ONE_MONTH';
/** Amounts in paise, times in seconds since 1970, gains as fractions. */
export interface Round { boughtAt: number; buyPrice: number; shares: number; soldAt: number | null; sellPrice: number | null; gain: number | null }
export interface Part { from: number; to: number; gain: number; heldGain: number }
export interface Course { time: number[]; price: number[]; worth: number[]; held: number[] }
export interface Backtest { course: Course; rounds: Round[]; gain: number; heldGain: number; worst: number; costsPaise: number; parts: Part[] }
/** gains[x][y]. null where the two numbers make no sense together. */
export interface Landscape { xs: number[]; ys: number[]; gains: (number | null)[][]; held: number }
export interface LiveStrategy {
  id: number; symbol: string; rule: Rule; seconds: number; budgetPaise: number; cashPaise: number; quantity: number;
  status: 'RUNNING' | 'STOPPED' | 'FAILED'; reason: string | null; createdAt: string;
  decisions: { requestId: string; side: 'BUY' | 'SELL'; quantity: number; filled: number | null; value: number | null; at: string }[];
}
/** Column i of every picture is the price `first + i * step`, in paise. */
export interface Layout { first: number; step: number; columns: number }
/** The order book at one moment. sizes: shares waiting per column, + to buy and - to sell. mine: your orders, same signs. */
export interface BookFrame { at: string; bid: number | null; ask: number | null; sizes: number[]; mine: { price: number; quantity: number }[] }
export interface Film { symbol: string; since: string; layout: Layout; frames: BookFrame[] }
/** One order and what it did. side null = a cancellation. price 0 = at any price. */
export interface PastStep {
  offset: number; at: string; orderId: number; side: 'BUY' | 'SELL' | null; price: number; quantity: number;
  result: 'OPEN' | 'PARTIALLY_FILLED' | 'FILLED' | 'CANCELLED' | 'EXPIRED' | 'REJECTED';
  deals: { price: number; quantity: number }[]; after: BookFrame;
}
/** What you owned at one moment. borrowed: shares you owe, as a positive number. cashMargin: the security for them. */
export interface PastBalance {
  at: string; cashAvailable: number; cashHeld: number; cashMargin: number;
  shares: { asset: string; available: number; held: number; borrowed: number }[];
}
/** Options. Amounts in paise per unit; one unit pays ₹1 for every point of the index beyond its level. */
export interface Greeks { delta: number; gamma: number; thetaPerDay: number; vegaPerPoint: number }
export interface Quote { contract: string; bid: number; ask: number; mid: number; vol: number; greeks: Greeks }
/** calls[e][k]: ends at expiries[e], level strikes[k]. synthetic: priced by a model, not by a real options market. */
export interface OptionBoard {
  underlying: string; spotPaise: number; rate: number; closesBeforeSeconds: number; synthetic: boolean;
  expiries: { at: string; cycle: 'HOURLY' | 'WEEKLY' | 'MONTHLY' }[]; strikes: number[]; calls: Quote[][]; puts: Quote[][];
}
/** PENDING: the ledger hasn't confirmed yet, the exchange keeps asking. */
export interface Deal {
  id: number; requestId: string; contract: string; expiresAt: string; side: 'BUY' | 'SELL'; quantity: number; pricePaise: number;
  spotPaise: number; status: 'PENDING' | 'DONE' | 'REFUSED'; reason: string | null; createdAt: string;
}
/** valuePaise: at the dealer's buying price now, or the payout; null when unknown. CLOSED: the last minute before the end. */
export interface OptionPosition {
  contract: string; quantity: number; costPaise: number; expiry: string; state: 'OPEN' | 'CLOSED' | 'EXPIRED' | 'PAID';
  valuePaise: number | null; settlePaise: number | null;
}
export interface MyOptions { positions: OptionPosition[]; deals: Deal[] }
/** values[t][p]: one unit at prices[p] at times[t]. The last time is the end. */
export interface Scenarios { contract: string; spotPaise: number; prices: number[]; times: string[]; values: number[][] }
/** How one of our own markets behaves. 1 = as it was made; trend in percent per minute. */
export interface Dials { volatility: number; trendPerMinute: number; liquidity: number; spread: number; activity: number }
export interface MarketSettings { symbol: string; target: number; follows: boolean; dials: Dials }
/** rate per year (0.065 = 6.5%), fear as a multiple of the usual volatility */
export interface Economy { rate: number; fear: number }
export type RunStage = 'THINKING' | 'AWAITING_APPROVAL' | 'RUNNING' | 'DEBRIEFING' | 'DONE' | 'FAILED' | 'CANCELLED' | 'REJECTED';
/** who: the agent that said it (researcher, skeptic, planner, risk), or null for the code around them */
export interface AgentEvent { n: number; at: string; who: string | null; type: 'thought' | 'tool' | 'result' | 'trial' | 'step' | 'note'; text: string; data: unknown }
export interface Trial { n: number; rule: string; type: string; first: number; second: number; gain: number; held: number; worst: number; trips: number; by: 'researcher' | 'skeptic' }
export interface Review { round: number; rule: string; why: string; accepted: boolean; objections: string[]; answered: boolean }
export interface Slice { from: number; to: number; gain: number; held: number; worst: number; trips: number }
export interface Finding {
  symbol: string; period: string; goal: string; trials: Trial[]; chosen: Trial; why: string; agentChose: boolean;
  seen: Slice; unseen: Slice; heldUp: boolean; verdict: string; curve: { time: number[]; worth: number[]; held: number[]; split: number };
  reviews: Review[];
}
export interface PlanStep {
  second: number; action: 'DIALS' | 'SHOCK' | 'ECONOMY'; symbol: string | null; volatility: number | null; trendPerMinute: number | null;
  liquidity: number | null; spread: number | null; activity: number | null; percent: number | null; rate: number | null; fear: number | null; says: string;
}
export interface Plan { title: string; steps: PlanStep[]; expectation: string }
export interface Measured { step: number; symbol: string; before: number; after: number; change: number; says: string }
export interface RiskReview { round: number; title: string; approved: boolean; concerns: string[]; answered: boolean }
export interface Directed {
  brief: string; plan: Plan | null; startedAt: number | null; prices: Record<string, [number, number][]>; measured: Measured[]; debrief: string | null;
  reviews: RiskReview[];
}
export interface AgentRun<R = unknown> {
  id: string; kind: 'RESEARCH' | 'DIRECTOR' | 'EVAL' | 'COACH'; stage: RunStage; created: string; tokens: number; eventCount: number;
  events: AgentEvent[]; result: R | null; error: string | null;
}
export interface Session { accessToken: string; username: string; expiresAt: string }

export const isActive = (o: Order) => o.status === 'PENDING_NEW' || o.status === 'OPEN' || o.status === 'PARTIALLY_FILLED';

/** sessionStorage: gone when the tab closes. Any script on the page could read it, so this app loads no third-party ones. */
const KEY = 'tilt.session';
export const session = {
  load(): Session | null {
    const raw = sessionStorage.getItem(KEY);
    const s = raw ? (JSON.parse(raw) as Session) : null;
    return s && new Date(s.expiresAt) > new Date() ? s : null;
  },
  save: (s: Session) => sessionStorage.setItem(KEY, JSON.stringify(s)),
  clear: () => sessionStorage.removeItem(KEY),
};

/** body: the whole problem, for answers that carry more than words (a new price, say) */
export class ApiError extends Error {
  constructor(readonly status: number, message: string, readonly body: Record<string, unknown> | null = null) {
    super(message);
  }
}

/** What finishes a skill, checked by the server. percent: SMALL_LOSSES only. */
export interface SkillGoal { kind: string; count: number; symbol: string | null; percent: number | null }
/** page: where to do it, as in the address (#trade), or null */
export interface SkillStep { text: string; page: string | null }
/**
 * suggested: written by the coach for you; it counts only what you did after createdAt. reason: why it was suggested.
 * doneAt: when the server first saw it done; a done skill stays done. progress: e.g. "2 of 3 limit orders".
 */
export interface Skill {
  id: string; suggested: boolean; name: string; teaches: string; reason: string | null; steps: SkillStep[]; goal: SkillGoal;
  createdAt: string | null; doneAt: string | null; have: number; need: number; progress: string;
}
export interface SkillProfile { skills: Skill[]; done: number; total: number; coachReady: boolean; openSuggested: number; maxOpen: number }

/** Set by App: what to do when the server says our token is no longer valid. */
export const onExpired = { run: () => {} };

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  if (path.startsWith('/api/') && path !== MINE) await whenReady();
  path = outwardPath(path); // your copy of TCS is TCS~K3F9A2X to the server: see personal.ts
  body = outwardBody(body);
  const token = session.load()?.accessToken;
  let response: Response;
  try {
    response = await fetch(path, {
      method,
      headers: {
        ...(body ? { 'Content-Type': 'application/json' } : {}),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new ApiError(0, 'Can\u2019t reach the exchange. Is it running?');
  }
  if (response.ok) {
    const text = await response.text();
    return inward(text ? JSON.parse(text) : undefined) as T;
  }
  if (response.status === 401 && !path.startsWith('/auth/')) onExpired.run();
  // Every service answers errors as RFC 9457 problem details, so `detail` is written for people.
  const problem = inward(await response.json().catch(() => null));
  throw new ApiError(response.status, problem?.detail ?? 'The exchange didn\u2019t answer. Try again in a moment.', problem);
}

/** Numbers here are moments in milliseconds; the services speak ISO 8601. */
const time = (q: Record<string, string | number>) =>
  new URLSearchParams(Object.entries(q).map(([k, v]) => [k, typeof v === 'number' ? new Date(v).toISOString() : v]));

const MINE = '/api/sandbox/mine';

export const api = {
  /** Opens your own markets, or keeps them open: they stop after 30 minutes without a sign of you. */
  mine: () => call<Mine>('POST', MINE),
  register: (username: string, password: string) => call<Session>('POST', '/auth/register', { username, password }),
  login: (username: string, password: string) => call<Session>('POST', '/auth/login', { username, password }),
  instruments: () => call<Instrument[]>('GET', '/api/instruments'),
  welcome: () => call<Portfolio>('POST', '/api/me/welcome'),
  portfolio: () => call<Portfolio>('GET', '/api/me/portfolio'),
  orders: () => call<Order[]>('GET', '/api/orders'),
  place: (o: { symbol: string; side: string; purpose?: Purpose; type: string; quantity: number; price?: string }) => call<Order>('POST', '/api/orders', o),
  cancel: (id: number) => call<Order>('DELETE', `/api/orders/${id}`),
  triggers: () => call<Trigger[]>('GET', '/api/triggers'),
  addTrigger: (t: NewTrigger) => call<Trigger>('POST', '/api/triggers', t),
  changeTrigger: (id: number, t: { quantity: number; lower: number | null; upper: number | null }) => call<Trigger>('PUT', `/api/triggers/${id}`, t),
  cancelTrigger: (id: number) => call<void>('DELETE', `/api/triggers/${id}`),
  listings: () => call<Listing[]>('GET', '/api/listings'),
  follow: (link: string) => call<Listing>('POST', '/api/listings', { link }),
  /** One page, newest first. `before` is the `next` of the previous page. */
  history: (symbol?: string, before?: string | null, limit = 20) =>
    call<{ trades: Trade[]; next: string | null }>('GET', `/api/history/trades?${new URLSearchParams({ ...(symbol ? { symbol } : {}), ...(before ? { before } : {}), limit: `${limit}` })}`),
  speed: () => call<SpeedReport>('GET', '/api/speed'),
  backtest: (q: { symbol: string; period: Period; rule: Rule; budgetPaise: number }) => call<Backtest>('POST', '/api/backtests', q),
  landscape: (q: { symbol: string; period: Period; rule: Rule['type']; budgetPaise: number }) => call<Landscape>('POST', '/api/backtests/landscape', q),
  strategies: () => call<LiveStrategy[]>('GET', '/api/strategies'),
  startStrategy: (q: { symbol: string; rule: Rule; seconds: number; budgetPaise: number }) => call<LiveStrategy>('POST', '/api/strategies', q),
  stopStrategy: (id: number) => call<void>('DELETE', `/api/strategies/${id}`),
  ordersBetween: (symbol: string, from: number, to: number) => call<Order[]>('GET', `/api/orders?${time({ symbol, from, to })}`),
  film: (symbol: string, from: number, to: number, frames: number, mine: number[]) =>
    call<Film>('GET', `/api/past/${symbol}/film?${time({ from, to, frames: `${frames}`, mine: mine.join() })}`),
  steps: (symbol: string, at: number, layout: Layout, mine: number[]) =>
    call<PastStep[]>('GET', `/api/past/${symbol}/steps?${time({ at, first: `${layout.first}`, step: `${layout.step}`, columns: `${layout.columns}`, mine: mine.join() })}`),
  pastBalances: (from: number, to: number, frames: number) => call<PastBalance[]>('GET', `/api/me/past?${time({ from, to, frames: `${frames}` })}`),
  optionBoard: (underlying = 'NIFTY50') => call<OptionBoard>('GET', `/api/options/board?underlying=${underlying}`),
  optionScenarios: (contract: string) => call<Scenarios>('GET', `/api/options/scenarios?contract=${encodeURIComponent(contract)}`),
  myOptions: () => call<MyOptions>('GET', '/api/options/mine'),
  /** Safe to send again with the same requestId: the answer is the same deal. */
  deal: (d: { requestId: string; contract: string; side: 'BUY' | 'SELL'; quantity: number; seenPaise: number }) => call<Deal>('POST', '/api/options/deals', d),
  push: (symbol: string, price: number) => call<{ price: number }>('POST', `/api/sandbox/${symbol}`, { price }),
  dials: (symbol: string) => call<MarketSettings>('GET', `/api/sandbox/${symbol}/dials`),
  setDials: (symbol: string, d: Dials) => call<MarketSettings>('PUT', `/api/sandbox/${symbol}/dials`, d),
  shock: (symbol: string, percent: number) => call<MarketSettings>('POST', `/api/sandbox/${symbol}/shock`, { percent }),
  economy: () => call<Economy>('GET', '/api/options/economy'),
  setEconomy: (e: Economy) => call<Economy>('PUT', '/api/options/economy', e),
  agentStatus: () => call<{ ready: boolean; model: string; memory: boolean }>('GET', '/api/agents/status'),
  /** Reading the profile also checks it against what you did: the server marks what is newly done. */
  skills: () => call<SkillProfile>('GET', '/api/agents/skills'),
  suggestSkills: () => call<AgentRun<{ added: Skill[] }>>('POST', '/api/agents/skills/suggestions'),
  dropSkill: (id: string) => call<void>('DELETE', `/api/agents/skills/${encodeURIComponent(id)}`),
  research: (r: { symbol: string; period: string; goal: string; tries: number }) => call<AgentRun<Finding>>('POST', '/api/agents/research', r),
  direct: (brief: string) => call<AgentRun<Directed>>('POST', '/api/agents/director', { brief }),
  agentRun: <R,>(id: string, after: number) => call<AgentRun<R>>('GET', `/api/agents/runs/${id}?after=${after}`),
  approve: (id: string) => call<AgentRun<Directed>>('POST', `/api/agents/runs/${id}/approve`),
  reject: (id: string) => call<AgentRun<Directed>>('POST', `/api/agents/runs/${id}/reject`),
  cancelRun: (id: string) => call<AgentRun>('POST', `/api/agents/runs/${id}/cancel`),
};
