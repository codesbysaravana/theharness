import { useEffect, useState, type FormEvent } from 'react';
import { Navigate, useNavigate } from 'react-router-dom';
import Noise from '../components/reactbits/Noise';
import { restoreSession, signIn, signUp, useAuth } from '../lib/auth';
import { useDocumentTitle } from '../lib/hooks';

export default function SignInPage() {
  const auth = useAuth();
  const [mode, setMode] = useState<'signin' | 'signup'>('signin');
  const isSignUp = mode === 'signup';
  useDocumentTitle(isSignUp ? 'Create account' : 'Sign in');

  const navigate = useNavigate();
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [reveal, setReveal] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (auth.status === 'loading') {
      void restoreSession();
    }
  }, [auth.status]);

  if (auth.authenticated) {
    return <Navigate to="/runs" replace />;
  }

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const action = isSignUp ? signUp : signIn;
      await action(email.trim(), password);
      navigate('/runs');
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : isSignUp ? 'Sign-up failed.' : 'Sign-in failed.');
      setBusy(false);
    }
  };

  const toggleMode = () => {
    setError(null);
    setMode((prev) => (prev === 'signin' ? 'signup' : 'signin'));
  };

  return (
    <div className="signin">
      <div className="grain">
        <Noise opacity={0.02} size={1.1} blendMode="soft-light" fps={12} />
      </div>

      <div className="signin__mark">
        <span className="brand__dot" />
        theharness /console
      </div>

      <div className="signin__card">
        <div className="signin__brand">
          <span className="brand__dot" />
          <span>console auth</span>
        </div>

        <h1>{isSignUp ? 'Create account' : 'Sign in'}</h1>
        <p className="signin__sub">
          {isSignUp
            ? 'Provision a new account and Redis-backed JWT session.'
            : 'Sign in with your account to access runs and sandboxes.'}
        </p>

        <form onSubmit={submit} noValidate>
          <label className="field">
            <span className="field__label">Email</span>
            <input
              type="email"
              name="email"
              value={email}
              onChange={(event) => setEmail(event.target.value)}
              placeholder="admin@harness.local"
              autoComplete="username"
              spellCheck={false}
            />
          </label>

          <label className="field">
            <span className="field__label">Password</span>
            <span className="field__row">
              <input
                type={reveal ? 'text' : 'password'}
                name="password"
                value={password}
                onChange={(event) => setPassword(event.target.value)}
                autoComplete={isSignUp ? 'new-password' : 'current-password'}
              />
              <button
                type="button"
                className="field__reveal"
                onClick={() => setReveal((value) => !value)}
                aria-label={reveal ? 'Hide password' : 'Show password'}
              >
                {reveal ? 'hide' : 'show'}
              </button>
            </span>
          </label>

          {error ? (
            <div className="signin__error">
              <span className="chip chip--error">error</span>
              {error}
            </div>
          ) : null}

          <button className="btn btn--primary" type="submit" disabled={busy}>
            {busy ? (isSignUp ? 'creating account…' : 'signing in…') : isSignUp ? 'Create account' : 'Sign in'}
          </button>
        </form>

        <div className="signin__switch">
          <span>{isSignUp ? 'Already have an account?' : 'Need an account?'}</span>
          <button type="button" className="signin__switch-btn" onClick={toggleMode} disabled={busy}>
            {isSignUp ? 'Sign in' : 'Sign up'}
          </button>
        </div>

        <div className="signin__foot">
          <span>POST {isSignUp ? '/auth/signup' : '/auth/login'}</span>
          <span>jwt · redis session</span>
        </div>
      </div>
    </div>
  );
}
