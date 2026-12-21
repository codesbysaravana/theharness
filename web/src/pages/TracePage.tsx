import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import {
  getRun,
  getRunTiming,
  listFailures,
  listRuns,
  subscribeRun,
  type FailedRun,
  type Run,
  type RunStatus,
  type RunSummary,
  type RunTiming,
  type TraceEvent
} from '../lib/harness';
import { fmtAgo, fmtClock, fmtCost, fmtDuration, fmtTokens } from '../lib/format';

type Tab = 'trace' | 'errors';

const LIVE: RunStatus[] = ['IN_PROGRESS', 'RUNNING'];

/** One event as a bar on a time axis: a call that took time, or a point that took none. */
interface Span {
  event: TraceEvent;
  start: number;
  end: number;
  /** True when the event carried no duration of its own, so it is a moment rather than a bar. */
  instant: boolean;
  /** Millis between the end of the previous span and this one, which nothing in the run accounts for. */
  gapMs: number;
}

interface Split {
  spans: Span[];
  from: number;
  to: number;
  modelMs: number;
  toolMs: number;
  otherMs: number;
  harnessMs: number;
}

/**
 * Where a run's time went, read off its own timeline.
 *
 * Every event carries the moment it was made. The ones that measured something (a model call, a tool
 * call) also carry how long it took, so the work they cover starts that much earlier. Whatever is left
 * between one event's end and the next one's start is the harness itself: the loop, the store, the
 * socket. That is the number nobody could see before, and it is why this view exists.
 */
function split(run: Run): Split {
  const events = run.events.filter((event) => typeof event.ts === 'number');
  const spans: Span[] = events
    .map((event) => {
      const end = event.ts as number;
      const duration = Math.max(0, event.latencyMs ?? 0);
      return { event, start: end - duration, end, instant: duration === 0, gapMs: 0 };
    })
    .sort((a, b) => a.start - b.start || a.end - b.end);

  let cursor: number | null = null;
  for (const span of spans) {
    if (cursor !== null && span.start > cursor) {
      span.gapMs = span.start - cursor;
    }
    cursor = cursor === null ? span.end : Math.max(cursor, span.end);
  }

  const from = spans.length ? spans[0].start : run.startedAt;
  const to = spans.length ? Math.max(...spans.map((span) => span.end)) : run.endedAt ?? run.startedAt;
  let modelMs = 0;
  let toolMs = 0;
  let otherMs = 0;
  for (const span of spans) {
    const duration = span.end - span.start;
    if (span.event.kind === 'request') {
      modelMs += duration;
    } else if (span.event.kind === 'tool') {
      toolMs += duration;
    } else if (duration > 0) {
      otherMs += duration;
    }
  }
  const covered = spans.reduce((total, span) => total + (span.end - span.start), 0);
  const harnessMs = Math.max(0, to - from - covered);
  return { spans, from, to, modelMs, toolMs, otherMs, harnessMs };
}

function statusTone(status: RunStatus): string {
  switch (status) {
    case 'COMPLETED':
      return 'ok';
    case 'FAILED':
      return 'bad';
    case 'CANCELLED':
    case 'INTERRUPTED':
      return 'warn';
    default:
      return 'live';
  }
}

function barTone(event: TraceEvent): string {
  switch (event.kind) {
    case 'request':
      return 'model';
    case 'tool':
      return 'tool';
    case 'sandbox':
      return 'sandbox';
    case 'error':
      return 'bad';
    case 'stdout':
      return 'quiet';
    default:
      return 'plain';
  }
}

function labelOf(event: TraceEvent): string {
  if (event.kind === 'stdout') return 'stdout';
  return event.label || event.kind;
}

export default function TracePage() {
  const [params, setParams] = useSearchParams();
  const tab: Tab = params.get('tab') === 'errors' ? 'errors' : 'trace';
  const selectedId = params.get('run');

  const [runs, setRuns] = useState<RunSummary[]>([]);
  const [failures, setFailures] = useState<FailedRun[]>([]);
  const [run, setRun] = useState<Run | null>(null);
  const [timing, setTiming] = useState<RunTiming>({});
  const [openStack, setOpenStack] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [now, setNow] = useState(Date.now());
  const selectedRef = useRef<string | null>(null);

  const loadLists = useCallback(async () => {
    try {
      const [recent, failed] = await Promise.all([listRuns(50), listFailures(50)]);
      setRuns(recent);
      setFailures(failed);
      setError(null);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not load runs.');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadLists();
    const timer = setInterval(() => void loadLists(), 15_000);
    return () => clearInterval(timer);
  }, [loadLists]);

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, []);

  // The run in the address bar is the one on screen: a link to a failure opens the same run.
  useEffect(() => {
    if (!selectedId) {
      setRun(null);
      setTiming({});
      selectedRef.current = null;
      return;
    }
    if (selectedRef.current === selectedId) {
      return;
    }
    selectedRef.current = selectedId;
    let cancelled = false;
    void (async () => {
      const [detail, figures] = await Promise.all([getRun(selectedId), getRunTiming(selectedId)]);
      if (cancelled) return;
      setRun(detail);
      setTiming(figures);
    })();
    return () => {
      cancelled = true;
    };
  }, [selectedId]);

  // While the run is still going, the same stream the run page uses keeps this view current.
  useEffect(() => {
    if (!selectedId) return;
    if (run && !LIVE.includes(run.status)) return;
    const unsubscribe = subscribeRun(selectedId, (update) => {
      if (update) {
        setRun(update);
      }
    });
    return unsubscribe;
  }, [selectedId, run?.status]);

  const splitView = useMemo(() => (run ? split(run) : null), [run]);
  const live = run ? LIVE.includes(run.status) : false;

  const choose = (runId: string, nextTab: Tab = tab) => {
    setParams({ tab: nextTab, run: runId });
  };

  const total = splitView ? Math.max(1, splitView.to - splitView.from) : 1;
  const wall = run?.endedAt && run.startedAt ? run.endedAt - run.startedAt : live ? now - (run?.startedAt ?? now) : 0;

  return (
    <div className="trace">
      <header className="trace__head">
        <div>
          <h1>Trace</h1>
          <p className="trace__sub">
            Where a run's time went, and the exception behind every run that died. Live while a run is
            going.
          </p>
        </div>
        <div className="trace__tabs" role="tablist">
          <button
            type="button"
            role="tab"
            aria-selected={tab === 'trace'}
            className={tab === 'trace' ? 'is-on' : undefined}
            onClick={() => setParams(selectedId ? { tab: 'trace', run: selectedId } : { tab: 'trace' })}
          >
            Trace
            <span className="trace__count">{runs.length}</span>
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === 'errors'}
            className={tab === 'errors' ? 'is-on' : undefined}
            onClick={() => setParams(selectedId ? { tab: 'errors', run: selectedId } : { tab: 'errors' })}
          >
            Errors
            <span className={failures.length ? 'trace__count trace__count--bad' : 'trace__count'}>
              {failures.length}
            </span>
          </button>
        </div>
      </header>

      {error ? <p className="trace__error">{error}</p> : null}

      <div className="trace__body">
        <aside className="trace__rail" aria-label={tab === 'trace' ? 'Recent runs' : 'Failed runs'}>
          {loading ? <p className="trace__muted">Loading…</p> : null}

          {tab === 'trace'
            ? runs.map((item) => (
                <button
                  key={item.runId}
                  type="button"
                  className={item.runId === selectedId ? 'trace__row is-on' : 'trace__row'}
                  onClick={() => choose(item.runId)}
                >
                  <span className={`dot dot--${statusTone(item.status)}`} aria-hidden="true" />
                  <span className="trace__row-main">
                    <span className="trace__row-title">{item.title}</span>
                    <span className="trace__row-meta">
                      {item.status.toLowerCase()} · {item.steps} {item.steps === 1 ? 'step' : 'steps'} ·{' '}
                      {fmtAgo(item.startedAt, now)}
                    </span>
                  </span>
                  <span className="trace__row-time">{fmtDuration(item.elapsedMs)}</span>
                </button>
              ))
            : failures.map((item) => {
                const open = openStack === item.runId;
                return (
                  <div key={item.runId} className={item.runId === selectedId ? 'trace__fail is-on' : 'trace__fail'}>
                    <button
                      type="button"
                      className="trace__row"
                      onClick={() => {
                        choose(item.runId, 'errors');
                        setOpenStack(open ? null : item.runId);
                      }}
                    >
                      <span className="dot dot--bad" aria-hidden="true" />
                      <span className="trace__row-main">
                        <span className="trace__row-title">
                          {item.failure?.exception?.replace(/^.*\./, '') ?? item.title}
                        </span>
                        <span className="trace__row-meta">
                          {item.failure?.message || item.error || 'no message'} · {fmtAgo(item.startedAt, now)}
                        </span>
                      </span>
                    </button>
                    {open ? (
                      <div className="trace__stack">
                        <div className="trace__stack-head">
                          <span>
                            {item.failure?.exception ?? 'unknown'} · {item.failure?.kind ?? 'internal'}
                            {item.failure?.step ? ` · step ${item.failure.step}` : ''}
                          </span>
                          <Link to={`/runs/${item.runId}`}>open run</Link>
                        </div>
                        <pre>{item.failure?.stackTrace ?? 'This run failed before the harness kept a stack trace.'}</pre>
                      </div>
                    ) : null}
                  </div>
                );
              })}

          {!loading && tab === 'trace' && runs.length === 0 ? (
            <p className="trace__muted">No runs yet. Start one and it shows up here.</p>
          ) : null}
          {!loading && tab === 'errors' && failures.length === 0 ? (
            <p className="trace__muted">Nothing has failed. That is the good case.</p>
          ) : null}
        </aside>

        <section className="trace__main">
          {!run ? (
            <p className="trace__muted trace__empty">
              Pick a run on the left{tab === 'errors' ? ', or open a failure to see its stack trace' : ''}.
            </p>
          ) : (
            <>
              <div className="trace__title">
                <div>
                  <h2>{run.title}</h2>
                  <p className="trace__row-meta">
                    {run.runId} · started {fmtClock(run.startedAt)} ·{' '}
                    <span className={`tone tone--${statusTone(run.status)}`}>{run.status.toLowerCase()}</span>
                    {live ? <span className="trace__live">live</span> : null}
                  </p>
                </div>
                <Link className="trace__link" to={`/runs/${run.runId}`}>
                  full run page
                </Link>
              </div>

              <div className="trace__cards">
                <div className="card">
                  <span className="card__label">wall clock</span>
                  <span className="card__value">{fmtDuration(wall)}</span>
                  <span className="card__note">
                    {timing.startupMs ? `sandbox startup ${fmtDuration(timing.startupMs)}` : 'no sandbox used'}
                  </span>
                </div>
                <div className="card">
                  <span className="card__label">model wait</span>
                  <span className="card__value">{fmtDuration(splitView?.modelMs)}</span>
                  <span className="card__note">
                    {splitView && total ? `${Math.round((splitView.modelMs / total) * 100)}% of the trace` : '—'}
                  </span>
                </div>
                <div className="card">
                  <span className="card__label">tool calls</span>
                  <span className="card__value">{fmtDuration(splitView?.toolMs)}</span>
                  <span className="card__note">
                    {run.events.filter((event) => event.kind === 'tool').length} calls
                  </span>
                </div>
                <div className="card">
                  <span className="card__label">harness overhead</span>
                  <span className="card__value">{fmtDuration(splitView?.harnessMs)}</span>
                  <span className="card__note">the gaps between the calls</span>
                </div>
                <div className="card">
                  <span className="card__label">tokens</span>
                  <span className="card__value">{fmtTokens(run.events.reduce((n, e) => n + (e.tokensIn ?? 0) + (e.tokensOut ?? 0), 0))}</span>
                  <span className="card__note">{fmtCost(run.events.reduce((n, e) => n + (e.costUsd ?? 0), 0)) || 'no cost figure'}</span>
                </div>
              </div>

              {run.failure ? (
                <div className="trace__failure">
                  <div className="trace__stack-head">
                    <span>
                      {run.failure.exception} · {run.failure.kind ?? 'internal'}
                      {run.failure.message ? ` · ${run.failure.message}` : ''}
                    </span>
                    <Link to={`/runs/${run.runId}`}>open run</Link>
                  </div>
                  <pre>{run.failure.stackTrace ?? 'No stack trace was kept for this failure.'}</pre>
                </div>
              ) : null}

              <ol className="trace__waterfall">
                {splitView?.spans.map((span) => {
                  const left = ((span.start - splitView.from) / total) * 100;
                  const width = Math.max(span.instant ? 0.6 : 0.4, ((span.end - span.start) / total) * 100);
                  return (
                    <li key={span.event.id} className="trace__event">
                      <div className="trace__event-head">
                        <span className={`trace__kind trace__kind--${barTone(span.event)}`}>{span.event.kind}</span>
                        <span className="trace__event-label">{labelOf(span.event)}</span>
                        {span.event.meta && span.event.kind !== 'stdout' ? (
                          <span className="trace__event-meta">{span.event.meta}</span>
                        ) : null}
                        <span className="trace__event-time">
                          {span.instant ? fmtClock(span.end) : fmtDuration(span.end - span.start)}
                        </span>
                      </div>
                      <div className="trace__track">
                        {span.gapMs > 0 ? (
                          <span
                            className="trace__gap"
                            style={{
                              left: `${((span.start - span.gapMs - splitView.from) / total) * 100}%`,
                              width: `${(span.gapMs / total) * 100}%`
                            }}
                            title={`harness overhead ${fmtDuration(span.gapMs)}`}
                          />
                        ) : null}
                        <span
                          className={`trace__bar trace__bar--${barTone(span.event)}`}
                          style={{ left: `${left}%`, width: `${width}%` }}
                          title={`${labelOf(span.event)} · ${fmtDuration(span.end - span.start)}`}
                        />
                      </div>
                    </li>
                  );
                })}
              </ol>

              {splitView && splitView.spans.length === 0 ? (
                <p className="trace__muted">This run has no timed events yet.</p>
              ) : null}
            </>
          )}
        </section>
      </div>
    </div>
  );
}
