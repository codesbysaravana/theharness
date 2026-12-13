import { useEffect, useState } from 'react';
import { Link, NavLink, Navigate, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { useLenis } from 'lenis/react';
import Noise from './reactbits/Noise';
import { restoreSession, signOut, useAuth } from '../lib/auth';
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
  const auth = useAuth();
  const navigate = useNavigate();
  const [healthy, setHealthy] = useState<boolean | null>(null);

  useEffect(() => {
    if (auth.status === 'loading') {
      void restoreSession();
    }
  }, [auth.status]);

  useEffect(() => {
    let active = true;
    fetch('/api/health')
      .then((res) => {
        if (active) setHealthy(res.ok);
      })
      .catch(() => {
        if (active) setHealthy(false);
      });
    return () => {
      active = false;
    };
  }, []);

  if (auth.status === 'loading') {
    return (
      <div className="shell">
        <main className="main">
          <div className="run-loading">
            <span className="mono">restoring session…</span>
          </div>
        </main>
      </div>
    );
  }

  if (!auth.authenticated) {
    return <Navigate to="/signin" replace />;
  }

  const handleSignOut = async () => {
    await signOut();
    navigate('/signin', { replace: true });
  };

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
            {SERVER} {healthy === false ? 'offline' : 'ok'}
          </span>
          <span className="admin">{auth.email ?? 'signed in'}</span>
          <button type="button" className="signout" onClick={handleSignOut}>
            Sign out
          </button>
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
