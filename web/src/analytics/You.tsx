import { useEffect, useMemo, useState } from 'react';
import { api, type LiveStrategy, type MyOptions, type Order, type PastBalance, type Trade, type Trigger } from '../api';
import { BarChart, Export, LineChart, Measures, ScatterChart, type Measure } from '../charts';
import { iso, rupees } from '../csv';
import type { Candle } from '../market';
import { inr, signed } from '../money';
import {
  drawdown, fit, mean, perYear, returns, roundTrips, scorecard, sharpe, sortino, stdev, sum, valueAtRisk,
} from '../quant';
import { clock, duration, num, pct, signedPct } from './format';
import { outward, whenReady } from '../personal';
import { Skills } from './Skills';

/** How far back to look. frames: moments of your balance; seconds: candle size used to price shares then. */
const WINDOWS = {
  hour: { label: 'Last hour', ms: 3_600_000, frames: 60, seconds: 60 },
  day: { label: 'Last 7 hours', ms: 7 * 3_600_000, frames: 84, seconds: 300 },
} as const;
type Window = keyof typeof WINDOWS;
const INDEX = 'NIFTY50';

interface Data {
  trades: Trade[]; orders: Order[]; triggers: Trigger[]; options: MyOptions | null; strategies: LiveStrategy[];
  balances: PastBalance[]; prices: Record<string, Candle[]>;
  /** 5-second candles of the markets you traded: the price when you decided */
  fine: Record<string, Candle[]>;
}

async function load(window: Window): Promise<Data> {
  const w = WINDOWS[window];
  const to = Date.now();
  const trades: Trade[] = [];
  let next: string | null = null;
  for (let page = 0; page < 5; page++) { // the newest 500 trades are plenty to grade a way of trading
    const p: { trades: Trade[]; next: string | null } = await api.history(undefined, next, 100);
    trades.push(...p.trades);
    next = p.next;
    if (!next) break;
  }
  const [orders, triggers, options, strategies, balances] = await Promise.all([
    api.orders(), api.triggers(), api.myOptions().catch(() => null), api.strategies().catch(() => []),
    api.pastBalances(to - w.ms, to, w.frames),
  ]);
  const symbols = new Set([INDEX, ...balances.flatMap((b) => b.shares.map((s) => s.asset))]);
  const limit = Math.ceil(w.ms / 1000 / w.seconds) + 2;
  const prices = Object.fromEntries(await Promise.all([...symbols].map(async (s) => {
    await whenReady(); // your copy of TCS must be known first: see personal.ts
    const r = await fetch(`/api/market/${outward(s)}/candles?seconds=${w.seconds}&limit=${limit}`).catch(() => null);
    return [s, r?.ok ? ((await r.json()) as Candle[]) : []] as const;
  })));
  const traded = [...new Set(trades.map((t) => t.symbol))];
  const fine = Object.fromEntries(await Promise.all(traded.map(async (s) => {
    await whenReady(); // your copy of TCS must be known first: see personal.ts
    const r = await fetch(`/api/market/${outward(s)}/candles?seconds=5&limit=1000`).catch(() => null);
    return [s, r?.ok ? ((await r.json()) as Candle[]) : []] as const;
  })));
  return { trades, orders, triggers, options, strategies, balances, prices, fine };
}

/** The last close at or before a moment: what a share was worth then. */
function priceAt(candles: Candle[], ms: number) {
  let price = candles[0]?.close ?? NaN;
  for (const c of candles) {
    if (c.time * 1000 > ms) break;
    price = c.close;
  }
  return price;
}

/** Everything you owned, minus what you owe, at each moment. In paise. */
function worth(balances: PastBalance[], prices: Record<string, Candle[]>) {
  return balances.map((b) => {
    const at = Date.parse(b.at);
    const cash = b.cashAvailable + b.cashHeld + b.cashMargin;
    const shares = sum(b.shares.map((s) => (s.available + s.held - s.borrowed) * (priceAt(prices[s.asset] ?? [], at) || 0)));
    return { at, value: cash + shares };
  });
}

/** The last price from a 5-second candle that had ended before a moment: what you saw when you decided. */
function seenAt(candles: Candle[], ms: number) {
  let price = NaN;
  for (const c of candles) {
    if ((c.time + 5) * 1000 > ms) break;
    price = c.close;
  }
  return price;
}

/**
 * Implementation shortfall (Perold, 1988): what you paid against the price when you decided, per order.
 * Positive = it cost you. Covers the last ~80 minutes, as far back as 5-second candles go.
 */
function shortfall(d: Data) {
  const byOrder = new Map<number, Trade[]>();
  for (const t of d.trades) byOrder.set(t.orderId, [...(byOrder.get(t.orderId) ?? []), t]);
  return [...byOrder.entries()].flatMap(([id, fills]) => {
    const order = d.orders.find((o) => o.id === id);
    if (!order) return [];
    const arrival = seenAt(d.fine[order.symbol] ?? [], Date.parse(order.createdAt));
    if (!Number.isFinite(arrival)) return [];
    const shares = sum(fills.map((f) => f.quantity));
    const average = sum(fills.map((f) => f.quantity * f.pricePaise)) / shares;
    const sign = order.side === 'BUY' ? 1 : -1;
    const cost = (sign * (average - arrival)) / arrival;
    return [{ id, symbol: order.symbol, side: order.side, type: order.type, at: Date.parse(order.createdAt), arrival, average, shares, cost, money: cost * arrival * shares }];
  }).sort((a, b) => a.at - b.at);
}

export function You() {
  const [window, setWindow] = useState<Window>('hour');
  const [data, setData] = useState<Data | null>(null);
  const [problem, setProblem] = useState('');

  useEffect(() => {
    let live = true;
    setProblem('');
    const run = () => load(window).then((d) => { if (live) { setData(d); setProblem(''); } }, (e: Error) => live && setProblem(e.message));
    void run();
    const again = setInterval(() => { if (!document.hidden) void run(); }, 30_000);
    return () => { live = false; clearInterval(again); };
  }, [window]);

  const view = useMemo(() => {
    if (!data) return null;
    const fills = data.trades.map((t) => ({ symbol: t.symbol, side: t.side, quantity: t.quantity, price: t.pricePaise, at: Date.parse(t.at) }));
    const trips = roundTrips(fills);
    const all = worth(data.balances, data.prices);
    const curve = all.slice(Math.max(0, all.findIndex((c) => c.value > 0))); // before your account existed, there is nothing to measure
    const values = curve.map((c) => c.value);
    const r = returns(values);
    const index = curve.map((c) => priceAt(data.prices[INDEX] ?? [], c.at));
    const yearly = perYear(WINDOWS[window].ms / 1000 / WINDOWS[window].frames);
    const ri = returns(index);
    const factor = r.length >= 10 && r.length === ri.length ? fit(ri, r) : null;
    return { trips, card: scorecard(trips), curve, values, r, ri, factor, index, yearly, dd: drawdown(values), orders: shortfall(data) };
  }, [data, window]);

  if (problem && !data) return <p className="error">Your numbers could not be loaded: {problem}</p>;
  if (!data || !view) return <p className="empty">Adding up your trades.</p>;

  const { trips, card, curve, values, r, index, yearly, dd } = view;
  const start = values[0];
  const change = values.length > 1 ? values.at(-1)! / start - 1 : NaN;
  const indexChange = index.length > 1 ? index.at(-1)! / index[0] - 1 : NaN;
  const risk = valueAtRisk(r);
  const bySymbol = [...new Set(trips.map((t) => t.symbol))].map((s) => ({ s, pnl: sum(trips.filter((t) => t.symbol === s).map((t) => t.pnl)) }));
  const lastTrips = trips.slice(-40);

  const measures: Measure[] = [
    { group: 'Results', name: 'Change in what you own', value: signedPct(change), means: `${WINDOWS[window].label.toLowerCase()}, cash and shares at that moment's prices.` },
    { group: 'Results', name: 'The index', value: signedPct(indexChange), means: 'NIFTY 50 over the same time. Beating it is the test: otherwise an index fund would have done better.' },
    { group: 'Results', name: 'Profit from finished trips', value: signed(card.pnl, inr), means: 'Shares bought and sold again, first in first out. Open positions are not counted.' },
    { group: 'Risk', name: 'Volatility per year', value: pct(stdev(r) * Math.sqrt(yearly), 1), means: 'How much your wealth swings, on a yearly scale. Shares swing about 20 to 30% a year.' },
    { group: 'Risk', name: 'Sharpe ratio', value: num(sharpe(r, yearly)), means: 'Return per unit of risk, per year. Above 1 is good, above 2 rare. Over one hour it is mostly luck.' },
    { group: 'Risk', name: 'Sortino ratio', value: num(sortino(r, yearly)), means: 'Like Sharpe, but only falls count as risk.' },
    { group: 'Risk', name: 'Deepest fall', value: pct(-dd.max), means: 'From your highest point to the lowest after it. The pain you had to sit through.' },
    { group: 'Risk', name: 'Value at risk, 95%', value: pct(risk.var), means: `In 19 of 20 periods of ${duration(WINDOWS[window].ms / 1000 / WINDOWS[window].frames)}, you lost less than this.` },
    { group: 'Risk', name: 'Expected shortfall', value: pct(risk.shortfall), means: 'The average loss in the worst 1 in 20. It sees how bad the tail is; value at risk does not.' },
    { group: 'Your trades', name: 'Round trips', value: `${card.trips}`, means: 'Shares bought and sold again, or sold short and bought back.' },
    { group: 'Your trades', name: 'Win rate', value: pct(card.winRate, 0), means: 'Trips that made money. Good traders often win less than half the time.' },
    { group: 'Your trades', name: 'Average win and loss', value: `${Number.isFinite(card.averageWin) ? `+${inr(card.averageWin)}` : 'no wins'}, ${Number.isFinite(card.averageLoss) ? `\u2212${inr(card.averageLoss)}` : 'no losses'}`, means: 'What matters with the win rate: winning 40% of the time works if wins are twice the losses.' },
    { group: 'Your trades', name: 'Profit factor', value: num(card.profitFactor), means: 'All wins over all losses. Above 1 makes money; above 1.5 is a strong way of trading.' },
    { group: 'Your trades', name: 'Expectancy', value: Number.isFinite(card.expectancy) ? signed(card.expectancy, inr) : 'not yet', means: 'What one more trip is worth on average, if you keep trading like this.' },
    { group: 'Your trades', name: 'Kelly fraction', value: pct(card.kelly, 0), means: 'The share of your money these odds deserve per bet. Below 0: this way of trading loses. Professionals bet half of it at most.' },
    { group: 'Your trades', name: 'Time in a trip', value: duration(card.averageHoldSeconds), means: 'On average, from buying to selling.' },
    { group: 'Your trades', name: 'Longest losing streak', value: `${card.longestLosing}`, means: 'Losses in a row. Plan for streaks twice this long.' },
  ];

  return (
    <div className="analytics-view">
      <Skills />

      <section className="panel">
        <div className="head">
          <h2>What you own, against the index</h2>
          <div className="switch" role="group" aria-label="Time">
            {(Object.keys(WINDOWS) as Window[]).map((w) => (
              <button key={w} aria-pressed={w === window} onClick={() => setWindow(w)}>{WINDOWS[w].label}</button>
            ))}
          </div>
        </div>
        <p>Both start at 100. Above the dashed line, you did better than buying the index and waiting.</p>
        <LineChart label="Your wealth and the index" empty="Your wealth is measured once a minute. Trade for a few minutes and its line appears here." x={curve.map((c) => c.at)} xFormat={clock} format={(v) => v.toFixed(2)}
          series={[
            { name: 'You', tone: 'yours', values: values.map((v) => (v / start) * 100) },
            { name: 'NIFTY 50', tone: 'grey', dash: true, values: index.map((v) => (v / index[0]) * 100) },
          ]} />
        <h3>How far below your best</h3>
        <LineChart label="Drawdown" height={120} empty="The deepest fall from your best appears with the line above."  x={curve.map((c) => c.at)} xFormat={clock} format={(v) => pct(v, 1)} zero
          series={[{ name: 'Below your best', tone: 'down', area: true, values: dd.under }]} />
        <Export name="wealth" rows={() => [['time', 'worth_rupees', 'index', 'drawdown'], ...curve.map((c, i) => [iso(c.at), rupees(c.value), index[i], dd.under[i]])]} />
      </section>

      <div className="pair">
        <section className="panel">
          <h2>Your last trips <span>{lastTrips.length ? `${lastTrips.length} newest` : ''}</span></h2>
          {lastTrips.length ? (
            <BarChart label="Profit per trip" signed values={lastTrips.map((t) => t.pnl)} format={(v) => signed(v, inr)}
              labels={lastTrips.map((t) => `${t.symbol} ${t.direction === 'LONG' ? 'bought' : 'short'} ${t.quantity} at ${inr(t.openPrice)}, ${clock(t.closedAt)}`)}
              ends={['older', 'newest']} />
          ) : <p className="empty">Buy some shares and sell them again: every trip appears here.</p>}
        </section>
        <section className="panel">
          <h2>Profit by market</h2>
          {bySymbol.length ? (
            <BarChart label="Profit by market" signed values={bySymbol.map((b) => b.pnl)} labels={bySymbol.map((b) => b.s)} format={(v) => signed(v, inr)}
              ends={[bySymbol[0].s, bySymbol.at(-1)!.s]} />
          ) : <p className="empty">Nothing finished yet.</p>}
        </section>
      </div>

      <div className="pair">
        <section className="panel">
          <div className="head">
            <h2>Your execution</h2>
            <Export name="shortfall" rows={() => [['time', 'symbol', 'side', 'type', 'shares', 'seen_rupees', 'paid_rupees', 'cost_bp', 'cost_rupees'],
              ...view.orders.map((o) => [iso(o.at), o.symbol, o.side, o.type, o.shares, rupees(o.arrival), rupees(o.average), o.cost * 1e4, rupees(o.money)])]} />
          </div>
          <p>Implementation shortfall: the price you saw when you decided, against what you really paid. Market orders pay the spread and impact; limit orders can even earn.</p>
          {view.orders.length ? (
            <>
              <BarChart label="Shortfall per order" signed values={view.orders.slice(-30).map((o) => -o.cost * 1e4)} format={(v) => (v >= 0 ? `${num(v, 1)} bp earned` : `${num(-v, 1)} bp cost`)}
                labels={view.orders.slice(-30).map((o) => `${o.side === 'BUY' ? 'Bought' : 'Sold'} ${o.shares} ${o.symbol}, ${o.type === 'MARKET' ? 'at market' : 'at a price'}, ${clock(o.at)}`)} ends={['older', 'newest']} />
              <p className="note">
                {(['MARKET', 'LIMIT'] as const).map((type) => {
                  const list = view.orders.filter((o) => o.type === type);
                  return list.length ? `${type === 'MARKET' ? 'Market orders' : 'Orders at a price'} cost ${num(mean(list.map((o) => o.cost)) * 1e4, 1)} bp on average (${list.length}). ` : '';
                })}
                Above the line is good: you did better than the price you saw.
              </p>
            </>
          ) : <p className="empty">Your orders of the last hour or so appear here, measured against the price when you sent them.</p>}
        </section>
        <section className="panel">
          <h2>Skill or luck</h2>
          <p>Your returns against the index's, period by period. The slope is your beta, the market risk you carry. What is left, alpha, is your skill, if it is far enough from zero to not be chance.</p>
          {view.factor ? (
            <>
              <ScatterChart label="Your returns against the index" xName="index" yName="you" xFormat={(v) => pct(v, 2)} yFormat={(v) => pct(v, 2)}
                dots={view.ri.map((x, i) => ({ x, y: view.r[i], tone: 'ink' as const }))}
                line={{ a: view.factor.intercept, b: view.factor.slope, name: 'Best straight line' }} height={200} />
              <table>
                <tbody>
                  <tr><th scope="row">Beta</th><td>{num(view.factor.slope)}</td><td>95% between {num(view.factor.slopeCi[0])} and {num(view.factor.slopeCi[1])}</td></tr>
                  <tr><th scope="row">Alpha per day</th><td>{pct(view.factor.intercept * (yearly / 252), 2)}</td><td>95% between {pct(view.factor.interceptCi[0] * (yearly / 252), 2)} and {pct(view.factor.interceptCi[1] * (yearly / 252), 2)}</td></tr>
                  <tr><th scope="row">t of alpha</th><td>{num(view.factor.tIntercept)}</td><td>{Math.abs(view.factor.tIntercept) >= 2 ? 'Beyond 2: unlikely to be luck.' : 'Below 2: cannot be told from luck yet.'}</td></tr>
                  <tr><th scope="row">R squared</th><td>{pct(view.factor.r2, 0)}</td><td>How much of your ups and downs the index explains.</td></tr>
                </tbody>
              </table>
            </>
          ) : <p className="empty">Needs at least 10 moments of your wealth: trade for about ten minutes.</p>}
        </section>
      </div>

      <section className="panel">
        <h2>Your numbers</h2>
        <Measures name="your-numbers" items={measures} />
      </section>

      <section className="panel">
        <div className="head">
          <h2>Every trip <span>{trips.length}</span></h2>
          <Export name="trips" rows={() => [['symbol', 'direction', 'quantity', 'opened', 'open_rupees', 'closed', 'close_rupees', 'pnl_rupees', 'gain'],
            ...trips.map((t) => [t.symbol, t.direction, t.quantity, iso(t.openedAt), rupees(t.openPrice), iso(t.closedAt), rupees(t.closePrice), rupees(t.pnl), t.gain])]} />
        </div>
        {trips.length ? (
          <div className="scroll">
            <table>
              <thead><tr><th>Market</th><th>Shares</th><th>In</th><th>Out</th><th>Held</th><th>Profit</th></tr></thead>
              <tbody>
                {[...trips].reverse().slice(0, 12).map((t, i) => (
                  <tr key={i}>
                    <th scope="row">{t.symbol} {t.direction === 'SHORT' && <small>short</small>}</th>
                    <td>{t.quantity}</td><td>{inr(t.openPrice)}</td><td>{inr(t.closePrice)}</td>
                    <td>{duration((t.closedAt - t.openedAt) / 1000)}</td>
                    <td>{signed(t.pnl, inr)} <small>{signedPct(t.gain)}</small></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : <p className="empty">No finished trips yet.</p>}
        {trips.length > 12 && <p className="note">The 12 newest. Download all {trips.length} with the button.</p>}
        <p className="note">Average trip return {pct(mean(trips.map((t) => t.gain)))}, from your newest {data.trades.length} trades.</p>
      </section>
    </div>
  );
}
