import { useCallback, type PointerEvent } from 'react';
import { features, type Feature } from './data';
import { gsap, prefersReducedMotion, useGsapScope } from './useGsap';

function Visual({ kind }: { kind: Feature['visual'] }) {
  if (kind === 'edge') {
    return (
      <div className="lp-viz-edge" aria-hidden="true">
        <div>
          <i>boss</i>
          <b>1 thread</b>
        </div>
        <div>
          <i>worker</i>
          <b>2 x cores</b>
        </div>
        <div>
          <i>body</i>
          <b>65,536 B</b>
        </div>
        <div>
          <i>blocking</i>
          <b>none</b>
        </div>
      </div>
    );
  }

  if (kind === 'threads') {
    return (
      <div className="lp-viz-threads" aria-hidden="true">
        {Array.from({ length: 42 }, (_, index) => (
          <i key={index} data-hot={index % 9 === 3 ? '1' : '0'} style={{ animationDelay: `${(index % 7) * 0.22}s` }} />
        ))}
      </div>
    );
  }

  if (kind === 'tools') {
    return (
      <div className="lp-viz-code" aria-hidden="true">
        <span>new Tool(</span>
        <span>{'  '}&quot;run_command&quot;,</span>
        <span>
          {'  '}
          <b>jsonSchema</b>,
        </span>
        <span>{'  '}args -&gt; exec(args)</span>
        <span>)</span>
      </div>
    );
  }

  if (kind === 'sandbox') {
    return (
      <div className="lp-viz-term" aria-hidden="true">
        <div>$ <b>mvn -q test</b></div>
        <div><i>exit_code: 1</i></div>
        <div><i>6.21s · 16 KB kept</i></div>
      </div>
    );
  }

  if (kind === 'store') {
    return (
      <div className="lp-viz-store" aria-hidden="true">
        <span>step 1 <b>saved</b></span>
        <span>step 2 <b>saved</b></span>
        <span>step 3 <b>saved</b></span>
      </div>
    );
  }

  return (
    <div className="lp-viz-stream" aria-hidden="true">
      <span style={{ ['--w' as string]: '64%' }} />
      <span style={{ ['--w' as string]: '88%', animationDelay: '0.4s' }} />
      <span style={{ ['--w' as string]: '46%', animationDelay: '0.8s' }} />
      <span style={{ ['--w' as string]: '74%', animationDelay: '1.2s' }} />
    </div>
  );
}

const spans = ['lp-card--wide', 'lp-card--tall', 'lp-card--half', 'lp-card--third', 'lp-card--half6', 'lp-card--half6'];

export default function Bento() {
  const scope = useGsapScope<HTMLElement>((root) => {
    if (prefersReducedMotion()) return;
    gsap.from(root.querySelectorAll('.lp-card'), {
      y: 46,
      opacity: 0,
      duration: 0.85,
      ease: 'power3.out',
      stagger: 0.07,
      scrollTrigger: { trigger: root.querySelector('.lp-bento'), start: 'top 82%' }
    });
  }, []);

  const onMove = useCallback((event: PointerEvent<HTMLDivElement>) => {
    const card = event.currentTarget;
    const rect = card.getBoundingClientRect();
    const nx = (event.clientX - rect.left) / rect.width;
    const ny = (event.clientY - rect.top) / rect.height;
    card.style.setProperty('--sx', `${(nx * 100).toFixed(1)}%`);
    card.style.setProperty('--sy', `${(ny * 100).toFixed(1)}%`);
    if (prefersReducedMotion()) return;
    card.style.transform = `perspective(900px) rotateX(${((ny - 0.5) * -3).toFixed(2)}deg) rotateY(${((nx - 0.5) * 4).toFixed(2)}deg)`;
  }, []);

  const onLeave = useCallback((event: PointerEvent<HTMLDivElement>) => {
    event.currentTarget.style.transform = '';
  }, []);

  return (
    <section className="lp-section" ref={scope}>
      <div className="lp-section__head">
        <p className="lp-eyebrow">03 / the parts</p>
        <h2 className="lp-h2">
          Six pieces. No <span className="lp-serif">framework</span>.
        </h2>
        <p className="lp-section__note">
          The whole server is Netty, Jackson and the JDK&apos;s own HTTP client. Everything below is
          wired and running in this repo today.
        </p>
      </div>

      <div className="lp-bento">
        {features.map((feature, index) => (
          <div
            key={feature.index}
            className={`lp-card ${spans[index]}`}
            onPointerMove={onMove}
            onPointerLeave={onLeave}
          >
            <div>
              <span className="lp-card__index">{feature.index}</span>
              <h3 className="lp-card__title" style={{ marginTop: 12 }}>
                {feature.title.split(feature.accent).length > 1 ? (
                  <>
                    {feature.title.split(feature.accent)[0]}
                    <em>{feature.accent}</em>
                    {feature.title.split(feature.accent).slice(1).join(feature.accent)}
                  </>
                ) : (
                  feature.title
                )}
              </h3>
            </div>

            <div className="lp-card__visual">
              <Visual kind={feature.visual} />
            </div>

            <p className="lp-card__body">{feature.body}</p>
          </div>
        ))}

        <div className="lp-card lp-card--gold" style={{ gridColumn: 'span 12' }}>
          <div>
            <span className="lp-card__index">07 / run it</span>
            <h3 className="lp-card__title" style={{ marginTop: 12 }}>
              Two commands and it is <em>yours</em>.
            </h3>
          </div>
          <div className="lp-card__run">
            <span className="lp-card__cmd">mvn compile exec:java -Dexec.mainClass=&quot;com.agent.app.App&quot;</span>
            <span className="lp-card__cmd">cd web &amp;&amp; npm run dev</span>
          </div>
          <p className="lp-card__body">
            An <code>OPENAI_API_KEY</code> in the environment or a <code>.env</code> at the repo root,
            and the harness answers on 8082.
          </p>
        </div>
      </div>
    </section>
  );
}
