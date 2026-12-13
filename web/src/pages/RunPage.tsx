import { Link, useParams } from 'react-router-dom';
import Counter from '../components/reactbits/Counter';
import StatusMark from '../components/reactbits/StatusMark';
import TraceTree from '../components/TraceTree';
import { SERVER } from '../lib/harness';
import { STATUS_LABEL, STATUS_MARK, fmtClock, fmtDate, fmtDuration, shortId } from '../lib/format';
import { useDocumentTitle, useNow, useRun } from '../lib/hooks';

function RunSkeleton() {
  return (
    <div className="run">
      <div className="run-skeleton" aria-hidden="true">
        <div className="run-skeleton__bar" style={{ width: '34%' }} />
        <div className="run-skeleton__bar" style={{ width: '52%', animationDelay: '120ms' }} />
        <div className="run-skeleton__bar" style={{ width: '88%', animationDelay: '240ms' }} />
        <div className="run-skeleton__bar" style={{ width: '72%', animationDelay: '360ms' }} />
      </div>
      <span className="run-skeleton__label">loading run…</span>
    </div>
  );
}

export default function RunPage() {
  const { runId } = useParams();
  const run = useRun(runId);
  const now = useNow(1000);
  useDocumentTitle(run ? run.title : 'Run');

  if (run === undefined) return <RunSkeleton />;

  if (run === null) {
    return (
      <div className="run">
        <Link to="/runs" className="back">
          ← runs
        </Link>
        <div className="run-loading">
          <span className="mono">no run with id {runId}</span>
          <br />
          <br />
          <Link to="/runs" className="notfound__link">
            ← back to runs
          </Link>
        </div>
      </div>
    );
  }

  const events = run.events;
  const requests = events.filter((event) => event.kind === 'request' && !event.error);
  const tokens = requests.reduce((sum, event) => sum + (event.tokensIn ?? 0) + (event.tokensOut ?? 0), 0);
  const cost = requests.reduce((sum, event) => sum + (event.costUsd ?? 0), 0);
  const elapsed = (run.endedAt ?? now) - run.startedAt;
  const live = run.status === 'RUNNING' || run.status === 'IN_PROGRESS';

  return (
    <div className="run">
      <Link to="/runs" className="back">
        ← runs
      </Link>

      <h1 className="run-title">{run.title}</h1>

      <div className="run-meta">
        <StatusMark status={STATUS_MARK[run.status]} size={12} strokeWidth={1.4} strike={false} />
        <span className="run-meta__word">{STATUS_LABEL[run.status]}</span>
        <span className="sep">·</span>
        <span className="mono">{fmtDuration(elapsed)}</span>
        <span className="sep">·</span>
        <span className="mono">{run.model}</span>
        <span className="sep">·</span>
        <span className="run-meta__id">run {run.runId}</span>
      </div>

      <section className="request">
        <div className="request__head">
          <span className="trace-label">[ request ]</span>
          <span className="request__wire">
            POST {SERVER}/chat · {fmtDate(run.startedAt)} {fmtClock(run.startedAt)} · runs/{shortId(run.runId)}.json
          </span>
        </div>
        <p className="request__text">{run.prompt}</p>
      </section>

      <section className="trace">
        <div className="trace-bar">
          <span className="trace-label">[ trace ]</span>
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
              <Counter value={tokens} fontSize={11.5} textColor="var(--text)" tabular />
            </span>
            <span className="metric">
              <span className="metric__k">cost</span>
              <Counter value={cost} decimals={6} prefix="$" fontSize={11.5} textColor="var(--text)" tabular />
            </span>
            <span className="metric">
              <span className="metric__k">elapsed</span>
              <span className="metric__v">{fmtDuration(elapsed)}</span>
            </span>
          </div>
        </div>

        <TraceTree events={events} response={run.finalResponse} error={run.error} live={live} />
      </section>
    </div>
  );
}
