import { useSyncExternalStore } from 'react';

export type AuthStatus = 'loading' | 'authenticated' | 'unauthenticated';

export interface AuthState {
  status: AuthStatus;
  authenticated: boolean;
  email: string | null;
}

interface AuthResponsePayload {
  token?: string;
  expiresIn?: number;
  error?: string;
}

/**
 * Access token lives strictly in JS memory.
 * The long-lived refresh token lives in an HttpOnly cookie managed by /auth/*.
 */
let accessToken: string | null = null;
let userEmail: string | null = null;
let status: AuthStatus = 'loading';
let refreshInFlight: Promise<boolean> | null = null;
let bootstrapPromise: Promise<boolean> | null = null;

let snapshot: AuthState = { status: 'loading', authenticated: false, email: null };
const listeners = new Set<() => void>();

function notify() {
  snapshot = { status, authenticated: accessToken !== null, email: userEmail };
  for (const listener of listeners) {
    listener();
  }
}

export function subscribeAuth(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function getAuthSnapshot(): AuthState {
  return snapshot;
}

export function useAuth(): AuthState {
  return useSyncExternalStore(subscribeAuth, getAuthSnapshot, getAuthSnapshot);
}

export function isAuthenticated(): boolean {
  return accessToken !== null;
}

export function clearAuth(): void {
  accessToken = null;
  userEmail = null;
  status = 'unauthenticated';
  notify();
}

function extractEmailFromJwt(token: string): string | null {
  try {
    const parts = token.split('.');
    if (parts.length !== 3) return null;
    const base64 = parts[1].replace(/-/g, '+').replace(/_/g, '/');
    const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4);
    const payload = JSON.parse(atob(padded)) as { sub?: unknown };
    return typeof payload.sub === 'string' ? payload.sub : null;
  } catch {
    return null;
  }
}

async function authenticate(endpoint: '/auth/login' | '/auth/signup', email: string, password: string): Promise<void> {
  if (!email || !password) {
    throw new Error('Enter your email and password.');
  }
  if (!email.includes('@')) {
    throw new Error('That does not look like an email address.');
  }

  const res = await fetch(endpoint, {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password })
  });

  const payload = (await parseJsonSafe(res)) as AuthResponsePayload | null;
  if (!res.ok || !payload?.token) {
    throw new Error(payload?.error || `Authentication failed (${res.status}).`);
  }

  accessToken = payload.token;
  userEmail = extractEmailFromJwt(payload.token) ?? email;
  status = 'authenticated';
  notify();
}

export function signIn(email: string, password: string): Promise<void> {
  return authenticate('/auth/login', email, password);
}

export function signUp(email: string, password: string): Promise<void> {
  return authenticate('/auth/signup', email, password);
}

export async function signOut(): Promise<void> {
  const token = accessToken;
  clearAuth();
  try {
    await fetch('/auth/logout', {
      method: 'POST',
      credentials: 'include',
      headers: token ? { Authorization: `Bearer ${token}` } : undefined
    });
  } catch {
    // Best-effort revocation; local in-memory access token is already cleared.
  }
}

export function restoreSession(): Promise<boolean> {
  if (accessToken !== null) {
    if (status !== 'authenticated') {
      status = 'authenticated';
      notify();
    }
    return Promise.resolve(true);
  }
  if (bootstrapPromise) {
    return bootstrapPromise;
  }
  bootstrapPromise = refreshAccessToken().finally(() => {
    bootstrapPromise = null;
  });
  return bootstrapPromise;
}

async function refreshAccessToken(): Promise<boolean> {
  if (refreshInFlight) {
    return refreshInFlight;
  }

  refreshInFlight = (async () => {
    try {
      const res = await fetch('/auth/refresh', {
        method: 'POST',
        credentials: 'include'
      });
      const payload = (await parseJsonSafe(res)) as AuthResponsePayload | null;
      if (!res.ok || !payload?.token) {
        clearAuth();
        return false;
      }
      accessToken = payload.token;
      userEmail = extractEmailFromJwt(payload.token) ?? userEmail;
      status = 'authenticated';
      notify();
      return true;
    } catch {
      clearAuth();
      return false;
    } finally {
      refreshInFlight = null;
    }
  })();

  return refreshInFlight;
}

/**
 * Attaches the in-memory Bearer token and refreshes once via the HttpOnly cookie on a 401.
 */
export async function authorizedFetch(input: RequestInfo | URL, init: RequestInit = {}): Promise<Response> {
  const send = (token: string | null) => {
    const headers = new Headers(init.headers);
    if (token) {
      headers.set('Authorization', `Bearer ${token}`);
    }
    return fetch(input, { ...init, headers });
  };

  const firstResponse = await send(accessToken);
  if (firstResponse.status !== 401) {
    return firstResponse;
  }

  const refreshed = await refreshAccessToken();
  if (!refreshed) {
    return firstResponse;
  }

  const retryResponse = await send(accessToken);
  if (retryResponse.status === 401) {
    clearAuth();
  }
  return retryResponse;
}

async function parseJsonSafe(res: Response): Promise<unknown> {
  try {
    return await res.json();
  } catch {
    return null;
  }
}
