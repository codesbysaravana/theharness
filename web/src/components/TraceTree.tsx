import { useState, type CSSProperties } from 'react';
import type { TraceEvent } from '../lib/harness';
import { fmtCost, fmtDuration } from '../lib/format';
import { diffForEvent } from '../lib/diffForEvent';
import DiffView from './DiffView';

const svgProps = { width: 10, height: 10, viewBox: '0 0 10 10', 'aria-hidden': true } as const;

function Glyph({ kind }: { kind: TraceEvent['kind'] }) {
  switch (kind) {
    case 'step':
      return (
        <svg {...svgProps}>
          <path d="M1 5h8" stroke="currentColor" strokeWidth="1" />
        </svg>
      );
    case 'request':
      return (
        <svg {...svgProps}>
          <path d="M1 5h5.5M4 2.5 6.5 5 4 7.5" fill="none" stroke="currentColor" strokeWidth="1" />
        </svg>
      );
    case 'tool':
      return (
        <svg {...svgProps}>
          <circle cx="5" cy="5" r="2.6" fill="none" stroke="currentColor" strokeWidth="1" />
        </svg>
      );
    case 'stdout':
      return (
        <svg {...svgProps}>
          <path d="M2.5 2.5 5.5 5 2.5 7.5M5.8 7.5h2" fill="none" stroke="currentColor" strokeWidth="1" />
        </svg>
      );
    case 'message':
      return (
        <svg {...svgProps}>
          <rect x="2.75" y="2.75" width="4.5" height="4.5" fill="currentColor" opacity="0.65" />
        </svg>
      );
    case 'error':
      return (
        <svg {...svgProps}>
          <circle cx="5" cy="5" r="3.2" fill="none" stroke="currentColor" strokeWidth="1" />
          <path d="M5 3.2v2.2M5 6.7v.3" stroke="currentColor" strokeWidth="1" />
        </svg>
      );
  }
}

function Caret() {
  return (
    <svg width="8" height="8" viewBox="0 0 8 8" aria-hidden="true">
      <path d="M2.5 1.5 5.5 4l-3 2.5" fill="none" stroke="currentColor" strokeWidth="1" />
    </svg>
  );
}

function Row({
  event,
  index,
  defaultOpen,
  fresh
}: {
  event: TraceEvent;
  index: number;
  defaultOpen: boolean;
  fresh: boolean;
}) {
  const [open, setOpen] = useState(defaultOpen);
  const diff = diffForEvent(event);
  const hasDetail = Boolean(event.detail?.length) || Boolean(diff);
  const style = { '--depth': event.depth, '--i': index } as CSSProperties;
  const isError = event.kind === 'error';

  const toggle = () => {
    if (hasDetail) setOpen((value) => !value);
  };

  return (
    <>
      <div
        className={`trow trow--${event.kind}${fresh ? ' trow--fresh' : ''}`}
        style={style}
        data-open={hasDetail ? open : undefined}
        role={hasDetail ? 'button' : undefined}
        tabIndex={hasDetail ? 0 : undefined}
        aria-expanded={hasDetail ? open : undefined}
        onClick={toggle}
        onKeyDown={(e) => {
          if (hasDetail && (e.key === 'Enter' || e.key === ' ')) {
            e.preventDefault();
            toggle();
          }
        }}
      >
        <div className="trow__main">
          {hasDetail ? (
            <span className="trow__caret">
              <Caret />
            </span>
          ) : (
            <span className="trow__glyph">
              <Glyph kind={event.kind} />
            </span>
          )}
          {isError ? (
            <>
              <span className="chip chip--error">error</span>
              <span className="trow__label">{event.error}</span>
            </>
          ) : (
            <>
              <span className="trow__label">{event.label}</span>
              {event.meta ? <span className="trow__meta">{event.meta}</span> : null}
              {event.error ? <span className="chip chip--error">error</span> : null}
            </>
          )}
        </div>
        <span className="trow__lat">{event.latencyMs ? fmtDuration(event.latencyMs) : ''}</span>
        <span className="trow__cost">{event.costUsd === undefined ? '' : fmtCost(event.costUsd)}</span>
      </div>

      {hasDetail && open ? (
        <div className="trow-detail" style={{ '--depth': event.depth + 1 } as CSSProperties}>
          <div className="trow-detail__box">
            {diff ? <DiffView diff={diff} /> : null}
            {event.detail
              ?.filter(([key]) => !diff || (key !== 'arguments' && key !== 'output'))
              .map(([key, value]) => (
                <dl className="kv" key={key}>
                  <dt>{key}</dt>
                  <dd>{value}</dd>
                </dl>
              ))}
          </div>
        </div>
      ) : null}
    </>
  );
}

export default function TraceTree({
  events,
  response,
  error,
  live = false
}: {
  events: TraceEvent[];
  response?: string;
  error?: string;
  live?: boolean;
}) {
  const firstTool = events.find((event) => event.detail?.length)?.id;
  const lastId = events[events.length - 1]?.id;

  return (
    <div className="trace-rows">
      {events.map((event, index) => (
        <Row
          key={event.id}
          event={event}
          index={index}
          defaultOpen={event.id === firstTool}
          fresh={live && event.id === lastId}
        />
      ))}

      {response ? (
        <div className="response" style={{ marginLeft: 40 }}>
          <div className="response__head">
            <span className="chip">200 ok</span>
            <span className="response__k">final response</span>
          </div>
          {response}
        </div>
      ) : null}

      {error && !events.some((event) => event.kind === 'error') ? (
        <div className="response response--error" style={{ marginLeft: 0 }}>
          <div className="response__head">
            <span className="chip chip--error">error</span>
          </div>
          {error}
        </div>
      ) : null}
    </div>
  );
}
