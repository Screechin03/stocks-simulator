import type { AgentEvent, AgentRun, RunStage } from '../api';

/** Who does the work at a station. The point of the page: models suggest, our code decides, and you approve. */
type Who = 'agent' | 'code' | 'you';
export interface Station { key: string; name: string; who: Who; does: string }
type State = 'waiting' | 'working' | 'done' | 'stopped';

const WHO: Record<Who, string> = { agent: 'Gemini agent', code: 'Our code', you: 'You' };

export const RESEARCH: Station[] = [
  { key: 'researcher', name: 'Researcher', who: 'agent', does: 'Forms ideas and backtests them on the first 70% of the history, learning from each result.' },
  { key: 'skeptic', name: 'Skeptic', who: 'agent', does: 'Reviews the rule it picked, runs its own checks and can send it back.' },
  { key: 'judge', name: 'Judge', who: 'code', does: 'Tests the final rule on the hidden 30%. No model takes part, so luck cannot pass for skill.' },
];

export const DIRECTOR: Station[] = [
  { key: 'planner', name: 'Planner', who: 'agent', does: 'Turns your event into a timed plan for our own shares and the economy.' },
  { key: 'risk', name: 'Risk officer', who: 'agent', does: 'Checks the plan for harm and can send it back to the planner.' },
  { key: 'you', name: 'Approval', who: 'you', does: 'Nothing changes until you read the plan and run it.' },
  { key: 'exchange', name: 'Exchange', who: 'code', does: 'Carries out each step, measures every market and puts it all back to normal.' },
  { key: 'economist', name: 'Economist', who: 'agent', does: 'Explains what the markets did, with the measured moves.' },
];

/** The latest agent that spoke, to know whose turn it is while the run is thinking. */
const speaker = (events: AgentEvent[]) => [...events].reverse().find((e) => e.who)?.who ?? null;

/** Which station is at work: an index into the stations, or the length when every station is through. */
function current(stations: Station[], stage: RunStage, events: AgentEvent[]) {
  const at = (key: string) => stations.findIndex((s) => s.key === key);
  switch (stage) {
    case 'AWAITING_APPROVAL': case 'REJECTED': return at('you');
    case 'RUNNING': return at('exchange');
    case 'DEBRIEFING': return at('economist');
    case 'DONE': return stations.length;
    default: return Math.max(0, at(speaker(events) ?? stations[0].key));
  }
}

const LABEL: Record<State, string> = { waiting: 'Waiting', working: 'Working', done: 'Done', stopped: 'Stopped' };

/** The stations of one agent workflow. Without a run it explains them; with one, it shows where the run is. */
export function Crew({ stations, run, events }: { stations: Station[]; run: AgentRun<unknown> | null; events: AgentEvent[] }) {
  const now = run ? current(stations, run.stage, events) : -1;
  const ended = !!run && ['FAILED', 'CANCELLED', 'REJECTED'].includes(run.stage);
  const state = (i: number): State | null =>
    !run ? null : i < now ? 'done' : i > now ? 'waiting' : ended ? 'stopped' : 'working';
  return (
    <ol className="crew" data-run={run ? true : undefined}>
      {stations.map((s, i) => {
        const st = state(i);
        const yours = st === 'working' && s.who === 'you';
        return (
          <li key={s.key} data-state={st ?? undefined} data-who={s.who}>
            <span className="node" aria-hidden>{i + 1}</span>
            <div>
              <p className="name">{s.name} <small>{WHO[s.who]}</small></p>
              <p className="does">{s.does}</p>
            </div>
            {st && <span className={`state${yours ? ' yours' : ''}`}>{yours ? 'Your turn' : run?.stage === 'REJECTED' && st === 'stopped' ? 'Rejected' : LABEL[st]}</span>}
          </li>
        );
      })}
    </ol>
  );
}
