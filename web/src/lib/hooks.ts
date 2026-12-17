import { useEffect, useState } from 'react';
import { subscribeRun, type Run, type StreamDelta } from './harness';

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
  return useRunStream(runId, refreshNonce).run;
}

export interface RunStream {
  run: Run | null | undefined;
  /** Model text of the call that is running right now, as far as it has streamed. Empty between calls. */
  text: string;
  /** Reasoning summary of that call, when the model sends one. */
  reasoning: string;
}

/** The run plus the model output of the call in flight. */
export function useRunStream(runId: string | undefined, refreshNonce = 0): RunStream {
  const [state, setState] = useState<{ key: string; run: Run | null | undefined; text: string; reasoning: string }>({
    key: '',
    run: undefined,
    text: '',
    reasoning: ''
  });

  const currentKey = runId ? `${runId}:${refreshNonce}` : '';

  useEffect(() => {
    if (!runId) {
      return;
    }
    return subscribeRun(
      runId,
      (next) => {
        setState((prev) => ({ key: currentKey, run: next, text: prev.key === currentKey ? prev.text : '', reasoning: prev.key === currentKey ? prev.reasoning : '' }));
      },
      (delta: StreamDelta | null) => {
        setState((prev) => {
          const base = prev.key === currentKey ? prev : { key: currentKey, run: undefined, text: '', reasoning: '' };
          if (delta === null) {
            return base.text || base.reasoning ? { ...base, text: '', reasoning: '' } : base;
          }
          return delta.kind === 'reasoning'
            ? { ...base, reasoning: base.reasoning + delta.text }
            : { ...base, text: base.text + delta.text };
        });
      }
    );
  }, [runId, currentKey]);

  if (!runId) {
    return { run: null, text: '', reasoning: '' };
  }
  return state.key === currentKey
    ? { run: state.run, text: state.text, reasoning: state.reasoning }
    : { run: undefined, text: '', reasoning: '' };
}
