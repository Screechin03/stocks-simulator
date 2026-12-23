import { useState } from 'react';
import { api, ApiError, type Finding, type Instrument } from '../api';
import { Export, LineChart, ScatterChart } from '../charts';
import { pct, signedPct } from '../analytics/format';
import { Crew, RESEARCH } from './Crew';
import { AGENTS, Log } from './Log';
import { OVER, STAGES, useRun } from './run';

const PERIODS = {
  ONE_MONTH: { name: 'A month', bars: '5-minute bars' },
  ONE_YEAR: { name: 'A year', bars: 'hourly bars' },
  FIVE_YEARS: { name: 'Five years', bars: 'daily bars' },
} as const;
type Period = keyof typeof PERIODS;
const DEFAULT_GOAL = 'Beat buying and holding, with a fall of at most 10%.';

/** The strategy researcher: you set the question, it runs the experiments, code judges the answer on hidden data. */
export function Research({ instruments, model }: { instruments: Instrument[]; model: string | null }) {
  const [symbol, setSymbol] = useState(instruments.find((i) => i.symbol === 'TCS')?.symbol ?? instruments[0]?.symbol ?? '');
  const [period, setPeriod] = useState<Period>('ONE_YEAR');
  const [goal, setGoal] = useState('');
  const [tries, setTries] = useState(8);
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const { run, events, lost, follow, forget, refresh } = useRun<Finding>('agents.research');
  const active = !!run && !OVER.includes(run.stage);

  const start = async () => {
    setSending(true);
    setError(null);
    try {
      follow(await api.research({ symbol, period, goal: goal.trim() || DEFAULT_GOAL, tries }));
    } catch (e) {
      setError(e instanceof ApiError ? e.message : 'The agent could not start.');
    } finally {
      setSending(false);
    }
  };
  const cancel = async () => { if (run) refresh(await api.cancelRun(run.id) as typeof run); };

  const f = run?.result;
  return (
    <div className="agentview">
      <section className="panel ask">
        <h2>Ask for a strategy</h2>
        <p>Pick a market, how much history to use and what a good rule means to you.</p>
        <div className="fields">
          <label className="wide">Market
            <select value={symbol} onChange={(e) => setSymbol(e.target.value)} disabled={active}>
              {instruments.map((i) => <option key={i.symbol} value={i.symbol}>{i.symbol}{i.name ? `, ${i.name}` : ''}</option>)}
            </select>
          </label>
          <div className="field wide">
            <span id="period">History <small>{PERIODS[period].bars}</small></span>
            <div className="switch" role="group" aria-labelledby="period">
              {(Object.keys(PERIODS) as Period[]).map((p) => (
                <button key={p} aria-pressed={p === period} onClick={() => setPeriod(p)} disabled={active}>{PERIODS[p].name}</button>
              ))}
            </div>
            <div className="split" aria-hidden><i /><i /></div>
            <p className="split-say"><span>The agents research on the first 70%</span><span>The last 30% stays hidden</span></p>
          </div>
          <label className="wide">Goal
            <textarea rows={2} maxLength={300} value={goal} placeholder={DEFAULT_GOAL} onChange={(e) => setGoal(e.target.value)} disabled={active} />
          </label>
          <label className="wide"><span>Backtests it may run <b>{tries}</b></span>
            <input type="range" min={3} max={12} value={tries} onChange={(e) => setTries(Number(e.target.value))} disabled={active}
              style={{ '--at': `${((tries - 3) / 9) * 100}%` } as React.CSSProperties} />
          </label>
        </div>
        <div className="actions">
          <button className="primary" disabled={active || sending || !symbol} onClick={() => void start()}>{sending ? 'Starting' : 'Start research'}</button>
          {active && <button className="quiet" onClick={() => void cancel()}>Cancel research</button>}
          {run && !active && <button className="quiet" onClick={forget}>Clear result</button>}
        </div>
        {error && <p className="error" role="alert">{error}</p>}
        {lost && <p className="note">{lost}</p>}
      </section>

      <section className="panel work">
        <div className="head">
          {run ? <h2>This run <span className={`stage ${run.stage.toLowerCase()}`}>{STAGES[run.stage]}</span></h2> : <h2>How a run goes</h2>}
          <p className="note">{run ? `${run.tokens.toLocaleString('en-IN')} tokens` : model && `Thinking with ${model}`}</p>
        </div>
        <Crew stations={RESEARCH} run={run} events={events} />
        {run && <Log events={events} busy={run.stage === 'THINKING'} />}
        {run?.error && <p className="error" role="alert">{run.error}</p>}
      </section>

      {run && <Trials run={run.result} events={events.filter((e) => e.type === 'trial').map((e) => e.data as Finding['trials'][number])} />}

      {f && f.reviews.length > 0 && <Reviews f={f} />}

      {f && <Verdict f={f} />}
    </div>
  );
}

function Trials({ run, events }: { run: Finding | null; events: Finding['trials'] }) {
  const trials = run?.trials ?? events;
  if (!trials.length) return null;
  const chosen = run?.chosen?.rule;
  return (
    <section className="panel">
      <div className="head">
        <h2>Rules it tested <span>research period only</span></h2>
        <Export name="agent-trials" rows={() => [['n', 'rule', 'tested_by', 'gain', 'buy_and_hold', 'worst_fall', 'round_trips'], ...trials.map((t) => [t.n, t.rule, t.by, t.gain, t.held, t.worst, t.trips])]} />
      </div>
      <div className="pair">
        <div className="scroll">
          <table>
            <thead><tr><th>#</th><th>Rule</th><th>Tested by</th><th>Gain</th><th>Buying and holding</th><th>Worst fall</th><th>Trips</th></tr></thead>
            <tbody>
              {trials.map((t) => (
                <tr key={t.n} className={t.rule === chosen ? 'chosen' : undefined}>
                  <td>{t.n}</td><th scope="row">{t.rule}{t.rule === chosen && <span className="tag">Chosen</span>}</th>
                  <td>{AGENTS[t.by] ?? t.by}</td><td>{signedPct(t.gain)}</td><td>{signedPct(t.held)}</td><td>{pct(t.worst, 1)}</td><td>{t.trips}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <ScatterChart label="Gain against risk of each rule" xName="worst fall" yName="gain over holding" height={200}
          xFormat={(v) => pct(v, 1)} yFormat={(v) => signedPct(v)}
          dots={trials.map((t) => ({ x: t.worst, y: t.gain - t.held, tone: t.rule === chosen ? 'yours' as const : t.by === 'skeptic' ? 'grey' as const : 'ink' as const,
            ...(t.rule === chosen ? { label: 'Chosen rule' } : { name: `${t.rule}, tested by the ${t.by}` }) }))} />
      </div>
    </section>
  );
}

/** The two agents' exchange, round by round: what was submitted, and what the skeptic said about it. */
function Reviews({ f }: { f: Finding }) {
  const objected = f.reviews.filter((r) => !r.accepted).length;
  return (
    <section className="panel">
      <div className="head">
        <h2>The review <span>{f.reviews.length === 1 ? 'one round' : `${f.reviews.length} rounds`}, {objected === 0 ? 'no objections' : objected === 1 ? 'one objection' : `${objected} objections`}</span></h2>
      </div>
      <p className="note">A second agent, the skeptic, reviewed every submission before it was judged. It saw the same research period and nothing more, and could run its own checks.</p>
      <ol className="reviews">
        {f.reviews.map((r) => (
          <li key={r.round}>
            <p><b>Round {r.round}.</b> The researcher submitted {r.rule}.{r.why && ` ${r.why}`}</p>
            {!r.answered ? <p className="note">The skeptic gave no verdict, so it did not object.</p>
              : r.accepted ? <p>The skeptic accepted it.</p>
              : <><p>The skeptic objected:</p><ul>{r.objections.map((o) => <li key={o}>{o}</li>)}</ul></>}
          </li>
        ))}
      </ol>
    </section>
  );
}

function Verdict({ f }: { f: Finding }) {
  const c = f.curve;
  const splitAt = c.time.findIndex((t) => t >= c.split);
  const rupees = (p: number) => p / 100;
  const day = (s: number) => new Date(s * 1000).toLocaleDateString('en-IN', { day: 'numeric', month: 'short', year: f.period === 'ONE_MONTH' ? undefined : '2-digit' });
  return (
    <section className={`panel verdict ${f.heldUp ? 'held' : 'failed'}`}>
      <div className="head">
        <h2>{f.heldUp ? 'It held up' : 'It did not hold up'} <span>{f.chosen.rule}</span></h2>
        <Export name="agent-verdict" rows={() => [['time', 'rule_rupees', 'buy_and_hold_rupees', 'hidden'], ...c.time.map((t, i) => [new Date(t * 1000).toISOString(), rupees(c.worth[i]), rupees(c.held[i]), String(t >= c.split)])]} />
      </div>
      <p className="lead">{f.verdict.replace(/^(Held up|Did not hold up)\. /, '')}</p>
      {f.why && <p><b>The researcher's reasons.</b> {f.why}</p>}
      <div className="pair">
        <table>
          <thead><tr><th /><th>What it saw (70%)</th><th>Hidden from it (30%)</th></tr></thead>
          <tbody>
            <tr><th scope="row">The rule</th><td>{signedPct(f.seen.gain)}</td><td>{signedPct(f.unseen.gain)}</td></tr>
            <tr><th scope="row">Buying and holding</th><td>{signedPct(f.seen.held)}</td><td>{signedPct(f.unseen.held)}</td></tr>
            <tr><th scope="row">Worst fall</th><td>{pct(f.seen.worst, 1)}</td><td>{pct(f.unseen.worst, 1)}</td></tr>
            <tr><th scope="row">Round trips</th><td>{f.seen.trips}</td><td>{f.unseen.trips}</td></tr>
          </tbody>
        </table>
        <LineChart label="The rule against buying and holding" height={220} x={c.time.map((t) => t * 1000)} xFormat={(t) => day(t / 1000)}
          format={(v) => `₹${Math.round(v).toLocaleString('en-IN')}`}
          series={[
            { name: 'Rule, research period', tone: 'ink', values: c.worth.map((w, i) => (i <= splitAt ? rupees(w) : null)) },
            { name: 'Rule, hidden period', tone: 'ink', dash: true, values: c.worth.map((w, i) => (i >= splitAt ? rupees(w) : null)) },
            { name: 'Buying and holding', tone: 'grey', values: c.held.map(rupees) },
          ]} />
      </div>
      <p className="note">Why judge on hidden data: test enough rules on the same past and one will look brilliant by luck alone. Professionals call it overfitting, or data snooping. Only prices the rule was not chosen on can tell skill from luck.</p>
    </section>
  );
}
