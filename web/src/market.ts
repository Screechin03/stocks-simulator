import { useSyncExternalStore } from 'react';
import { inward, myTag, onChange, outward, whenReady } from './personal';

export interface Candle { time: number; open: number; high: number; low: number; close: number; volume: number }
export interface Level { price: number; quantity: number }
/** Since midnight in India. turnover / volume = the average price everybody paid (VWAP). bought = shares a buyer was in a hurry for. */
export interface DayStats { previousClose: number; open: number; high: number; low: number; volume: number; turnover: number; bought: number }
export interface Print { price: number; quantity: number; aggressor: 'BUY' | 'SELL' }
/** A trade as it arrived here. */
export interface TapeLine extends Print { id: number; at: number }
export interface Quote { symbol: string; day: DayStats | null; last: number; candle: Candle | null; bids: Level[]; asks: Level[]; trades: Print[] }
export interface MarketState {
  online: boolean; quotes: Record<string, Quote>; candles: Record<string, Candle[]>;
  tape: Record<string, TapeLine[]>;
  /** closing prices of the last half hour, for the small charts */
  trails: Record<string, number[]>;
}

const HISTORY = 1000; // 5-second candles, ~80 minutes
const TAPE = 30;
const TRAIL = 30;     // minutes

/**
 * Live market data, kept outside React: the 3D scene reads it every frame, components subscribe to changes.
 * The stream only sends the latest state, so after a disconnect we simply reconnect and carry on.
 */
class Market {
  state: MarketState = { online: false, quotes: {}, candles: {}, tape: {}, trails: {} };
  private printed = 0;
  private listeners = new Set<() => void>();
  private socket: WebSocket | null = null;
  private retry = 500;
  private timer = 0;

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    if (this.listeners.size === 1) this.connect();
    return () => {
      this.listeners.delete(listener);
      if (this.listeners.size === 0) this.disconnect();
    };
  };
  get = () => this.state;

  private tag = ''; // the tag the open stream was asked for

  /** Your markets became known, or you left: a stream asked with another tag must be asked again. */
  constructor() {
    onChange(() => { // lives as long as the page: this store is never thrown away
      if (!this.socket || this.tag === myTag()) return;
      this.disconnect();
      this.set({ quotes: {}, candles: {}, tape: {}, trails: {} }); // the old ones were another view of the market
      this.connect();
    });
  }

  async loadHistory(symbol: string) {
    await whenReady(); // until we know your copy of TCS, "TCS" would fetch the shared one
    const response = await fetch(`/api/market/${outward(symbol)}/candles?seconds=5&limit=${HISTORY}`).catch(() => null);
    if (!response || (!response.ok && response.status !== 404)) return;
    // 404 = it has never traded. An empty list, so that its first trades from the stream have somewhere to go.
    const candles = response.ok ? ((await response.json()) as Candle[]) : this.state.candles[symbol] ?? [];
    this.set({ candles: { ...this.state.candles, [symbol]: candles } });
  }

  async loadTrail(symbol: string) {
    await whenReady();
    const response = await fetch(`/api/market/${outward(symbol)}/candles?seconds=60&limit=${TRAIL}`).catch(() => null);
    if (!response?.ok) return;
    const candles = (await response.json()) as Candle[];
    this.set({ trails: { ...this.state.trails, [symbol]: candles.map((c) => c.close) } });
  }

  private connect() {
    const pending = window.setTimeout(() => {}, 0);
    this.timer = pending;
    void whenReady().then(() => {
      if (this.timer === pending && this.listeners.size > 0) this.open(); // not if it was closed or restarted meanwhile
    });
  }

  private open() {
    // ?mine: the stream sends the shared markets plus your own copies, not every trader's (see personal.ts)
    this.tag = myTag();
    const mine = this.tag ? `?mine=${this.tag}` : '';
    const socket = new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws/market${mine}`);
    this.socket = socket;
    socket.onopen = () => {
      this.retry = 500;
      this.set({ online: true });
      Object.keys(this.state.candles).forEach((s) => void this.loadHistory(s)); // fill the gap we slept through
    };
    socket.onmessage = (e) => this.apply(inward((JSON.parse(e.data) as { quotes: Quote[] }).quotes));
    socket.onclose = () => {
      if (this.socket !== socket) return;
      this.set({ online: false });
      // Random delay: after an outage, thousands of browsers must not all come back in the same millisecond.
      this.timer = window.setTimeout(() => this.connect(), this.retry * (0.5 + Math.random()));
      this.retry = Math.min(this.retry * 2, 8000);
    };
  }

  private disconnect() {
    clearTimeout(this.timer);
    this.timer = 0; // also cancels a connect still waiting for your markets
    const socket = this.socket;
    this.socket = null;
    socket?.close();
  }

  private apply(changes: Quote[]) {
    const quotes = { ...this.state.quotes };
    const candles = { ...this.state.candles };
    const tape = { ...this.state.tape };
    for (const q of changes) {
      quotes[q.symbol] = q;
      if (q.trades.length) {
        const fresh = q.trades.map((t) => ({ ...t, id: ++this.printed, at: Date.now() })).reverse();
        tape[q.symbol] = [...fresh, ...(tape[q.symbol] ?? [])].slice(0, TAPE);
      }
      const list = candles[q.symbol];
      if (!list || !q.candle) continue;
      const last = list.at(-1);
      if (!last || q.candle.time > last.time) candles[q.symbol] = [...list.slice(-HISTORY), q.candle];
      else if (q.candle.time === last.time) candles[q.symbol] = [...list.slice(0, -1), q.candle];
    }
    this.set({ quotes, candles, tape });
  }

  private set(change: Partial<MarketState>) {
    this.state = { ...this.state, ...change };
    this.listeners.forEach((l) => l());
  }
}

export const market = new Market();
export const useMarket = () => useSyncExternalStore(market.subscribe, market.get);

export function aggregate(candles: Candle[], seconds: number): Candle[] {
  if (seconds === 5) return candles;
  const out: Candle[] = [];
  for (const c of candles) {
    const time = Math.floor(c.time / seconds) * seconds;
    const last = out.at(-1);
    if (last?.time === time) {
      last.high = Math.max(last.high, c.high);
      last.low = Math.min(last.low, c.low);
      last.close = c.close;
      last.volume += c.volume;
    } else out.push({ ...c, time });
  }
  return out;
}

/** What the day's change is measured against: yesterday's last price, or the first one of today if there is no yesterday. */
export const base = (quote: Quote | undefined, realPreviousClose?: number) =>
  realPreviousClose || quote?.day?.previousClose || quote?.day?.open || 0;

/** The average closing price of each bar and the ones before it, `length` in total. null where there are too few. */
export function movingAverage(candles: Candle[], length: number): (number | null)[] {
  let sum = 0;
  return candles.map((c, i) => {
    sum += c.close - (i >= length ? candles[i - length].close : 0);
    return i >= length - 1 ? sum / length : null;
  });
}
