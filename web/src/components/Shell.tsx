import { useEffect, useState } from 'react';
import { Link, NavLink, Navigate, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { useLenis } from 'lenis/react';
import Noise from './reactbits/Noise';
import { restoreSession, signOut, useAuth } from '../lib/auth';
import { usePageScroll } from '../lib/motion';

function ScrollReset() {
  const lenis = useLenis();
  const { pathname } = useLocation();

  useEffect(() => {
    lenis?.scrollTo(0, { immediate: true });
  }, [pathname, lenis]);

  return null;
}

export default function Shell() {
  const auth = useAuth();
  const navigate = useNavigate();
  const [healthy, setHealthy] = useState<boolean | null>(null);
  const { progress, scrolled } = usePageScroll();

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
            <span className="loader" aria-hidden="true">
              <i />
              <i />
              <i />
            </span>
            <span>Restoring your session…</span>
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

      <div className="aurora" aria-hidden="true">
        <div className="aurora__blob aurora__blob--a" />
        <div className="aurora__blob aurora__blob--b" />
        <div className="aurora__blob aurora__blob--c" />
      </div>
      <div className="grain">
        <Noise opacity={0.02} size={1.2} blendMode="soft-light" fps={12} />
      </div>

      <header className="topbar" data-scrolled={scrolled}>
        <span className="topbar__progress" style={{ transform: `scaleX(${progress})` }} aria-hidden="true" />
        <Link to="/conversations" className="brand">
          <img
            src="/brand/mark.svg"
            alt=""
            width={16}
            height={16}
            style={{ display: 'block', flex: 'none' }}
          />
          <span>Harness</span>
        </Link>

        <nav className="nav">
          <NavLink to="/conversations">Conversations</NavLink>
          <NavLink to="/runs">Runs</NavLink>
        </nav>

        <div className="topbar__right">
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
        <span>Every run is stored on this machine and read back from the harness.</span>
        <span className="footer__right">
          <span className="footer__dot" data-ok={healthy !== false} />
          {healthy === null ? 'Checking the harness' : healthy ? 'Harness reachable' : 'Harness not reachable'}
          <span className="footer__sep">·</span>
          live: /api/runs · sse
        </span>
      </footer>
    </div>
  );
}
