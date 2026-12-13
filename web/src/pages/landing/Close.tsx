import { Link } from 'react-router-dom';
import { repoUrl } from './data';
import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

export default function Close() {
  const scope = useGsapScope<HTMLDivElement>((root) => {
    if (prefersReducedMotion()) return;

    gsap.from(root.querySelectorAll('.lp-close > *'), {
      y: 30,
      opacity: 0,
      duration: 0.8,
      ease: 'power3.out',
      stagger: 0.08,
      scrollTrigger: { trigger: root.querySelector('.lp-close'), start: 'top 76%' }
    });

    gsap.fromTo(
      root.querySelector('.lp-foot__word span'),
      { yPercent: 40 },
      {
        yPercent: 0,
        ease: 'none',
        scrollTrigger: { trigger: root.querySelector('.lp-foot'), start: 'top bottom', end: 'bottom bottom', scrub: true }
      }
    );
  }, []);

  return (
    <div ref={scope}>
      <section className="lp-close">
        <div className="lp-close__glow" aria-hidden="true" />
        <p className="lp-eyebrow">06 / the point</p>
        <h2 className="lp-close__h">
          Read the <span className="lp-serif">trace</span>.
        </h2>
        <p className="lp-close__body">
          The console is the demo. Sign in, send a prompt, and watch the steps land as they happen:
          every tool call, its output, its latency, its cost.
        </p>
        <div className="lp-hero__cta">
          <Link className="lp-btn lp-btn--gold" to="/runs">
            Open the console <span className="lp-btn__arrow">→</span>
          </Link>
          <a className="lp-btn" href={repoUrl} target="_blank" rel="noreferrer">
            Read the source
          </a>
        </div>
      </section>

      <footer className="lp-foot">
        <div className="lp-foot__cols">
          <div className="lp-foot__col">
            <h3>theharness</h3>
            <p className="lp-foot__note">
              A Java 21 agent harness: Netty at the edge, virtual threads for the slow work, the
              OpenAI Responses API in the middle.
            </p>
          </div>
          <div className="lp-foot__col">
            <h3>Project</h3>
            <a href={repoUrl} target="_blank" rel="noreferrer">
              Source
            </a>
            <Link to="/runs">Console</Link>
            <a href={repoUrl + '/blob/main/BENCHMARKS.md'} target="_blank" rel="noreferrer">
              Benchmarks
            </a>
          </div>
          <div className="lp-foot__col">
            <h3>Routes</h3>
            <Link to="/runs">/runs</Link>
            <Link to="/runs">/runs/:id</Link>
            <Link to="/signin">/signin</Link>
          </div>
          <div className="lp-foot__col">
            <h3>Built with</h3>
            <p>Java 21 · Netty 4.2</p>
            <p>Jackson · JUnit 5</p>
            <p>React 19 · Vite</p>
          </div>
        </div>

        <div className="lp-foot__word" aria-hidden="true">
          <span>
            <img src="/brand/lockup.svg" alt="" />
          </span>
        </div>

        <div className="lp-foot__bar">
          <span>Built by Saravana Priyan</span>
          <span>Every run stays on the machine that ran it</span>
        </div>
      </footer>
    </div>
  );
}
