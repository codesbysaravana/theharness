import { endpoints } from './data';
import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

export default function Surface() {
  const scope = useGsapScope<HTMLElement>((root) => {
    if (prefersReducedMotion()) return;
    if (window.matchMedia('(max-width: 860px)').matches) return;

    const track = root.querySelector('.lp-surface__track');
    const pin = root.querySelector('.lp-surface__pin');
    const bar = root.querySelector('.lp-surface__bar');
    if (!track || !pin) return;

    const distance = () => Math.max(0, (track as HTMLElement).scrollWidth - window.innerWidth + 88);

    const timeline = gsap.timeline({
      scrollTrigger: {
        trigger: root,
        start: 'top top',
        end: () => `+=${distance() + window.innerHeight * 0.5}`,
        pin: pin,
        scrub: 0.6,
        invalidateOnRefresh: true,
        anticipatePin: 1
      }
    });

    timeline.to(track, { x: () => -distance(), ease: 'none' }, 0);
    if (bar) timeline.fromTo(bar, { scaleX: 0 }, { scaleX: 1, ease: 'none' }, 0);
  }, []);

  return (
    <section className="lp-surface" id="surface" ref={scope}>
      <div className="lp-surface__pin">
        <div className="lp-surface__track">
          <div className="lp-surface__lead">
            <p className="lp-eyebrow">04 / the surface</p>
            <h2 className="lp-h2">
              Six routes, all of <span className="lp-serif">them</span> real.
            </h2>
            <p className="lp-section__note">
              Everything the console shows comes from these. Every route except <code>/health</code> goes
              through the auth filter: Argon2id hashing, HS512 tokens, Redis sessions with a 30 minute
              idle TTL and refresh rotation with replay detection.
            </p>
          </div>

          {endpoints.map((endpoint) => (
            <article className="lp-surface__card" key={endpoint.path}>
              <div>
                <span className="lp-surface__method" data-method={endpoint.method}>
                  {endpoint.method}
                </span>
                <div className="lp-surface__path">{endpoint.path}</div>
                <div className="lp-surface__title">{endpoint.title}</div>
              </div>
              <p className="lp-surface__body">{endpoint.body}</p>
              <div className="lp-surface__foot">
                <span>localhost:8082</span>
                <span>·</span>
                <span>json</span>
              </div>
            </article>
          ))}
        </div>

        <div className="lp-surface__progress" aria-hidden="true">
          <span className="lp-surface__bar" />
        </div>
      </div>
    </section>
  );
}
