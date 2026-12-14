import { useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { demoRows, demoRun, repoUrl } from './data';
import { TraceRows } from './Trace';
import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

const WORD = 'HARNESS';

export default function Hero() {
  const [open, setOpen] = useState(false);
  const traceRef = useRef<HTMLDivElement | null>(null);
  const miniRef = useRef<HTMLButtonElement | null>(null);

  const scope = useGsapScope<HTMLElement>((root) => {
    const letters = root.querySelectorAll('.lp-hero__letter');
    const reduced = prefersReducedMotion();

    if (reduced) {
      gsap.set(letters, { y: 0, opacity: 1 });
    } else {
      gsap.from(letters, {
        yPercent: 62,
        opacity: 0,
        duration: 1.15,
        ease: 'expo.out',
        stagger: 0.045,
        delay: 0.35
      });
      gsap.from(root.querySelectorAll('.lp-hero__sub > *'), {
        y: 26,
        opacity: 0,
        duration: 0.9,
        ease: 'power3.out',
        stagger: 0.09,
        delay: 0.7
      });
    }

    // The card tips away as it leaves. This used to be a clip-path polygon
    // morph, which repainted the whole card every frame; a scale is composited.
    gsap.fromTo(
      '.lp-frame',
      { scaleX: 1, scaleY: 1, transformOrigin: '50% 0%' },
      {
        scaleX: 0.995,
        scaleY: 0.94,
        ease: 'none',
        scrollTrigger: {
          trigger: '.lp-stage',
          start: 'top 88%',
          end: 'bottom top',
          scrub: true
        }
      }
    );

    gsap.fromTo(
      '.lp-frame__ghost',
      { xPercent: -50, yPercent: 12 },
      {
        xPercent: -50,
        yPercent: -6,
        ease: 'none',
        scrollTrigger: { trigger: '.lp-stage', start: 'top bottom', end: 'bottom top', scrub: true }
      }
    );
  }, []);

  const revealTrace = () => {
    setOpen(true);
    const trace = traceRef.current;
    const mini = miniRef.current;
    if (!trace) return;
    if (prefersReducedMotion()) {
      gsap.set(trace.querySelectorAll('.lp-trow'), { opacity: 1, y: 0 });
      return;
    }
    if (mini) {
      gsap.to(mini, { scale: 0.94, opacity: 0, duration: 0.35, ease: 'power2.in' });
    }
    gsap.fromTo(
      trace.querySelectorAll('.lp-trow'),
      { opacity: 0, y: 10 },
      { opacity: 1, y: 0, duration: 0.42, ease: 'power2.out', stagger: 0.055, delay: 0.12 }
    );
  };

  const hideTrace = () => {
    setOpen(false);
    if (miniRef.current) {
      gsap.to(miniRef.current, { scale: 1, opacity: 1, duration: 0.4, ease: 'power2.out' });
    }
  };

  return (
    <header className="lp-hero" ref={scope}>
      <div className="lp-hero__glow" aria-hidden="true" />
      <div className="lp-hero__grid" aria-hidden="true" />

      <div className="lp-hero__top">
        <p className="lp-eyebrow">Java 21 · Netty · virtual threads · Responses API</p>

        <h1 className="lp-hero__word lp-display" aria-label="theharness">
          {WORD.split('').map((letter, index) => {
            const serif = index >= WORD.length - 2;
            return (
              <span
                key={`${letter}-${index}`}
                className={`lp-hero__letter${serif ? ' lp-hero__letter--serif' : ''}`}
                aria-hidden="true"
              >
                {serif ? letter.toLowerCase() : letter}
              </span>
            );
          })}
        </h1>

        <div className="lp-hero__sub">
          <p className="lp-hero__lede">
            An agent harness you can read. One loop, real tools, a container per run, and a trace of
            every step it took.
          </p>

          <div className="lp-hero__cta">
            <Link className="lp-btn lp-btn--gold" to="/runs">
              Open the console <span className="lp-btn__arrow">→</span>
            </Link>
            <a className="lp-btn" href={repoUrl} target="_blank" rel="noreferrer">
              Read the source
            </a>
          </div>

          <p className="lp-hero__meta">
            <span>No framework</span>
            <span>Runs locally</span>
            <span>Java 21</span>
          </p>
        </div>
      </div>

      <div className="lp-stage">
        <div className="lp-frame">
          <div className="lp-frame__halftone" aria-hidden="true" />
          <div className="lp-frame__body">
            <ul className="lp-frame__list">
              {[
                { id: '01J8Z3TT2M', prompt: 'what changed in the router?', status: 'completed', time: '4.02s' },
                { id: demoRun.id, prompt: demoRun.prompt, status: 'completed', time: demoRun.elapsed },
                { id: '01J8Z2QW8K', prompt: 'run the tests and tell me what broke', status: 'failed', time: '31.7s' }
              ].map((run) => (
                <li key={run.id} data-active={run.id === demoRun.id}>
                  <span className="lp-frame__list-id">{run.id}</span>
                  <span className="lp-frame__list-prompt">{run.prompt}</span>
                  <span className="lp-frame__list-status" data-status={run.status}>
                    {run.status}
                  </span>
                  <span className="lp-frame__list-time">{run.time}</span>
                </li>
              ))}
            </ul>
            <div className="lp-frame__list-foot">
              <span>runs</span>
              <span>3 of 128</span>
            </div>

            <div className="lp-frame__spark" aria-hidden="true">
              {[18, 34, 12, 46, 28, 62, 22, 40, 16, 54, 30, 74, 26, 88].map((height, index) => (
                <i key={index} style={{ height: `${height}%` }} data-last={index === 13 ? '1' : '0'} />
              ))}
            </div>
            <div className="lp-frame__spark-label">
              <span>14.21s</span>
              <span>9 events</span>
            </div>
          </div>

          <div className="lp-frame__head">
            <span>
              <span className="lp-dot" aria-hidden="true" />
              run <b>{demoRun.id}</b>
            </span>
            <span className="lp-frame__head-right">
              <span>{demoRun.steps} steps</span>
              <span>{demoRun.elapsed}</span>
              <span>{demoRun.cost}</span>
            </span>
          </div>

          <button
            type="button"
            ref={miniRef}
            className="lp-mini"
            onClick={revealTrace}
            aria-label="Open the run trace"
          >
            <span className="lp-mini__row">
              <span>tool · step 2</span>
              <span>6.21s</span>
            </span>
            <span className="lp-mini__title">
              run_command <span className="lp-mono">exit 1</span>
            </span>
            <span className="lp-mini__cmd">docker exec 3f9a1c sh -c &quot;mvn -q -Dtest…&quot;</span>
            <span className="lp-mini__hint">Click to open the trace →</span>
          </button>

          <div className="lp-trace" data-open={open} ref={traceRef}>
            <div className="lp-frame__head">
              <span>
                <span className="lp-dot" aria-hidden="true" />
                trace <b>{demoRun.id}</b>
              </span>
              <span className="lp-frame__head-right">
                <span>{demoRun.status}</span>
                <button type="button" className="lp-btn" style={{ height: 28, padding: '0 12px', fontSize: 11 }} onClick={hideTrace}>
                  Close
                </button>
              </span>
            </div>
            <div className="lp-trace__scroll">
              <div className="lp-trace__prompt">
                <span>prompt</span>
                <span>{demoRun.prompt}</span>
              </div>
              <TraceRows rows={demoRows} />
            </div>
          </div>

          <span className="lp-frame__caption">illustrative trace</span>
        </div>
      </div>
    </header>
  );
}
