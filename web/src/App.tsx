import { useCallback, useEffect, useState } from 'react';
import { api, onExpired, session, type Session } from './api';
import { Agents } from './Agents';
import { Analytics } from './Analytics';
import { Desk } from './Desk';
import { Header, usePage } from './Header';
import { Login } from './Login';
import { Options } from './Options';
import { Rewind } from './Rewind';
import { Notices } from './notify';
import { forget, learn, opening } from './personal';
import { Strategies } from './Strategies';

/** Opens your own markets before any page asks for one (see personal.ts). */
function begin() {
  opening(api.mine().then(learn));
}

export function App() {
  const [user, setUser] = useState<Session | null>(() => {
    const s = session.load();
    if (s) begin();
    return s;
  });
  const [notice, setNotice] = useState('');
  const page = usePage();

  const leave = useCallback((message = '') => {
    session.clear();
    forget();
    setNotice(message);
    setUser(null);
  }, []);

  // A sign of life every 5 minutes while the page is open: your markets pause after 30 minutes without one.
  useEffect(() => {
    if (!user) return;
    const t = window.setInterval(() => { if (!document.hidden) void api.mine().then(learn).catch(() => {}); }, 5 * 60_000);
    return () => clearInterval(t);
  }, [user]);

  useEffect(() => {
    onExpired.run = () => leave('You were logged out after two hours. Log in to carry on; your shares are safe.');
  }, [leave]);

  if (!user) {
    return (
      <Login
        notice={notice}
        onDone={(s) => {
          session.save(s);
          begin();
          setUser(s);
        }}
      />
    );
  }
  const header = <Header user={user.username} onLeave={() => leave()} />;
  return <>
    {page === 'trade' ? <Desk header={header} /> : (
    <div className="pages-shell">
      {header}
      {page === 'options' && <Options />}
      {page === 'strategies' && <Strategies />}
      {page === 'rewind' && <Rewind />}
      {page === 'analytics' && <Analytics />}
      {page === 'agents' && <Agents />}
    </div>
    )}
    <Notices />
  </>;
}
