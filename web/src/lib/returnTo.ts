/** Where the console sends someone when it has no page of theirs to go back to. */
export const DEFAULT_AFTER_SIGN_IN = '/runs';

interface LocationLike {
  pathname?: unknown;
  search?: unknown;
  hash?: unknown;
}

interface ReturnState {
  from?: LocationLike | null;
}

/**
 * The page to open after sign-in.
 *
 * A deep link used to be thrown away by the auth gate: the shell redirected to /signin and the
 * sign-in screen always landed on /runs, so a link to one run opened the list instead. The gate now
 * passes the page it was asked for, and this turns that back into a path.
 *
 * Only a plain in-app path is honoured. Anything absolute, protocol-relative or containing a
 * backslash falls back to the runs list, so a crafted link cannot bounce someone off the console
 * with a valid session.
 */
export function afterSignIn(state: unknown): string {
  const from = (state as ReturnState | null | undefined)?.from;
  if (!from || typeof from.pathname !== 'string') {
    return DEFAULT_AFTER_SIGN_IN;
  }

  const path = from.pathname;
  if (!path.startsWith('/') || path.startsWith('//') || path.includes('\\')) {
    return DEFAULT_AFTER_SIGN_IN;
  }
  if (path === '/signin' || path.startsWith('/signin/')) {
    return DEFAULT_AFTER_SIGN_IN;
  }

  const search = typeof from.search === 'string' && from.search.startsWith('?') ? from.search : '';
  const hash = typeof from.hash === 'string' && from.hash.startsWith('#') ? from.hash : '';
  return `${path}${search}${hash}`;
}
