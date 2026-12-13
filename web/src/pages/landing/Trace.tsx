import type { DemoRow } from './data';

const glyphs: Record<DemoRow['kind'], string> = {
  step: '—',
  request: '→',
  tool: '●',
  message: '▪',
  error: '!'
};

export function TraceRows({ rows }: { rows: DemoRow[] }) {
  return (
    <>
      {rows.map((row, index) => (
        <div
          key={`${row.label}-${index}`}
          className={`lp-trow lp-trow--${row.kind}`}
          data-trace-row=""
          style={{ ['--depth' as string]: row.depth }}
        >
          <span className="lp-trow__glyph" aria-hidden="true">
            {glyphs[row.kind]}
          </span>
          <span className="lp-trow__label">{row.label}</span>
          <span className="lp-trow__meta">{row.meta}</span>
          {row.detail ? <span className="lp-trow__detail">{row.detail}</span> : null}
        </div>
      ))}
    </>
  );
}
