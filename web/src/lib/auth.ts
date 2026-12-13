import { useSyncExternalStore } from 'react';

export interface AuthState {
  authenticated: boolean;
  email: string | null;
}

interface AuthResponsePayload {
  token?: string;
  refreshToken?: string;
  expiresIn?: number;
  error?: string;
}

/**
 * In-memory token store only (never persisted to localStorage or sessionStorage).
 */
let accessToken: string | null = null;
let refreshToken: string | null = null;
let userEmail: string | null = null;
let refreshInFlight: Promise<boolean> | null = null;

let snapshot: AuthState = { authenticated: false, email: null };
const listeners = new Set<() => void>();

function notify() {
  snapshot = { authenticated: accessToken !== null, email: userEmail };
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
  refreshToken = null;
  userEmail = null;
  notify();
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
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password })
  });

  const payload = (await parseJsonSafe(res)) as AuthResponsePayload | null;
  if (!res.ok || !payload?.token) {
    throw new Error(payload?.error || `Authentication failed (${res.status}).`);
  }

  accessToken = payload.token;
  refreshToken = payload.refreshToken ?? null;
  userEmail = email;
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
  if (!token) {
    return;
  }
  try {
    await fetch('/auth/logout', {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` }
    });
  } catch {
    // Best-effort revocation; local in-memory credentials are already cleared.
  }
}

async function refreshAccessToken(): Promise<boolean> {
  if (!refreshToken) {
    clearAuth();
    return false;
  }
  if (refreshInFlight) {
    return refreshInFlight;
  }

  const currentRefreshToken = refreshToken;
  refreshInFlight = (async () => {
    try {
      const res = await fetch('/auth/refresh', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ refreshToken: currentRefreshToken })
      });
      const payload = (await parseJsonSafe(res)) as AuthResponsePayload | null;
      if (!res.ok || !payload?.token) {
        clearAuth();
        return false;
      }
      accessToken = payload.token;
      refreshToken = payload.refreshToken ?? currentRefreshToken;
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
 * Attaches the in-memory Bearer token and refreshes once on a 401 before retrying.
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
