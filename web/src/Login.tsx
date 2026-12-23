import { useEffect, useRef, useState, type FormEvent } from 'react';
import { api, ApiError, type Instrument, type Session } from './api';
import { market, useMarket } from './market';
import { inrShort, signed } from './money';
import { Stage } from './stage/Stage';

const SYMBOL = 'RELIANCE';
const SHARES = 10;

const NAME = /^[a-z0-9_-]{3,20}$/;

/** What the field says is wrong, or '' when it is fine. Checked when you leave a field and when you submit. */
function nameProblem(name: string) {
  if (!name) return 'Type a name to log in with.';
  if (name.length < 3) return 'Use at least 3 characters.';
  return NAME.test(name) ? '' : 'Use only letters, numbers, - and _.';
}
function passwordProblem(password: string) {
  if (!password) return 'Type a password.';
  return password.length < 8 ? 'Use at least 8 characters.' : '';
}

export function Login({ notice, onDone }: { notice: string; onDone: (s: Session) => void }) {
  const [isNew, setIsNew] = useState(!notice);
  const [name, setName] = useState('');
  const [password, setPassword] = useState('');
  const [shown, setShown] = useState(false);
  const [checked, setChecked] = useState({ name: false, password: false });
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const nameRef = useRef<HTMLInputElement>(null);
  const passwordRef = useRef<HTMLInputElement>(null);

  const nameSays = checked.name ? nameProblem(name) : '';
  const passwordSays = checked.password && isNew ? passwordProblem(password) : checked.password && !password ? 'Type your password.' : '';

  function choose(fresh: boolean) {
    setIsNew(fresh);
    setError('');
    setChecked({ name: false, password: false });
  }

  async function submit(e: FormEvent) {
    e.preventDefault();
    setChecked({ name: true, password: true });
    if (nameProblem(name)) return nameRef.current?.focus();
    if (isNew ? passwordProblem(password) : !password) return passwordRef.current?.focus();
    setBusy(true);
    setError('');
    try {
      onDone(await (isNew ? api.register : api.login)(name, password));
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'The exchange did not answer. Check that it is running, then try again.');
      setBusy(false);
    }
  }

  return (
    <main className="login">
      <section>
        <h1>Tilt</h1>
        <p className="lead">A practice stock market you can move by hand. Real order matching, pretend money.</p>
        {notice && <p className="notice">{notice}</p>}
        <div className="switch which" role="group" aria-label="Account">
          <button type="button" aria-pressed={isNew} onClick={() => choose(true)}>New here</button>
          <button type="button" aria-pressed={!isNew} onClick={() => choose(false)}>I have an account</button>
        </div>
        <form onSubmit={submit} noValidate>
          <div className="entry">
            <label htmlFor="login-name">Name</label>
            <input id="login-name" ref={nameRef} value={name} onChange={(e) => setName(e.target.value.toLowerCase())}
              onBlur={() => name && setChecked((c) => ({ ...c, name: true }))} maxLength={20} aria-invalid={!!nameSays}
              aria-describedby="login-name-says" autoComplete="username" autoCapitalize="none" spellCheck={false} />
            <p id="login-name-says" className={nameSays ? 'says error' : 'says'}>{nameSays || (isNew ? '3 to 20 letters, numbers, - and _.' : '')}</p>
          </div>
          <div className="entry">
            <div className="label-row">
              <label htmlFor="login-password">Password</label>
              <button type="button" className="link" onClick={() => setShown(!shown)} aria-controls="login-password">
                {shown ? 'Hide password' : 'Show password'}
              </button>
            </div>
            <input id="login-password" ref={passwordRef} type={shown ? 'text' : 'password'} value={password} onChange={(e) => setPassword(e.target.value)}
              onBlur={() => password && setChecked((c) => ({ ...c, password: true }))} maxLength={72} aria-invalid={!!passwordSays}
              aria-describedby="login-password-says" autoComplete={isNew ? 'new-password' : 'current-password'} />
            <p id="login-password-says" className={passwordSays ? 'says error' : 'says'}>{passwordSays || (isNew ? 'At least 8 characters.' : '')}</p>
          </div>
          {error && <p className="error" role="alert">{error}</p>}
          <button className="primary" disabled={busy} aria-busy={busy}>
            {busy ? (isNew ? 'Opening your market' : 'Logging in') : isNew ? 'Start with ₹10,00,000' : 'Log in'}
          </button>
        </form>
        {isNew ? (
          <ul className="yours-list">
            <li><b>Your own market.</b> RELIANCE, TCS, INFY and HDFCBANK are copies only you trade in. Shocks and dials in the Lab move yours, nobody else's.</li>
            <li><b>Real indices.</b> NIFTY 50, S&amp;P 500 and NASDAQ follow live prices, the same for everyone.</li>
          </ul>
        ) : (
          <p className="yours-list">Your shares, orders and your own market are where you left them.</p>
        )}
      </section>
      <Demo />
    </main>
  );
}

/** The real market, live, before you sign up. Dragging only shows what would happen: nothing is sent. */
function Demo() {
  const { quotes, candles } = useMarket();
  const [instrument, setInstrument] = useState<Instrument | null>(null);
  const [paid, setPaid] = useState<number | null>(null);
  const [preview, setPreview] = useState<number | null>(null);
  const [tried, setTried] = useState(false);
  const quote = quotes[SYMBOL];
  const last = quote?.last ?? 0;

  useEffect(() => {
    let timer = 0;
    const load = () => api.instruments().then(
      (all) => { setInstrument(all.find((i) => i.symbol === SYMBOL) ?? null); void market.loadHistory(SYMBOL); },
      () => { timer = window.setTimeout(load, 3000); }, // the exchange may still be starting
    );
    void load();
    return () => clearTimeout(timer);
  }, []);
  useEffect(() => {
    if (last && paid === null) setPaid(last);
  }, [last, paid]);

  const bars = candles[SYMBOL] ?? [];
  if (!instrument || !bars.length || paid === null) {
    return <div className="demo"><p className="waiting">Waiting for the exchange to open…</p></div>;
  }
  const gain = SHARES * ((preview ?? last) - paid);
  return (
    <div className="demo">
      <Stage inset={470} bars={bars} quote={quote} frame={5} average={paid} averageLabel="You paid" lean={gain / (SHARES * paid)} gainText={`${signed(gain, inrShort)} if you held ${SHARES}`}
        orders={[]} stops={[]} fills={[]} wire={false} onMoveStop={() => {}} preview={preview} target={null} flat={false} follows={false} onTilt={() => {}}
        status={preview !== null ? `${inrShort(Math.abs(gain))} ${gain >= 0 ? 'better' : 'worse'} off` : tried ? 'Now with your own shares' : 'Drag me'}
        limits={{ min: Math.ceil(instrument.lower * 1.01), max: Math.floor(instrument.upper * 0.99), tick: instrument.tickSize }}
        onPreview={setPreview} onRelease={() => { setPreview(null); setTried(true); }} />
    </div>
  );
}
