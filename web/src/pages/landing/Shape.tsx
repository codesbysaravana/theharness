import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

export default function Shape() {
  const scope = useGsapScope<HTMLElement>((root) => {
    if (prefersReducedMotion()) return;
    if (window.matchMedia('(max-width: 860px)').matches) return;

    const panel = root.querySelector('.lp-shape__panel');
    const pin = root.querySelector('.lp-shape__pin');
    if (!panel || !pin) return;

    const timeline = gsap.timeline({
      scrollTrigger: {
        trigger: pin,
        start: 'top top',
        end: '+=680',
        pin: pin,
        scrub: 0.5,
        anticipatePin: 1
      }
    });

    timeline.to(
      panel,
      { width: '100vw', height: '100svh', borderRadius: 0, ease: 'none', duration: 1 },
      0
    );

    timeline.fromTo(
      root.querySelector('.lp-shape__img'),
      { scale: 1.22, yPercent: -3 },
      { scale: 1.02, yPercent: 1, ease: 'none', duration: 1 },
      0
    );
  }, []);

  return (
    <section className="lp-shape" id="shape" ref={scope}>
      <div className="lp-shape__pin">
        <div className="lp-shape__panel">
          <div className="lp-shape__img" aria-hidden="true" />
          <div className="lp-shape__veil" aria-hidden="true" />
          <div className="lp-shape__text">
            <p className="lp-eyebrow">02 / the shape</p>
            <h2 className="lp-shape__h">
              Netty at the edge.
              <br />
              Virtual threads for the <span className="lp-serif">wait</span>.
            </h2>
            <p className="lp-shape__body">
              The event loop never blocks on a model call. <code>generateAsync</code> hands the request
              to a virtual thread and completes a future back on the channel&apos;s executor. Waiting
              costs a virtual thread, not a platform thread, so a hundred prompts in flight are a
              hundred cheap waits.
            </p>
          </div>
        </div>
      </div>
    </section>
  );
}
