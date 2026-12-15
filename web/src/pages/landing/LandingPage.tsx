import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { useLenis } from 'lenis/react';
import { navLinks } from './data';
import Bento from './Bento';
import BoltH from './BoltH';
import Close from './Close';
import Hero from './Hero';
import LoopJourney from './LoopJourney';
import Measured from './Measured';
import Shape from './Shape';
import Surface from './Surface';
import TraceScene from './TraceScene';
import { ScrollTrigger, gsap, prefersReducedMotion } from './useGsap';
import './landing.css';

export default function LandingPage() {
  const [stuck, setStuck] = useState(false);
  const [veiled, setVeiled] = useState(() => !prefersReducedMotion());
  const veilRef = useRef<HTMLDivElement | null>(null);
  const lenis = useLenis();

  // Lenis scrolls the document itself, so ScrollTrigger only needs to be told
  // when a frame of that scroll has landed.
  useEffect(() => {
    if (!lenis) return;
    const update = () => ScrollTrigger.update();
    lenis.on('scroll', update);
    return () => {
      lenis.off('scroll', update);
    };
  }, [lenis]);

  useEffect(() => {
    const previous = document.title;
    document.title = 'theharness — an agent harness you can read';
    return () => {
      document.title = previous;
    };
  }, []);

  useEffect(() => {
    const onScroll = () => setStuck(window.scrollY > 24);
    onScroll();
    window.addEventListener('scroll', onScroll, { passive: true });
    return () => window.removeEventListener('scroll', onScroll);
  }, []);

  useEffect(() => {
    if (!veiled) return;
    const node = veilRef.current;
    if (!node) {
      setVeiled(false);
      return;
    }
    const mark = node.querySelector('.lp-veil__mark');
    const reduced = prefersReducedMotion();
    if (reduced || !mark) {
      setVeiled(false);
      return;
    }

    // The mark holds the page still until the visitor asks for more. No timer:
    // the first scroll, tap or key lifts it.
    lenis?.stop();
    const intro = gsap.timeline();
    intro.fromTo(
      mark,
      { scale: 0.94, opacity: 0 },
      { scale: 1, opacity: 1, duration: 0.9, ease: 'expo.out' }
    );

    let closed = false;
    const dismiss = () => {
      if (closed) return;
      closed = true;
      intro.kill();
      lenis?.start();
      gsap
        .timeline({ onComplete: () => setVeiled(false) })
        .to(mark, { scale: 1.14, opacity: 0, duration: 0.6, ease: 'power2.in' }, 0)
        .to(node, { opacity: 0, duration: 0.55, ease: 'power2.inOut' }, 0.05);
    };

    const intents: Array<keyof WindowEventMap> = ['wheel', 'touchstart', 'pointerdown', 'keydown'];
    intents.forEach((name) => window.addEventListener(name, dismiss, { passive: true }));

    return () => {
      intro.kill();
      lenis?.start();
      intents.forEach((name) => window.removeEventListener(name, dismiss));
    };
  }, [veiled, lenis]);

  // images settle late; re-measure the pinned scenes once they do
  useEffect(() => {
    const refresh = () => ScrollTrigger.refresh();
    window.addEventListener('load', refresh);
    const timer = window.setTimeout(refresh, 700);
    return () => {
      window.removeEventListener('load', refresh);
      window.clearTimeout(timer);
    };
  }, []);

  return (
    <div className="lp">
      <div className="lp-grain" aria-hidden="true" />

      {veiled ? (
        <div className="lp-veil" ref={veilRef} aria-hidden="true">
          <BoltH className="lp-veil__mark" />
        </div>
      ) : null}

      <nav className="lp-nav" data-stuck={stuck}>
        <Link to="/" className="lp-brand" aria-label="theharness home">
          <BoltH className="lp-brand__mark" />
          <span className="lp-brand__name" aria-hidden="true">
            theharn<i>ess</i>
          </span>
        </Link>

        <div className="lp-nav__links">
          {navLinks.map((link) => (
            <a key={link.href} className="lp-nav__link" href={link.href}>
              {link.label}
            </a>
          ))}
        </div>

        <div className="lp-nav__right">
          <span className="lp-nav__status">
            <i aria-hidden="true" /> java 21
          </span>
          <Link className="lp-btn lp-btn--gold" style={{ height: 38, padding: '0 18px' }} to="/runs">
            Console
          </Link>
        </div>
      </nav>

      <Hero />
      <LoopJourney />
      <TraceScene />
      <Shape />
      <Bento />
      <Surface />
      <Measured />
      <Close />
    </div>
  );
}
