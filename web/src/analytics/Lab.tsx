import { useEffect, useMemo, useState, type CSSProperties } from 'react';
import { api, type Dials, type Economy, type Instrument, type OptionBoard } from '../api';
import { BarChart, Export, LineChart } from '../charts';
import { iso } from '../csv';
import { inr } from '../money';
import { mean, perYear, returns, stdev } from '../quant';
import { bps, clockSeconds, num, pct } from './format';
import { readJournal, write } from './journal';
import { useSamples } from './record';
import { notify } from '../notify';
import { useMarket } from '../market';

const NORMAL: Dials = { volatility: 1, trendPerMinute: 0, liquidity: 1, spread: 1, activity: 1 };
const CALM: Economy = { rate: 0.065, fear: 1 };

interface Dial { key: keyof Dials; name: string; min: number; max: number; step: number; show: (v: number) => string; means: string }
const DIALS: Dial[] = [
  { key: 'volatility', name: 'Uncertainty', min: 0.2, max: 5, step: 0.1, show: (v) => `${num(v, 1)} times`, means: 'How far the fair price wanders by itself: news, rumours, nerves.' },
  { key: 'trendPerMinute', name: 'Trend', min: -2, max: 2, step: 0.1, show: (v) => `${v > 0 ? '+' : ''}${num(v, 1)}% a minute`, means: 'A growing or shrinking economy, sped up a lot.' },
  { key: 'liquidity', name: 'Liquidity', min: 0.2, max: 5, step: 0.1, show: (v) => `${num(v, 1)} times`, means: 'How many shares the market maker shows at each price.' },
  { key: 'spread', name: 'Spread', min: 1, max: 10, step: 0.5, show: (v) => `${num(v, 1)} times`, means: 'How far apart its prices are. Market makers widen them when they are afraid.' },
  { key: 'activity', name: 'Crowd', min: 0, max: 5, step: 0.1, show: (v) => `${num(v, 1)} times`, means: 'How often other traders arrive. 0: only you and the market maker.' },
];

const EXPERIMENTS = [
  { title: 'Thin market', set: { ...NORMAL, liquidity: 0.3 }, watch: 'Depth falls and the same crowd now moves the price further: Kyle\'s lambda grows.' },
  { title: 'Panic', set: { ...NORMAL, volatility: 3, spread: 4, liquidity: 0.5 }, watch: 'Spreads widen and depth leaves at once, the way it did in March 2020. Trading now costs much more.' },
  { title: 'Boom', set: { ...NORMAL, trendPerMinute: 0.5, activity: 2 }, watch: 'A steady rise. Does buying and holding beat your trading? Compare on the You page.' },
  { title: 'Quiet day', set: { ...NORMAL, volatility: 0.3, activity: 0.3 }, watch: 'Little happens. Returns look normal again and the spread is most of every move.' },
];

/** How far along its track a slider is, for the filled part of the track. */
const at = (v: number, min: number, max: number) => ({ '--at': `${((v - min) / (max - min)) * 100}%` }) as CSSProperties;

interface Change { at: number; what: string }

/** Which part of the economy each of our own shares belongs to: scenarios hit sectors differently. */
const SECTOR: Record<string, 'IT' | 'Banks' | 'Energy'> = { TCS: 'IT', INFY: 'IT', HDFCBANK: 'Banks', RELIANCE: 'Energy' };
interface Scenario {
  title: string; button: string; story: string; economy: Economy;
  market: (sector: string | undefined) => { dials: Dials; shock?: number };
}
const SCENARIOS: Scenario[] = [
  {
    title: 'RBI raises rates by 1%', button: 'Play the RBI rate rise',
    story: 'Borrowing costs more and future profits are worth less today, so shares fall and fear rises. Banks earn more on loans and fall least.',
    economy: { rate: 0.075, fear: 1.3 },
    market: (s) => (s === 'Banks' ? { dials: { ...NORMAL, volatility: 1.3, trendPerMinute: -0.05 }, shock: -0.5 } : { dials: { ...NORMAL, volatility: 1.5, trendPerMinute: -0.3 }, shock: -1.5 }),
  },
  {
    title: 'Inflation surprise', button: 'Play an inflation surprise',
    story: 'Prices rise faster than expected. Markets expect more rate rises: rates up, swings wider, everything falls together.',
    economy: { rate: 0.08, fear: 1.6 },
    market: () => ({ dials: { ...NORMAL, volatility: 2, spread: 1.5, trendPerMinute: -0.4 }, shock: -2 }),
  },
  {
    title: 'Liquidity crunch', button: 'Play a liquidity crunch',
    story: 'Market makers pull back, as in March 2020. Spreads widen, depth vanishes, small orders move prices a lot. Options get very dear.',
    economy: { rate: 0.065, fear: 2.2 },
    market: () => ({ dials: { volatility: 2, trendPerMinute: -0.2, liquidity: 0.3, spread: 4, activity: 0.5 }, shock: -3 }),
  },
  {
    title: 'Rupee falls', button: 'Play a falling rupee',
    story: 'IT companies earn in dollars and gain. Energy importers pay more for oil and lose. Banks hardly notice.',
    economy: { rate: 0.065, fear: 1.1 },
    market: (s) => (s === 'IT' ? { dials: { ...NORMAL, volatility: 1.3, trendPerMinute: 0.5 }, shock: 3 }
      : s === 'Energy' ? { dials: { ...NORMAL, trendPerMinute: -0.2 }, shock: -1 } : { dials: NORMAL }),
  },
  {
    title: 'Rate cut and recovery', button: 'Play a rate cut',
    story: 'Money gets cheaper, fear fades and buyers return. A steady rise with deeper books.',
    economy: { rate: 0.055, fear: 0.8 },
    market: () => ({ dials: { ...NORMAL, volatility: 0.8, trendPerMinute: 0.3, liquidity: 1.5, activity: 1.5 }, shock: 1.5 }),
  },
  {
    title: 'Back to normal', button: 'Put everything back',
    story: 'Every dial and the economy as they were made.',
    economy: CALM,
    market: () => ({ dials: NORMAL }),
  },
];

function atTheMoney(board: OptionBoard) {
  let k = 0;
  board.strikes.forEach((s, i) => { if (Math.abs(s - board.spotPaise) < Math.abs(board.strikes[k] - board.spotPaise)) k = i; });
  const call = board.calls[0]?.[k];
  const put = board.puts[0]?.[k];
  return call && put ? { strike: board.strikes[k], call, put, cycle: board.expiries[0].cycle } : null;
}

export function Lab({ instruments }: { instruments: Instrument[] }) {
  const ours = instruments.filter((i) => !i.source);
  const [symbol, setSymbol] = useState(() => {
    const saved = sessionStorage.getItem('lab.symbol');
    return ours.some((i) => i.symbol === saved) ? saved! : ours[0]?.symbol ?? '';
  });
  const [dials, setDials] = useState<Dials>(NORMAL);
  const [sent, setSent] = useState<Dials>(NORMAL);
  const [economy, setEconomy] = useState<Economy>(CALM);
  const [sentEconomy, setSentEconomy] = useState<Economy>(CALM);
  const [board, setBoard] = useState<OptionBoard | null>(null);
  const [problem, setProblem] = useState('');
  const [busy, setBusy] = useState(false);
  const [changes, setChanges] = useState<Change[]>(() => readJournal().filter((e) => typeof e.data.what === 'string').map((e) => ({ at: e.at, what: String(e.data.what) })).reverse().slice(0, 50));
  const [running, setRunning] = useState<{ title: string; at: number; from: Record<string, number> } | null>(null);
  const { quotes } = useMarket();
  const samples = useSamples(symbol);

  useEffect(() => { if (symbol) sessionStorage.setItem('lab.symbol', symbol); }, [symbol]);
  useEffect(() => {
    if (!symbol) return;
    let live = true;
    api.dials(symbol).then((s) => { if (live) { setDials(s.dials); setSent(s.dials); } }, (e: Error) => live && setProblem(e.message));
    return () => { live = false; };
  }, [symbol]);
  useEffect(() => {
    api.economy().then((e) => { setEconomy(e); setSentEconomy(e); }, () => {});
    api.optionBoard().then(setBoard, () => {});
  }, []);

  const log = (what: string, kind: 'dials' | 'shock' | 'economy' | 'scenario', data: Record<string, number | string> = {}, on?: string) => {
    write({ kind, symbol: on, data: { ...data, what } });
    setChanges((c) => [{ at: Date.now(), what }, ...c].slice(0, 50));
    notify(what); // the change also goes to the history below, but the click deserves an answer where you are
  };
  const act = async (work: () => Promise<void>) => {
    setBusy(true);
    setProblem('');
    try { await work(); } catch (e) { setProblem((e as Error).message); } finally { setBusy(false); }
  };
  const apply = (d: Dials) => act(async () => {
    const s = await api.setDials(symbol, d);
    setDials(s.dials);
    setSent(s.dials);
    log(`${symbol}: ${DIALS.map((x) => `${x.name.toLowerCase()} ${x.show(s.dials[x.key])}`).join(', ')}`, 'dials', { ...s.dials }, symbol);
  });
  const shock = (percent: number) => act(async () => {
    const s = await api.shock(symbol, percent);
    log(`${symbol}: news, the price ${percent > 0 ? 'rises' : 'falls'} ${Math.abs(percent)}% to ${inr(s.target)}`, 'shock', { percent }, symbol);
  });
  const applyEconomy = (e: Economy) => act(async () => {
    const now = await api.setEconomy(e);
    setEconomy(now);
    setSentEconomy(now);
    setBoard(await api.optionBoard());
    log(`Economy: interest rate ${pct(now.rate, 1)}, fear ${num(now.fear, 1)} times`, 'economy', { rate: now.rate, fear: now.fear });
  });

  /** Every one of our markets and the economy at once, each sector its own way. */
  const play = (sc: Scenario) => act(async () => {
    const from = Object.fromEntries(ours.map((i) => [i.symbol, quotes[i.symbol]?.last ?? 0]));
    for (const i of ours) {
      const { dials: d, shock: jump } = sc.market(SECTOR[i.symbol]);
      await api.setDials(i.symbol, d);
      if (jump) await api.shock(i.symbol, jump);
    }
    const e = await api.setEconomy(sc.economy);
    setEconomy(e);
    setSentEconomy(e);
    const mineNow = await api.dials(symbol);
    setDials(mineNow.dials);
    setSent(mineNow.dials);
    setBoard(await api.optionBoard());
    setRunning({ title: sc.title, at: Date.now(), from });
    log(`Scenario: ${sc.title}`, 'scenario', { title: sc.title });
  });

  const live = useMemo(() => {
    const last = samples.slice(-300);
    const mids = last.map((s) => s.mid);
    const rolling = last.map((_, i) => (i >= 30 ? stdev(returns(mids.slice(i - 30, i + 1))) * Math.sqrt(perYear(1)) : null));
    const traded: { at: number; shares: number }[] = [];
    for (let i = 0; i + 5 <= last.length; i += 5) traded.push({ at: last[i + 4].at, shares: last.slice(i, i + 5).reduce((a, s) => a + s.bought + s.sold, 0) });
    return { last, rolling, traded };
  }, [samples]);

  if (!ours.length) return <p className="empty">Every market here follows a real one. The Lab needs one of our own.</p>;
  const changed = DIALS.some((d) => dials[d.key] !== sent[d.key]);
  const atm = board ? atTheMoney(board) : null;
  const recent = live.last.slice(-30);
  const x = live.last.map((s) => s.at);

  return (
    <div className="analytics-view">
      <section className="panel scenarios">
        <h2>Economic scenarios</h2>
        <p>One event, many markets: each scenario changes your economy and every one of your own shares, by sector. Nobody else's market moves.</p>
        <ul>
          {SCENARIOS.map((sc) => (
            <li key={sc.title}>
              <button className="quiet" disabled={busy} onClick={() => void play(sc)}>{sc.button}</button>
              <p>{sc.story}</p>
            </li>
          ))}
        </ul>
        {running && (
          <>
            <h3>{running.title} <span>since {clockSeconds(running.at)}</span></h3>
            <div className="scroll">
              <table>
                <thead><tr><th>Market</th><th>Sector</th><th>Moved since</th><th>Spread now</th><th>Shares near the price</th></tr></thead>
                <tbody>
                  {ours.map((i) => {
                    const q = quotes[i.symbol];
                    const bid = q?.bids[0];
                    const ask = q?.asks[0];
                    const mid = bid && ask ? (bid.price + ask.price) / 2 : 0;
                    const depth = q ? [...q.bids.slice(0, 5), ...q.asks.slice(0, 5)].reduce((a, l) => a + l.quantity, 0) : 0;
                    return (
                      <tr key={i.symbol}>
                        <th scope="row">{i.symbol}</th><td>{SECTOR[i.symbol] ?? 'Other'}</td>
                        <td>{q && running.from[i.symbol] ? `${q.last >= running.from[i.symbol] ? '+' : ''}${pct(q.last / running.from[i.symbol] - 1)}` : 'not yet'}</td>
                        <td>{mid ? bps(((ask!.price - bid!.price) / mid) * 10_000) : 'not yet'}</td>
                        <td>{depth || 'not yet'}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </>
        )}
      </section>

      <section className="panel dialpanel">
        <div className="head">
          <h2>Market dials</h2>
          <label className="inline">Market
            <select value={symbol} onChange={(e) => setSymbol(e.target.value)}>
              {ours.map((i) => <option key={i.symbol} value={i.symbol}>{i.name ?? i.symbol}</option>)}
            </select>
          </label>
        </div>
        <p>Your own {symbol}: these move your market and nobody else's. Real markets have no such dials: these are the forces behind them, made visible.</p>
        <div className="dials">
          {DIALS.map((d) => (
            <label key={d.key}>
              <span>{d.name} <small>{d.show(dials[d.key])}</small></span>
              <input type="range" min={d.min} max={d.max} step={d.step} value={dials[d.key]} style={at(dials[d.key], d.min, d.max)}
                onChange={(e) => setDials({ ...dials, [d.key]: Number(e.target.value) })} />
              <small>{d.means}</small>
            </label>
          ))}
        </div>
        <div className="actions">
          <button className="primary" disabled={!changed || busy} onClick={() => void apply(dials)}>Apply dials</button>
          <button className="quiet" disabled={busy} onClick={() => void apply(NORMAL)}>Reset to normal</button>
        </div>
        <h3>News</h3>
        <p className="note">The price jumps at once instead of gliding. Orders resting in between are filled at the old prices: that is gap risk, and why stops do not always fill where you set them.</p>
        <div className="actions">
          {[-5, -2, 2, 5].map((p) => (
            <button key={p} className="quiet" disabled={busy} onClick={() => void shock(p)}>{p < 0 ? `Drop the price ${-p}%` : `Lift the price ${p}%`}</button>
          ))}
        </div>
        <h3>Try this</h3>
        <ul className="experiments">
          {EXPERIMENTS.map((e) => (
            <li key={e.title}>
              <button className="quiet" disabled={busy} onClick={() => void apply(e.set)}>Set up {e.title.toLowerCase()}</button>
              <p>{e.watch}</p>
            </li>
          ))}
        </ul>
        {problem && <p className="error" role="alert">{problem}</p>}
      </section>

      <section className="panel">
        <div className="head">
          <h2>What the dials do <span>{symbol}, the last 5 minutes</span></h2>
          <Export name={`lab-${symbol}`} rows={() => [['time', 'mid_rupees', 'spread_bps', 'bid_depth', 'ask_depth', 'imbalance', 'bought', 'sold'],
            ...live.last.map((s) => [iso(s.at), (s.mid / 100).toFixed(2), s.spreadBps, s.wanted, s.offered, s.imbalance, s.bought, s.sold])]} />
        </div>
        <div className="readouts">
          <p><b>{recent.length ? bps(mean(recent.map((s) => s.spreadBps))) : 'not yet'}</b> spread, last 30 s</p>
          <p><b>{recent.length ? num(mean(recent.map((s) => s.wanted + s.offered)), 0) : 'not yet'}</b> shares near the price</p>
          <p><b>{recent.length ? num(recent.reduce((a, s) => a + s.bought + s.sold, 0) * 2, 0) : 'not yet'}</b> shares traded a minute</p>
          <p><b>{live.rolling.at(-1) ? pct(live.rolling.at(-1)!, 0) : 'not yet'}</b> volatility per year</p>
        </div>
        <div className="pair">
          <div><h3>Price</h3>
            <LineChart label="Price" height={140} x={x} xFormat={clockSeconds} format={(v) => inr(v)} series={[{ name: 'Middle price', tone: 'ink', values: live.last.map((s) => s.mid) }]} /></div>
          <div><h3>Spread, in basis points</h3>
            <LineChart label="Spread" height={140} x={x} xFormat={clockSeconds} format={(v) => num(v, 1)} zero series={[{ name: 'Spread', tone: 'ink', values: live.last.map((s) => s.spreadBps) }]} /></div>
          <div><h3>Shares near the price</h3>
            <LineChart label="Depth" height={140} x={x} xFormat={clockSeconds} format={(v) => num(v, 0)} zero
              series={[{ name: 'Buyers', tone: 'ink', values: live.last.map((s) => s.wanted) }, { name: 'Sellers', tone: 'grey', dash: true, values: live.last.map((s) => s.offered) }]} /></div>
          <div><h3>Shares traded per 5 seconds</h3>
            <BarChart label="Volume" height={140} values={live.traded.map((t) => t.shares)} labels={live.traded.map((t) => clockSeconds(t.at))} format={(v) => num(v, 0)} /></div>
          <div><h3>Volatility per year, last 30 seconds</h3>
            <LineChart label="Volatility" height={140} x={x} xFormat={clockSeconds} format={(v) => pct(v, 0)} zero series={[{ name: 'Volatility', tone: 'ink', values: live.rolling }]} /></div>
          <div><h3>Order book imbalance</h3>
            <LineChart label="Imbalance" height={140} x={x} xFormat={clockSeconds} format={(v) => num(v)} series={[{ name: 'Imbalance', tone: 'ink', values: live.last.map((s) => s.imbalance) }]} /></div>
        </div>
      </section>

      <div className="pair">
        <section className="panel dialpanel">
          <h2>Economy</h2>
          <p>What your options are priced in. Yours alone, like the dials.</p>
          <div className="dials">
            <label>
              <span>Interest rate <small>{pct(economy.rate, 1)} a year</small></span>
              <input type="range" min={0} max={0.2} step={0.0025} value={economy.rate} style={at(economy.rate, 0, 0.2)} onChange={(e) => setEconomy({ ...economy, rate: Number(e.target.value) })} />
              <small>Higher rates make calls dearer and puts cheaper: buying later leaves your money in the bank longer.</small>
            </label>
            <label>
              <span>Fear <small>{num(economy.fear, 1)} times the usual volatility</small></span>
              <input type="range" min={0.5} max={3} step={0.1} value={economy.fear} style={at(economy.fear, 0.5, 3)} onChange={(e) => setEconomy({ ...economy, fear: Number(e.target.value) })} />
              <small>Like India VIX. Every option costs more when people expect big moves.</small>
            </label>
          </div>
          <div className="actions">
            <button className="primary" disabled={busy || (economy.rate === sentEconomy.rate && economy.fear === sentEconomy.fear)} onClick={() => void applyEconomy(economy)}>Apply economy</button>
            <button className="quiet" disabled={busy} onClick={() => void applyEconomy(CALM)}>Reset economy</button>
          </div>
          {atm ? (
            <table>
              <thead><tr><th>Nearest {atm.cycle.toLowerCase()} option, strike {inr(atm.strike)}</th><th>Price</th><th>Volatility</th><th>Delta</th></tr></thead>
              <tbody>
                <tr><th scope="row">Call</th><td>{inr(atm.call.mid)}</td><td>{pct(atm.call.vol, 1)}</td><td>{num(atm.call.greeks.delta)}</td></tr>
                <tr><th scope="row">Put</th><td>{inr(atm.put.mid)}</td><td>{pct(atm.put.vol, 1)}</td><td>{num(atm.put.greeks.delta)}</td></tr>
              </tbody>
            </table>
          ) : <p className="empty">Option prices appear when NIFTY 50 has a price.</p>}
        </section>
        <section className="panel">
          <div className="head">
            <h2>What you changed</h2>
            <Export name="lab-changes" rows={() => [['time', 'change'], ...changes.map((c) => [iso(c.at), c.what])]} />
          </div>
          {changes.length ? (
            <ul className="changes">{changes.map((c) => <li key={c.at + c.what}><time>{clockSeconds(c.at)}</time> {c.what}</li>)}</ul>
          ) : <p className="empty">Turn a dial or send news: every change is written here, so you can match it to the charts.</p>}
        </section>
      </div>
    </div>
  );
}
