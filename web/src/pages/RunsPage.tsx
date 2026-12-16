import { useCallback, useEffect, useMemo, useState, type CSSProperties, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import OverviewBand from '../components/OverviewBand';
import SplitWords from '../components/SplitWords';
import StatusMark from '../components/reactbits/StatusMark';
import { useAuth } from '../lib/auth';
import { listRuns, startConversation, type RunSummary } from '../lib/harness';
import { STATUS_LABEL, STATUS_MARK, fmtAgo, fmtDuration, fmtTokens, shortId } from '../lib/format';
import { useDocumentTitle, useNow } from '../lib/hooks';

type Filter = 'all' | 'running' | 'failed' | 'completed';

const matches = (run: RunSummary, filter: Filter) => {
  if (filter === 'all') return true;
  if (filter === 'running') return run.status === 'RUNNING' || run.status === 'IN_PROGRESS';
  if (filter === 'failed') {
    return run.status === 'FAILED' || run.status === 'INTERRUPTED' || run.status === 'CANCELLED';
  }
  return run.status === 'COMPLETED';
};

export default function RunsPage() {
  useDocumentTitle('Runs');

  const navigate = useNavigate();
  const auth = useAuth();
  const now = useNow(1000);
  const [filter, setFilter] = useState<Filter>('all');
  const [query, setQuery] = useState('');
  const [prompt, setPrompt] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [runs, setRuns] = useState<RunSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);

  const reload = useCallback(async () => {
    setLoadError(null);
    try {
      const next = await listRuns();
      setRuns(next);
    } catch (cause) {
      setLoadError(cause instanceof Error ? cause.message : 'Failed to load runs.');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void reload();
  }, [auth.email, reload]);

  const submitPrompt = async (event: FormEvent) => {
    event.preventDefault();
    const trimmed = prompt.trim();
    if (!trimmed || submitting) return;
    setSubmitting(true);
    setSubmitError(null);
    try {
      // A prompt from here opens a conversation and lands in it, so the next message has somewhere
      // to go instead of starting from nothing again.
      const { conversationId } = await startConversation(trimmed);
      setPrompt('');
      navigate(`/conversations/${conversationId}`);
    } catch (cause) {
      setSubmitError(cause instanceof Error ? cause.message : 'Failed to start run.');
      setSubmitting(false);
    }
  };

  const counts = useMemo(
    () => ({
      all: runs.length,
      running: runs.filter((r) => matches(r, 'running')).length,
      failed: runs.filter((r) => matches(r, 'failed')).length,
      completed: runs.filter((r) => matches(r, 'completed')).length
    }),
    [runs]
  );

  const visible = runs.filter((run) => {
    if (!matches(run, filter)) return false;
    if (!query.trim()) return true;
    const needle = query.trim().toLowerCase();
    return (
      run.title.toLowerCase().includes(needle) ||
      run.prompt.toLowerCase().includes(needle) ||
      run.runId.toLowerCase().includes(needle)
    );
  });

  const elapsedOf = (run: RunSummary) => {
    if (run.elapsedMs > 0) return run.elapsedMs;
    if (run.status === 'RUNNING' || run.status === 'IN_PROGRESS') return Math.max(0, now - run.startedAt);
    return 0;
  };

  const slowest = visible.reduce((max, run) => Math.max(max, elapsedOf(run)), 1);

  return (
    <div className="page">
      {!loading && !loadError && runs.length > 0 ? <OverviewBand runs={runs} now={now} /> : null}

      <div className="glass runs-panel">
        <div className="page-head">
          <div>
            <h1 className="display shine wipe">Runs</h1>
            <p className="page-head__sub">
              <SplitWords
                delay={140}
                text={
                  loading
                    ? 'Reading the run list from the harness.'
                    : `Everything the harness has done, newest first. ${counts.running} still going, ${counts.failed} gave up.`
                }
              />
            </p>
          </div>
          <div className="page-head__meta">
            <b>
              {visible.length}
              <span className="page-head__of"> / {counts.all}</span>
            </b>
            <span>shown · {counts.completed} finished clean</span>
          </div>
        </div>

        <form className="new-run" onSubmit={submitPrompt}>
          <input
            className="new-run__input"
            value={prompt}
            onChange={(event) => setPrompt(event.target.value)}
            placeholder="Ask the harness something. It opens a conversation you can keep typing into."
            aria-label="New run prompt"
            disabled={submitting}
          />
          <button className="new-run__btn" type="submit" disabled={submitting || !prompt.trim()}>
            {submitting ? 'starting…' : 'Run'}
          </button>
        </form>
        {submitError ? <div className="new-run__err">{submitError}</div> : null}

        <div className="toolbar">
          <div className="filters">
            {(['all', 'running', 'failed', 'completed'] as Filter[]).map((key) => (
              <button key={key} type="button" data-active={filter === key} onClick={() => setFilter(key)}>
                <span style={{ textTransform: 'capitalize' }}>{key}</span>
                <span className="count">{counts[key]}</span>
              </button>
            ))}
          </div>
          <input
            className="search"
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder="Filter by prompt or run id"
            aria-label="Filter runs"
            spellCheck={false}
          />
        </div>

        {loadError ? (
          <div className="state state--error" role="alert">
            <span className="eyebrow">Server</span>
            <p className="state__title">The run list did not come back.</p>
            <p className="state__text">{loadError}</p>
            <button
              type="button"
              className="state__btn swap"
              onClick={() => {
                setLoading(true);
                void reload();
              }}
            >
              <span className="swap__box">
                <span className="swap__a">Try again</span>
                <span className="swap__b">Try again</span>
              </span>
            </button>
          </div>
        ) : loading ? (
          <div className="runs">
            <div className="runs__head">
              <span>Run</span>
              <span>Status</span>
              <span className="r">Steps</span>
              <span className="r hide-md">Tokens</span>
              <span className="r">Elapsed</span>
              <span className="r hide-md">Started</span>
            </div>
            {Array.from({ length: 6 }, (_, index) => (
              <div className="row-skel" key={index} style={{ '--i': index } as CSSProperties} />
            ))}
          </div>
        ) : runs.length === 0 ? (
          <div className="state">
            <span className="eyebrow">Nothing yet</span>
            <p className="state__title">No run has been recorded on this machine.</p>
            <p className="state__text">
              Ask the harness something above. The run is stored under runs/ and shows up here within a second of the request.
            </p>
          </div>
        ) : (
          <div className="runs">
            <div className="runs__head">
              <span>Run</span>
              <span>Status</span>
              <span className="r">Steps</span>
              <span className="r hide-md">Tokens</span>
              <span className="r">Elapsed</span>
              <span className="r hide-md">Started</span>
            </div>

            {visible.map((run, index) => (
              <Link
                className="run-row stagger"
                key={run.runId}
                to={`/runs/${run.runId}`}
                title={run.prompt}
                style={{ '--i': Math.min(index, 12) } as CSSProperties}
              >
                <span className="run-row__id">
                  <span className="run-row__title">{run.title}</span>
                  <span className="run-row__sub">
                    <span>{shortId(run.runId)}</span>
                    {run.error ? <span className="run-row__err">{run.error}</span> : null}
                  </span>
                </span>

                <span className="run-row__status" data-status={run.status}>
                  <StatusMark status={STATUS_MARK[run.status]} size={11} strokeWidth={1.4} strike={false} />
                  {STATUS_LABEL[run.status]}
                </span>

                <span className="cell">
                  {run.steps}
                  <span className="cell--faint">/{run.maxSteps}</span>
                </span>
                <span className="cell hide-md">{fmtTokens(run.tokens)}</span>
                <span className="cell cell--time">
                  {fmtDuration(elapsedOf(run)) || '—'}
                  <i
                    className="cell__bar"
                    aria-hidden="true"
                    style={{ '--w': `${Math.max(4, (elapsedOf(run) / slowest) * 100)}%` } as CSSProperties}
                  />
                </span>
                <span className="cell cell--faint hide-md">{fmtAgo(run.startedAt, now)}</span>
              </Link>
            ))}

            {visible.length === 0 ? (
              <div className="runs__empty">
                <span className="eyebrow">No match</span>
                <span>Nothing here matches that filter and search.</span>
                <button
                  type="button"
                  className="runs__reset swap"
                  onClick={() => {
                    setFilter('all');
                    setQuery('');
                  }}
                >
                  <span className="swap__box">
                    <span className="swap__a">Show every run</span>
                    <span className="swap__b">Show every run</span>
                  </span>
                </button>
              </div>
            ) : null}
          </div>
        )}
      </div>
    </div>
  );
}
