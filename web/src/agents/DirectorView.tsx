import { useState } from 'react';
import { api, ApiError, type Directed, type PlanStep, type RiskReview } from '../api';
import { Export, LineChart, type Series } from '../charts';
import { signedPct } from '../analytics/format';
import { Crew, DIRECTOR } from './Crew';
import { Log } from './Log';
import { notify } from '../notify';
import { OVER, STAGES, useRun } from './run';

const EXAMPLES = [
  'A surprise RBI rate hike, then panic in IT shares',
  'Oil prices spike after a supply shock',
  'A flash crash in one bank share that recovers',
  'Good GDP numbers and a calm, steady recovery',
];
const TONES: Pick<Series, 'tone' | 'dash'>[] = [{ tone: 'ink' }, { tone: 'ink', dash: true }, { tone: 'grey' }, { tone: 'grey', dash: true }];

function action(s: PlanStep) {
  const n = (v: number | null, unit = '') => (v === null ? null : `${v}${unit}`);
  switch (s.action) {
    case 'SHOCK': return `${s.symbol}: news, price ${s.percent! > 0 ? '+' : ''}${s.percent}%`;
    case 'ECONOMY': return ['Economy:', s.rate !== null && `rate ${(s.rate * 100).toFixed(2)}%`, s.fear !== null && `fear ${s.fear} times`].filter(Boolean).join(' ');
    default: return `${s.symbol}: ${[n(s.volatility) && `uncertainty ${s.volatility}`, n(s.trendPerMinute) && `trend ${s.trendPerMinute}% a minute`,
      n(s.liquidity) && `liquidity ${s.liquidity}`, n(s.spread) && `spread ${s.spread}`, n(s.activity) && `crowd ${s.activity}`].filter(Boolean).join(', ') || 'all dials normal'}`;
  }
}

/** The market director: you describe an event, it plans it, you approve, code runs it, the agent explains. */
export function DirectorView({ model }: { model: string | null }) {
  const [brief, setBrief] = useState('');
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const { run, events, lost, follow, forget, refresh } = useRun<Directed>('agents.director');
  const active = !!run && !OVER.includes(run.stage);

  const act = async (f: () => Promise<unknown>) => {
    setSending(true);
    setError(null);
    try { await f(); } catch (e) { setError(e instanceof ApiError ? e.message : 'That did not work. Try again.'); } finally { setSending(false); }
  };
  const d = run?.result;
  const plan = d?.plan;

  return (
    <div className="agentview">
      <section className="panel ask">
        <h2>Describe an event</h2>
        <p>News, a policy change or a shock. In a sentence, the way a headline would put it.</p>
        <label className="wide">The event
          <textarea rows={2} maxLength={400} value={brief} placeholder={EXAMPLES[0]} onChange={(e) => setBrief(e.target.value)} disabled={active} />
        </label>
        <p className="hint" id="examples">Or start from one of these</p>
        <div className="examples" role="group" aria-labelledby="examples">
          {EXAMPLES.map((x) => <button key={x} className="quiet" disabled={active} onClick={() => setBrief(x)}>{x}</button>)}
        </div>
        <div className="actions">
          <button className="primary" disabled={active || sending} onClick={() => void act(async () => follow(await api.direct(brief.trim() || EXAMPLES[0])))}>
            {sending && !run ? 'Starting' : 'Plan the event'}
          </button>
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
        <Crew stations={DIRECTOR} run={run} events={events} />
        {run && <Log events={events} busy={run.stage === 'THINKING' || run.stage === 'DEBRIEFING'} />}
        {run?.error && <p className="error" role="alert">{run.error}</p>}
        {run && (run.stage === 'THINKING' || run.stage === 'RUNNING') && (
          <button className="quiet" disabled={sending} onClick={() => void act(async () => refresh(await api.cancelRun(run.id) as typeof run))}>
            {run.stage === 'RUNNING' ? 'Stop and put markets back' : 'Cancel planning'}
          </button>
        )}
      </section>

      {run && plan && (
        <section className={`panel plan${run.stage === 'AWAITING_APPROVAL' ? ' awaiting' : ''}`}>
          <div className="head"><h2>{plan.title} <span>{plan.steps.length} steps over {plan.steps[plan.steps.length - 1].second + 30} seconds</span></h2></div>
          <p><b>It expects.</b> {plan.expectation}</p>
          <Risk reviews={d.reviews ?? []} waiting={run.stage === 'AWAITING_APPROVAL'} />
          <div className="scroll">
            <table>
              <thead><tr><th>At</th><th>Change</th><th>The ticker says</th><th>Done</th></tr></thead>
              <tbody>
                {plan.steps.map((s, i) => {
                  const done = events.some((e) => e.type === 'step' && (e.data as { step: number }).step === i + 1);
                  return (
                    <tr key={i} className={done ? 'done' : undefined}>
                      <td>{s.second} s</td><td>{action(s)}</td><td>{s.says}</td><td>{done ? 'Yes' : ''}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          {run.stage === 'AWAITING_APPROVAL' && (
            <>
              <p className="note">Running it changes our own shares for everyone trading them, for about {Math.ceil((plan.steps[plan.steps.length - 1].second + 30) / 60)} minutes. Everything goes back to normal afterwards.</p>
              <div className="actions">
                <button className="primary" disabled={sending} onClick={() => void act(async () => { refresh(await api.approve(run.id)); notify('Plan approved. It runs now: watch the markets move below.'); })}>Run this plan</button>
                <button className="quiet" disabled={sending} onClick={() => void act(async () => { refresh(await api.reject(run.id)); notify('Plan rejected. Nothing was changed.'); })}>Reject plan</button>
              </div>
            </>
          )}
        </section>
      )}

      {d && d.startedAt && <Watch d={d} />}
    </div>
  );
}

/** What the second agent, the risk officer, said about the plan. Open concerns go to the person who decides. */
function Risk({ reviews, waiting }: { reviews: RiskReview[]; waiting: boolean }) {
  if (!reviews.length) return null;
  const last = reviews[reviews.length - 1];
  const sentBack = reviews.filter((r) => !r.approved).length - (last.approved ? 0 : 1);
  const before = sentBack === 0 ? '' : sentBack === 1 ? ' after sending it back once' : sentBack === 2 ? ' after sending it back twice' : ` after sending it back ${sentBack} times`;
  if (last.approved) return <p><b>Risk officer.</b> {last.answered ? `Approved the plan${before}.` : 'Gave no verdict, so it did not object.'}</p>;
  return (
    <div className="concerns" role={waiting ? 'alert' : undefined}>
      <h3>The risk officer still has concerns{before}</h3>
      <ul>{last.concerns.map((c) => <li key={c}>{c}</li>)}</ul>
      {waiting && <p className="note">It advises; you decide. Read them before you run the plan.</p>}
    </div>
  );
}

function Watch({ d }: { d: Directed }) {
  const symbols = Object.keys(d.prices).sort();
  const longest = symbols.reduce((a, s) => (d.prices[s].length > d.prices[a].length ? s : a), symbols[0]);
  const x = (d.prices[longest] ?? []).map((p) => p[0]);
  const series: Series[] = symbols.map((s, i) => {
    const line = d.prices[s];
    const base = line[0]?.[1];
    return { name: s, ...TONES[i % TONES.length], values: x.map((_, k) => (line[k] && base ? (line[k][1] / base) * 100 : null)) };
  });
  return (
    <section className="panel">
      <div className="head">
        <h2>What the markets did <span>each starts at 100</span></h2>
        <Export name="directed-event" rows={() => [['seconds', ...symbols], ...x.map((t, k) => [t, ...symbols.map((s) => d.prices[s][k]?.[1] ?? '')])]} />
      </div>
      <LineChart label="Our shares during the event" height={240} x={x} xFormat={(v) => `${Math.round(v)} s`} format={(v) => v.toFixed(2)} guides={[{ value: 100, label: 'start' }]}
        series={series} empty="Prices appear here every 5 seconds once the plan runs." />
      {d.measured.length > 0 && (
        <div className="scroll">
          <table>
            <thead><tr><th>Step</th><th>Market</th><th>Then</th><th>30 s later</th><th>Change</th></tr></thead>
            <tbody>
              {d.measured.map((m, i) => (
                <tr key={i}><td>{m.step}</td><th scope="row">{m.symbol}</th><td>₹{m.before.toFixed(2)}</td><td>₹{m.after.toFixed(2)}</td><td>{signedPct(m.change)}</td></tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {d.debrief && <div className="debrief"><h3>The economist's debrief</h3><p>{d.debrief}</p></div>}
    </section>
  );
}
