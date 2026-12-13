import { useEffect } from 'react';
import { Link, NavLink, Outlet, useLocation } from 'react-router-dom';
import { useLenis } from 'lenis/react';
import Noise from './reactbits/Noise';
import { MAX_TOOL_STEPS, MODEL, SERVER } from '../lib/harness';

function ScrollReset() {
  const lenis = useLenis();
  const { pathname } = useLocation();

  useEffect(() => {
    lenis?.scrollTo(0, { immediate: true });
  }, [pathname, lenis]);

  return null;
}

const STACK = ['agenthandler', 'java 21', 'netty 4.2.21', MODEL, `max ${MAX_TOOL_STEPS} tool steps`, 'runs/ file store'];

export default function Shell() {
  return (
    <div className="shell">
      <ScrollReset />
      <div className="grain">
        <Noise opacity={0.022} size={1.2} blendMode="soft-light" fps={12} />
      </div>

      <header className="topbar">
        <Link to="/runs" className="brand">
          <span className="brand__dot" />
          <span>theharness</span>
          <span className="brand__path">/console</span>
        </Link>

        <nav className="nav">
          <NavLink to="/runs">Runs</NavLink>
        </nav>

        <div className="topbar__right">
          <span className="health">
            <span className="health__dot" />
            {SERVER} ok
          </span>
          <span className="admin">admin@harness.local</span>
          <Link to="/signin" className="signout">
            Sign out
          </Link>
        </div>
      </header>

      <main className="main">
        <Outlet />
      </main>

      <footer className="footer">
        {STACK.map((item, i) => (
          <span key={item} style={{ display: 'contents' }}>
            <span>{item}</span>
            {i < STACK.length - 1 ? <span className="sep">·</span> : null}
          </span>
        ))}
        <span className="footer__right">fixtures: web/src/lib/harness.ts</span>
      </footer>
    </div>
  );
}
