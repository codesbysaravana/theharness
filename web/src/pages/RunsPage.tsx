import { useCallback, useEffect, useMemo, useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import StatusMark from '../components/reactbits/StatusMark';
import { useAuth } from '../lib/auth';
import { listRuns, startRun, type RunSummary } from '../lib/harness';
import { STATUS_LABEL, STATUS_MARK, fmtAgo, fmtCost, fmtDuration, fmtTokens, shortId } from '../lib/format';
import { useDocumentTitle, useNow } from '../lib/hooks';

type Filter = 'all' | 'running' | 'failed' | 'completed';

const matches = (run: RunSummary, filter: Filter) => {
  if (filter === 'all') return true;
  if (filter === 'running') return run.status === 'RUNNING' || run.status === 'IN_PROGRESS';
  if (filter === 'failed') return run.status === 'FAILED';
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
      const result = await startRun(trimmed);
      setPrompt('');
      navigate(`/runs/${result.runId}`);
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

  const totalCost = runs.reduce((sum, run) => sum + run.costUsd, 0);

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

  return (
    <>
      <div className="page-head">
        <h1>Runs</h1>
        <div className="page-head__meta">
          {counts.all} runs · {counts.running} running · {counts.failed} failed · {fmtCost(totalCost)} total
        </div>
      </div>

      <form className="new-run" onSubmit={submitPrompt}>
        <input
          className="new-run__input"
          value={prompt}
          onChange={(event) => setPrompt(event.target.value)}
          placeholder="new run prompt → POST /api/chat"
          aria-label="New run prompt"
          disabled={submitting}
        />
        <button className="new-run__btn" type="submit" disabled={submitting || !prompt.trim()}>
          {submitting ? 'starting…' : 'Run'}
        </button>
      </form>
      {submitError ? <div className="new-run__err">{submitError}</div> : null}
      {loadError ? <div className="new-run__err">{loadError}</div> : null}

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
          placeholder="filter by prompt or run id"
          aria-label="Filter runs"
          spellCheck={false}
        />
      </div>

      <div className="runs">
        <div className="runs__head">
          <span>Run</span>
          <span>Status</span>
          <span className="r">Steps</span>
          <span className="r hide-md">Tokens</span>
          <span className="r hide-md">Cost</span>
          <span className="r">Elapsed</span>
          <span className="r hide-md">Started</span>
        </div>

        {visible.map((run) => (
          <Link className="run-row" key={run.runId} to={`/runs/${run.runId}`} title={run.prompt}>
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
            <span className="cell cell--dim hide-md">{fmtCost(run.costUsd)}</span>
            <span className="cell">{fmtDuration(run.elapsedMs)}</span>
            <span className="cell cell--faint hide-md">{fmtAgo(run.startedAt, now)}</span>
          </Link>
        ))}

        {visible.length === 0 ? (
          <div className="runs__empty">
            <span className="mono">
              {loading
                ? 'loading runs…'
                : runs.length === 0
                  ? 'no runs for this account yet'
                  : 'no runs match this filter'}
            </span>
            {runs.length > 0 ? (
              <button
                type="button"
                className="runs__reset"
                onClick={() => {
                  setFilter('all');
                  setQuery('');
                }}
              >
                clear filters
              </button>
            ) : null}
          </div>
        ) : null}
      </div>
    </>
  );
}
