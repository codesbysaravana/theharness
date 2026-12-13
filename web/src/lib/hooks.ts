import { useEffect, useRef, useState } from 'react';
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
 * Subscribes to one run. `undefined` while loading, `null` when the id is unknown.
 * A live run fills in over time; a finished run arrives in one update.
 */
export function useRun(runId: string | undefined): Run | null | undefined {
  const [run, setRun] = useState<Run | null | undefined>(undefined);
  const mounted = useRef(runId);

  useEffect(() => {
    if (!runId) {
      setRun(null);
      return;
    }
    if (mounted.current !== runId) {
      mounted.current = runId;
      setRun(undefined);
    }
    return subscribeRun(runId, setRun);
  }, [runId]);

  return run;
}
