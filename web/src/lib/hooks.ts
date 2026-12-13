import { useEffect, useState } from 'react';
import { subscribeRun, type Run } from './harness';

const SUFFIX = 'theharness console';

/** Current time, refreshed on an interval so elapsed and "ago" stay honest. */
export function useNow(intervalMs = 1000): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), intervalMs);
    return () => window.clearInterval(id);
  }, [intervalMs]);
  return now;
}

/** `Runs · theharness console`. One line, per route. */
export function useDocumentTitle(title: string) {
  useEffect(() => {
    document.title = title ? `${title} · ${SUFFIX}` : SUFFIX;
  }, [title]);
}

/**
 * Subscribes to one run over live SSE. `undefined` while loading, `null` when unknown/forbidden.
 */
export function useRun(runId: string | undefined, refreshNonce = 0): Run | null | undefined {
  const [state, setState] = useState<{ key: string; run: Run | null | undefined }>({
    key: '',
    run: undefined
  });

  const currentKey = runId ? `${runId}:${refreshNonce}` : '';

  useEffect(() => {
    if (!runId) {
      return;
    }
    return subscribeRun(runId, (next) => {
      setState({ key: currentKey, run: next });
    });
  }, [runId, currentKey]);

  if (!runId) {
    return null;
  }
  return state.key === currentKey ? state.run : undefined;
}
