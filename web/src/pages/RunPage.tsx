import { useState, type CSSProperties } from 'react';
import { Link, useParams } from 'react-router-dom';
import Counter from '../components/reactbits/Counter';
import SplitWords from '../components/SplitWords';
import StatusMark from '../components/reactbits/StatusMark';
import TraceTree from '../components/TraceTree';
import { ResumeConflictError, SERVER, cancelRun, resumeRun } from '../lib/harness';
import { STATUS_LABEL, STATUS_MARK, fmtClock, fmtCost, fmtDate, fmtDuration, fmtTokens, shortId } from '../lib/format';
import { useDocumentTitle, useNow, useRunStream } from '../lib/hooks';
import { useScrollProgress, useSpringPointer } from '../lib/motion';

function RunSkeleton() {
  return (
    <div className="run">
      <div className="glass run-head">
        <div className="run-skeleton" aria-hidden="true">
          <div className="run-skeleton__bar" style={{ width: '42%', height: 34 }} />
          <div className="run-skeleton__bar" style={{ width: '62%' }} />
          <div className="run-skeleton__bar" style={{ width: '88%' }} />
        </div>
        <span className="run-skeleton__label">
          <span className="loader" aria-hidden="true">
            <i />
            <i />
            <i />
          </span>
          Loading this run…
        </span>
      </div>

      <div className="glass trace">
        <div className="trace-bar">
          <span className="trace-label">Trace</span>
          <span className="trace-state">reading</span>
        </div>
        <div className="trace-rows">
          {Array.from({ length: 6 }, (_, index) => (
            <div className="trace-skel" key={index} style={{ '--i': index } as CSSProperties} />
          ))}
        </div>
      </div>
    </div>
  );
}

export default function RunPage() {
  const { runId } = useParams();
  const [streamKey, setStreamKey] = useState(0);
  const [resuming, setResuming] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [resumeError, setResumeError] = useState<string | null>(null);
  const [needsRetryFlag, setNeedsRetryFlag] = useState(false);

  const { run, text: streamText, reasoning: streamReasoning } = useRunStream(runId, streamKey);
  const now = useNow(1000);
  const headRef = useSpringPointer<HTMLElement>({ spotlight: true });
  const { ref: traceRef, progress } = useScrollProgress<HTMLElement>();
  useDocumentTitle(run ? run.title : 'Run');

  if (run === undefined) return <RunSkeleton />;

  if (run === null) {
    return (
      <div className="run">
        <Link to="/runs" className="back">
          ← All runs
        </Link>
        <div className="glass notfound">
          <span className="eyebrow">Unknown id</span>
          <div className="notfound__code display shine wipe">No run</div>
          <p className="notfound__text">
            <SplitWords text={`Nothing came back for ${runId ?? 'that id'}. It may belong to another account.`} delay={120} />
          </p>
          <Link to="/runs" className="notfound__link swap">
            <span className="swap__box">
              <span className="swap__a">← All runs</span>
              <span className="swap__b">← All runs</span>
            </span>
          </Link>
        </div>
      </div>
    );
  }

  const events = run.events;
  const requests = events.filter((event) => event.kind === 'request' && !event.error);
  const tokens = requests.reduce((sum, event) => sum + (event.tokensIn ?? 0) + (event.tokensOut ?? 0), 0);
  const priced = requests.filter((event) => event.costUsd !== undefined);
  const cost = priced.reduce((sum, event) => sum + (event.costUsd ?? 0), 0);
  const elapsed = (run.endedAt ?? now) - run.startedAt;
  const live = run.status === 'RUNNING' || run.status === 'IN_PROGRESS';
  const canResume =
    run.status === 'FAILED' ||
    run.status === 'INTERRUPTED' ||
    run.status === 'CANCELLED' ||
    (run.status === 'RUNNING' && run.hasInterruptedTool);
  const showRetryOption = needsRetryFlag || Boolean(run.hasInterruptedTool);
  const latencies = events
    .filter((event) => event.kind === 'request' || event.kind === 'tool')
    .map((event) => event.latencyMs ?? 0);
  const peakLatency = Math.max(1, ...latencies);

  const handleCancel = async () => {
    if (!runId || cancelling) return;
    setCancelling(true);
    setResumeError(null);
    try {
      await cancelRun(runId);
      setStreamKey((k) => k + 1);
    } catch (cause) {
      setResumeError(cause instanceof Error ? cause.message : 'Cancel failed.');
    } finally {
      setCancelling(false);
    }
  };

  const handleResume = async (retryRunning: boolean) => {
    if (!runId || resuming) return;
    setResuming(true);
    setResumeError(null);
    try {
      await resumeRun(runId, retryRunning);
      setNeedsRetryFlag(false);
      setStreamKey((k) => k + 1);
    } catch (cause) {
      if (cause instanceof ResumeConflictError) {
        setNeedsRetryFlag(true);
      }
      setResumeError(cause instanceof Error ? cause.message : 'Resume failed.');
    } finally {
      setResuming(false);
    }
  };

  return (
    <div className="run">
      <Link to="/runs" className="back">
        ← All runs
      </Link>

      <section className="glass run-head spot" ref={headRef}>
        <div className="run-head__main">
          <h1 className="run-title display shine wipe">{run.title}</h1>

          <div className="run-meta">
            <span className="pill pill--status" data-status={run.status}>
              <StatusMark status={STATUS_MARK[run.status]} size={12} strokeWidth={1.4} strike={false} />
              <span className="run-meta__word">{STATUS_LABEL[run.status]}</span>
            </span>
            <span className="pill pill--mono">{fmtDuration(elapsed)}</span>
            {run.model ? <span className="pill pill--mono">{run.model}</span> : null}
            {run.containerId ? <span className="pill pill--mono">sandbox {shortId(run.containerId)}</span> : null}
            {run.conversationId ? (
              <Link className="pill pill--mono pill--link" to={`/conversations/${run.conversationId}`}>
                conversation {shortId(run.conversationId)} →
              </Link>
            ) : null}
            <span className="pill pill--mono run-meta__id">run {shortId(run.runId)}</span>
          </div>
        </div>

        <div className="run-head__side">
          {live || canResume ? (
            <div className="run-actions">
              {live ? (
                <button
                  type="button"
                  className="run-resume run-resume--retry"
                  onClick={() => void handleCancel()}
                  disabled={cancelling}
                >
                  {cancelling ? 'cancelling…' : 'Cancel'}
                </button>
              ) : null}
              {canResume ? (
                <button type="button" className="run-resume" onClick={() => void handleResume(false)} disabled={resuming}>
                  {resuming ? 'resuming…' : 'Resume'}
                </button>
              ) : null}
              {canResume && showRetryOption ? (
                <button
                  type="button"
                  className="run-resume run-resume--retry"
                  onClick={() => void handleResume(true)}
                  disabled={resuming}
                >
                  Retry interrupted tool
                </button>
              ) : null}
            </div>
          ) : null}

          {latencies.length > 2 ? (
            <div
              className="run-spark"
              role="img"
              aria-label={`Latency of each step in order: ${latencies.join(', ')} milliseconds`}
            >
              {latencies.map((ms, index) => (
                <span
                  className="run-spark__bar"
                  key={index}
                  style={{ '--h': `${Math.max(7, (ms / peakLatency) * 100)}%` } as CSSProperties}
                />
              ))}
            </div>
          ) : null}
        </div>
      </section>

      {resumeError ? <div className="run-action-err">{resumeError}</div> : null}

      <section className="glass request">
        <div className="request__head">
          <span className="request__label">What was asked</span>
          <span className="request__wire">
            POST {SERVER}/chat · {fmtDate(run.startedAt)} {fmtClock(run.startedAt)} · runs/{shortId(run.runId)}.json
          </span>
        </div>
        <p className="request__text">{run.prompt}</p>
      </section>

      <section className="glass trace" ref={traceRef}>
        <div className="trace-bar">
          <span className="trace-label">Trace</span>
          <span className="trace-state">
            {live ? (
              <>
                <span className="pulse" />
                streaming
              </>
            ) : (
              'final'
            )}
          </span>

          <div className="trace-metrics">
            <span className="metric">
              <span className="metric__k">events</span>
              <Counter value={events.length} fontSize={11.5} textColor="var(--text)" tabular />
            </span>
            <span className="metric">
              <span className="metric__k">tokens</span>
              <span className="metric__v">{fmtTokens(tokens)}</span>
            </span>
            {priced.length > 0 ? (
              <span className="metric">
                <span className="metric__k">cost</span>
                <span className="metric__v">{fmtCost(cost)}</span>
              </span>
            ) : null}
            <span className="metric">
              <span className="metric__k">elapsed</span>
              <span className="metric__v">{fmtDuration(elapsed)}</span>
            </span>
          </div>

          <span className="trace-bar__read" style={{ transform: `scaleX(${progress})` }} aria-hidden="true" />
        </div>

        {live && (streamText || streamReasoning) ? (
          <div className="live-output" aria-live="polite">
            <span className="live-output__label">
              <span className="pulse" />
              {streamText ? 'Model output, as it arrives' : 'Model reasoning, as it arrives'}
            </span>
            {streamReasoning ? <p className="live-output__reasoning">{streamReasoning}</p> : null}
            {streamText ? (
              <p className="live-output__text">
                {streamText}
                <span className="live-output__caret" aria-hidden="true" />
              </p>
            ) : null}
          </div>
        ) : null}

        <TraceTree events={events} response={run.finalResponse} error={run.error} live={live} />
      </section>
    </div>
  );
}
