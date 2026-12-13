import { useEffect, useMemo, useState } from 'react';
import { Link } from 'react-router-dom';
import StatusMark from '../components/reactbits/StatusMark';
import { MAX_TOOL_STEPS, MODEL, fetchBackendRuns, listRuns, type BackendRunSummary, type RunSummary } from '../lib/harness';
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

  const now = useNow(1000);
  const [filter, setFilter] = useState<Filter>('all');
  const [query, setQuery] = useState('');
  const [backendRuns, setBackendRuns] = useState<{ rows: BackendRunSummary[]; loadedAt: number } | null>(null);

  useEffect(() => {
    let active = true;
    fetchBackendRuns().then((rows) => {
      if (active && rows) {
        setBackendRuns({ rows, loadedAt: Date.now() });
      }
    });
    return () => {
      active = false;
    };
  }, []);

  const runs = useMemo(() => {
    const fixtureRuns = listRuns();
    if (!backendRuns || backendRuns.rows.length === 0) {
      return fixtureRuns;
    }
    const fixtureIds = new Set(fixtureRuns.map((r) => r.runId));
    const liveMapped: RunSummary[] = backendRuns.rows
      .filter((r) => !fixtureIds.has(r.run_id))
      .map((r) => ({
        runId: r.run_id,
        title: `Run ${shortId(r.run_id)}`,
        prompt: r.user_id ? `owner ${r.user_id}` : 'persisted harness run',
        status: r.status,
        model: MODEL,
        steps: r.step,
        maxSteps: MAX_TOOL_STEPS,
        tokens: 0,
        costUsd: 0,
        elapsedMs: 0,
        startedAt: backendRuns.loadedAt
      }));
    return [...liveMapped, ...fixtureRuns];
  }, [backendRuns]);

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
            <span className="mono">no runs match this filter</span>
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
          </div>
        ) : null}
      </div>
    </>
  );
}
