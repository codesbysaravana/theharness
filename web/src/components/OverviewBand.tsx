import { useMemo, type CSSProperties, type ReactNode } from 'react';
import type { RunSummary } from '../lib/harness';
import { fmtCompact, fmtDate, fmtDuration, fmtPct, fmtTokens } from '../lib/format';
import { useCountUp, useReveal, useSpringPointer } from '../lib/motion';

const DAY = 86_400_000;
const WINDOW_DAYS = 14;

const dayFloor = (ts: number) => {
  const date = new Date(ts);
  date.setHours(0, 0, 0, 0);
  return date.getTime();
};

const quantile = (sorted: number[], q: number) => {
  if (sorted.length === 0) return 0;
  const position = (sorted.length - 1) * q;
  const low = Math.floor(position);
  const high = Math.ceil(position);
  return sorted[low] + (sorted[high] - sorted[low]) * (position - low);
};

function Num({ value, format }: { value: number; format: (n: number) => string }) {
  const shown = useCountUp(value);
  return <>{format(shown)}</>;
}

function Stat({ label, value, hint }: { label: string; value: ReactNode; hint?: string }) {
  return (
    <div className="stat">
      <span className="stat__k">{label}</span>
      <span className="stat__v">{value}</span>
      {hint ? <span className="stat__h">{hint}</span> : null}
    </div>
  );
}

type Props = { runs: RunSummary[]; now: number };

/**
 * What the whole run history adds up to. Every figure is counted from the runs
 * the server just returned, so the band cannot drift from the table below it.
 * Fields the backend does not send (cost per run, tool-call counts) are simply
 * not shown.
 */
export default function OverviewBand({ runs, now }: Props) {
  const { ref: revealRef, revealed } = useReveal<HTMLDivElement>({ onScroll: true });
  const spotRef = useSpringPointer<HTMLElement>({ spotlight: true });

  const totals = useMemo(() => {
    const completed = runs.filter((run) => run.status === 'COMPLETED');
    const failed = runs.filter(
      (run) => run.status === 'FAILED' || run.status === 'INTERRUPTED' || run.status === 'CANCELLED'
    );
    const live = runs.filter((run) => run.status === 'RUNNING' || run.status === 'IN_PROGRESS');
    const settled = runs.filter(
      (run) =>
        run.status === 'COMPLETED' ||
        run.status === 'FAILED' ||
        run.status === 'INTERRUPTED' ||
        run.status === 'CANCELLED'
    );
    const durations = settled
      .map((run) => run.elapsedMs)
      .filter((ms) => ms > 0)
      .sort((a, b) => a - b);

    return {
      count: runs.length,
      completed: completed.length,
      failed: failed.length,
      live: live.length,
      successRate: settled.length ? completed.length / settled.length : 0,
      median: quantile(durations, 0.5),
      p95: quantile(durations, 0.95),
      tokens: runs.reduce((sum, run) => sum + run.tokens, 0),
      steps: runs.reduce((sum, run) => sum + run.steps, 0),
      oldest: runs.length ? Math.min(...runs.map((run) => run.startedAt)) : now
    };
  }, [runs, now]);

  const days = useMemo(() => {
    const today = dayFloor(now);
    // A young install should not be charted across two weeks of nothing: the
    // window shrinks to the days that hold runs, never below a week.
    const span = runs.length
      ? Math.ceil((today - dayFloor(Math.min(...runs.map((run) => run.startedAt)))) / DAY) + 1
      : 1;
    const windowDays = Math.min(WINDOW_DAYS, Math.max(7, span));
    const buckets = Array.from({ length: windowDays }, (_, index) => ({
      start: today - (windowDays - 1 - index) * DAY,
      ok: 0,
      failed: 0,
      total: 0
    }));

    for (const run of runs) {
      const index = windowDays - 1 - Math.round((today - dayFloor(run.startedAt)) / DAY);
      if (index < 0 || index >= windowDays) continue;
      const bucket = buckets[index];
      bucket.total += 1;
      if (run.status === 'FAILED' || run.status === 'INTERRUPTED' || run.status === 'CANCELLED') {
        bucket.failed += 1;
      }
      else bucket.ok += 1;
    }

    return { buckets, windowDays };
  }, [runs, now]);

  const peak = Math.max(1, ...days.buckets.map((day) => day.total));
  const perRun = (value: number) => Math.round(value / Math.max(1, totals.count));

  return (
    <section ref={spotRef} className="glass band spot" aria-label="Run history overview">
      <div className="band__head">
        <span className="eyebrow">Last {days.windowDays} days</span>
        <span className="band__range">
          {fmtDate(totals.oldest)} to {fmtDate(now)}
        </span>
      </div>

      <div className="band__stats">
        <Stat label="Runs" value={<Num value={totals.count} format={(n) => String(Math.round(n))} />} hint={`${totals.live} live now`} />
        <Stat
          label="Finished clean"
          value={<Num value={totals.successRate * 100} format={(n) => `${n.toFixed(1)}%`} />}
          hint={`${totals.failed} failed`}
        />
        <Stat label="Median run" value={<Num value={totals.median} format={(n) => fmtDuration(n) || '—'} />} hint="half finished faster" />
        <Stat label="Slow tail" value={<Num value={totals.p95} format={(n) => fmtDuration(n) || '—'} />} hint="95th percentile" />
        <Stat label="Tokens" value={<Num value={totals.tokens} format={(n) => fmtTokens(Math.round(n))} />} hint="in and out" />
        <Stat label="Steps" value={<Num value={totals.steps} format={(n) => fmtCompact(n)} />} hint={`${perRun(totals.steps)} a run`} />
      </div>

      <div className="band__lower">
        <figure className="chart" ref={revealRef}>
          <figcaption className="chart__cap">
            <span className="eyebrow">Runs per day</span>
            <span className="chart__peak">busiest day {peak}</span>
          </figcaption>
          <div className="chart__bars">
            {days.buckets.map((day, index) => (
              <div
                className="chart__col"
                key={day.start}
                title={`${fmtDate(day.start)} · ${day.total} run${day.total === 1 ? '' : 's'}${
                  day.failed ? ` · ${day.failed} failed` : ''
                }`}
              >
                <div
                  className="chart__stack"
                  data-revealed={revealed}
                  style={{ '--h': `${(day.total / peak) * 100}%`, '--i': index } as CSSProperties}
                >
                  {day.failed > 0 ? <span className="chart__seg chart__seg--fail" style={{ flexGrow: day.failed }} /> : null}
                  {day.ok > 0 ? <span className="chart__seg chart__seg--ok" style={{ flexGrow: day.ok }} /> : null}
                </div>
                <span className="chart__tick">
                  {index === 0 || index === days.buckets.length - 1 || (index % 3 === 0 && index < days.buckets.length - 2)
                    ? fmtDate(day.start).slice(5)
                    : ''}
                </span>
              </div>
            ))}
          </div>
        </figure>

        <div className="band__split">
          <span className="eyebrow">How they ended</span>
          <div className="split-bar" data-revealed={revealed}>
            <span className="split-bar__seg split-bar__seg--ok" style={{ width: `${(totals.completed / Math.max(1, totals.count)) * 100}%` }} />
            <span className="split-bar__seg split-bar__seg--fail" style={{ width: `${(totals.failed / Math.max(1, totals.count)) * 100}%` }} />
            <span className="split-bar__seg split-bar__seg--live" style={{ width: `${(totals.live / Math.max(1, totals.count)) * 100}%` }} />
          </div>
          <ul className="legend">
            <li>
              <i data-k="ok" />
              {totals.completed} completed
            </li>
            <li>
              <i data-k="fail" />
              {totals.failed} failed
            </li>
            <li>
              <i data-k="live" />
              {totals.live} running
            </li>
          </ul>
          <p className="band__note">
            {fmtPct(totals.successRate)} of finished runs came back clean, {fmtTokens(perRun(totals.tokens))} tokens a run on
            average.
          </p>
        </div>
      </div>
    </section>
  );
}
