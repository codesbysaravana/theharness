import { demoRows, demoRun } from './data';
import { TraceRows } from './Trace';
import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

export default function TraceScene() {
  const scope = useGsapScope<HTMLElement>((root) => {
    const rows = root.querySelectorAll('.lp-trow');
    if (prefersReducedMotion()) {
      gsap.set(rows, { opacity: 1, y: 0 });
      return;
    }

    const timeline = gsap.timeline({
      scrollTrigger: {
        trigger: root.querySelector('.lp-scene'),
        start: 'center 62%',
        end: '+=900',
        pin: root.querySelector('.lp-scene__panel'),
        pinSpacing: true,
        scrub: 0.6
      }
    });

    timeline.to(rows, { opacity: 1, y: 0, duration: 0.6, stagger: 0.55, ease: 'power2.out' }, 0);
  }, []);

  return (
    <section className="lp-section" id="trace" ref={scope}>
      <div className="lp-scene">
        <div className="lp-scene__copy">
          <p className="lp-eyebrow">01 / the trace</p>
          <h2 className="lp-h2">
            Every step is a <span className="lp-serif">checkpoint</span>.
          </h2>
          <p className="lp-scene__body">
            Each step is written to <code>runs/&lt;runId&gt;.json</code> with one atomic write, behind a
            JVM lock and then an OS file lock, so a thread and a process cannot interleave inside the
            same record. If the server dies mid-run, <code>/resume</code> continues from the last step
            instead of starting the prompt again.
          </p>
          <p className="lp-scene__body">
            A tool call that was interrupted while <code>RUNNING</code> comes back as a 409 until you
            say <code>retry_running</code>, because only you know whether it is safe to run twice.
          </p>

          <dl className="lp-scene__facts">
            <div className="lp-scene__fact">
              <dt>store</dt>
              <dd>one JSON file per run</dd>
            </div>
            <div className="lp-scene__fact">
              <dt>write</dt>
              <dd>atomic, per step</dd>
            </div>
            <div className="lp-scene__fact">
              <dt>locks</dt>
              <dd>ReentrantLock, then FileLock</dd>
            </div>
            <div className="lp-scene__fact">
              <dt>resume</dt>
              <dd>last checkpoint, not the prompt</dd>
            </div>
          </dl>
        </div>

        <div className="lp-scene__panel">
          <div className="lp-scene__panel-head">
            <span>
              <span className="lp-dot" aria-hidden="true" />
              {demoRun.id} · {demoRun.status.toLowerCase()}
            </span>
            <span className="lp-mono">{demoRun.steps} steps · {demoRun.elapsed}</span>
          </div>
          <div className="lp-scene__rows">
            <div className="lp-trace__prompt">
              <span>prompt</span>
              <span>{demoRun.prompt}</span>
            </div>
            <TraceRows rows={demoRows} />
          </div>
          <div className="lp-scene__panel-foot">
            <span>runs/{demoRun.id}.json</span>
            <span>4 checkpoints written</span>
          </div>
        </div>
      </div>
    </section>
  );
}
