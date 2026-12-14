import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

/**
 * The code the section is talking about, verbatim from
 * src/main/java/com/agent/app/services/LLMService.java:127.
 */
const CODE = [
  'public CompletableFuture<String> generateAsync(String prompt) {',
  '    return CompletableFuture.supplyAsync(() -> {',
  '        try {',
  '            return generate(prompt);',
  '        } catch (Exception e) {',
  '            throw new CompletionException(e);',
  '        }',
  '    }, VIRTUAL_EXECUTOR);',
  '}'
];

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
        anticipatePin: 1,
        invalidateOnRefresh: true
      }
    });

    // The panel is laid out at the size it ends at and scaled down to the size
    // it starts at, so the whole scene is a transform. Animating width and
    // height relaid out the card and repainted its image on every frame.
    const startScale = () => {
      const pad = Math.min(Math.max(18, window.innerWidth * 0.034), 44);
      return {
        x: Math.min(1180, window.innerWidth - pad * 2) / window.innerWidth,
        y: Math.min(window.innerHeight * 0.72, 640) / window.innerHeight
      };
    };

    timeline.fromTo(
      panel,
      {
        scaleX: () => startScale().x,
        scaleY: () => startScale().y,
        transformOrigin: '50% 50%'
      },
      { scaleX: 1, scaleY: 1, ease: 'none', duration: 1 },
      0
    );

    timeline.fromTo(
      root.querySelector('.lp-shape__code'),
      { yPercent: 3 },
      { yPercent: -3, ease: 'none', duration: 1 },
      0
    );
  }, []);

  return (
    <section className="lp-shape" id="shape" ref={scope}>
      <div className="lp-shape__pin">
        <div className="lp-shape__panel">
          <div className="lp-shape__code" aria-hidden="true">
            <div className="lp-shape__code-head">
              <span>LLMService.java</span>
              <span>line 127</span>
            </div>
            <pre>
              {CODE.map((line, index) => {
                const [head, ...tail] = line.split('VIRTUAL_EXECUTOR');
                return (
                  <span key={index}>
                    {head}
                    {tail.length ? <span className="gold">VIRTUAL_EXECUTOR</span> : null}
                    {tail.join('VIRTUAL_EXECUTOR')}
                    {'\n'}
                  </span>
                );
              })}
            </pre>
          </div>
          <div className="lp-shape__veil" aria-hidden="true" />
          <div className="lp-shape__text">
            <p className="lp-eyebrow">02 / architecture</p>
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
