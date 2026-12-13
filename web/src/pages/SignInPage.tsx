import { useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import Noise from '../components/reactbits/Noise';
import { SERVER, signIn } from '../lib/harness';
import { useDocumentTitle } from '../lib/hooks';

export default function SignInPage() {
  useDocumentTitle('Sign in');

  const navigate = useNavigate();
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [reveal, setReveal] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await signIn(email.trim(), password);
      navigate('/runs');
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : 'Sign-in failed.');
      setBusy(false);
    }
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
          <span>admin console</span>
        </div>

        <h1>Sign in</h1>
        <p className="signin__sub">One account, provisioned with the server. No self-signup.</p>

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
                autoComplete="current-password"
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
            {busy ? 'signing in…' : 'Sign in'}
          </button>
        </form>

        <div className="signin__foot">
          <span>POST {SERVER}/login</span>
          <span>jwt · redis session</span>
        </div>
      </div>
    </div>
  );
}
