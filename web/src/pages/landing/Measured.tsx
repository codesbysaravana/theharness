import { measures } from './data';
import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

export default function Measured() {
  const scope = useGsapScope<HTMLElement>((root) => {
    if (prefersReducedMotion()) return;
    gsap.from(root.querySelectorAll('.lp-measure'), {
      y: 34,
      opacity: 0,
      duration: 0.7,
      ease: 'power3.out',
      stagger: 0.06,
      scrollTrigger: { trigger: root.querySelector('.lp-measured__grid'), start: 'top 84%' }
    });
  }, []);

  return (
    <section className="lp-section" id="measured" ref={scope}>
      <div className="lp-section__head">
        <p className="lp-eyebrow">05 / measured</p>
        <h2 className="lp-h2">
          Numbers from the <span className="lp-serif">code</span>.
        </h2>
        <p className="lp-section__note">
          Not a pitch. These are the limits the harness enforces today, plus the one thing that got a
          stopwatch.
        </p>
      </div>

      <div className="lp-measured__grid">
        {measures.map((measure) => (
          <div className="lp-measure" key={measure.label}>
            <div className="lp-measure__value">
              {measure.value}
              {measure.unit ? <span className="lp-measure__unit">{measure.unit}</span> : null}
            </div>
            <div className="lp-measure__label">{measure.label}</div>
            <p className="lp-measure__note">{measure.note}</p>
          </div>
        ))}
      </div>

      <p className="lp-measured__foot">
        The boot time is the only measured number here: five cold starts of alpine:latest on Docker
        27.5.1 over WSL2, median 1.912s, min 1.627s, max 6.008s on the first run while the engine
        warmed up. It says nothing about your machine, and it is why a container is kept alive for the
        whole run instead of one per command.
      </p>
    </section>
  );
}
