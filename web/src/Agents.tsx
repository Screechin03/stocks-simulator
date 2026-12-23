import { useEffect, useState } from 'react';
import { DirectorView } from './agents/DirectorView';
import { Research } from './agents/Research';
import { api, type Instrument } from './api';

const VIEWS = {
  research: { name: 'Strategy researcher', line: 'Finds a trading rule on real history. Code judges it on prices the agents never saw.' },
  director: { name: 'Market director', line: 'Plans a market event you describe. You approve it, then see what the markets did.' },
} as const;
type View = keyof typeof VIEWS;

/** Two agent workflows. They act through the same API as you, with your login, and every step they take is shown. */
export function Agents() {
  const [view, setView] = useState<View>(() => (sessionStorage.getItem('agents.view') as View | null) ?? 'research');
  const [model, setModel] = useState<string | null>(null);
  const [instruments, setInstruments] = useState<Instrument[] | null>(null);
  useEffect(() => sessionStorage.setItem('agents.view', view), [view]);
  useEffect(() => {
    api.agentStatus().then((s) => setModel(s.ready ? s.model : null), () => setModel(null));
    api.instruments().then(setInstruments, () => setInstruments([]));
  }, []);

  return (
    <main className="page analytics agents">
      <div className="intro">
        <h2>Agents</h2>
        <p>Gemini agents that use the exchange the way you do, with your login. Every step they take is shown, and code checks what they claim.</p>
      </div>
      <nav className="pick" aria-label="Agents">
        {(Object.keys(VIEWS) as View[]).map((v) => (
          <button key={v} aria-pressed={v === view} onClick={() => setView(v)}>
            <b>{VIEWS[v].name}</b>
            <span>{VIEWS[v].line}</span>
          </button>
        ))}
      </nav>
      {view === 'research' && (instruments === null ? <p className="empty">Loading markets.</p> : <Research instruments={instruments} model={model} />)}
      {view === 'director' && <DirectorView model={model} />}
    </main>
  );
}
