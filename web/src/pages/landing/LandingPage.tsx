import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { useLenis } from 'lenis/react';
import { navLinks } from './data';
import Bento from './Bento';
import Close from './Close';
import Hero from './Hero';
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
    const done = () => setVeiled(false);
    if (!node) {
      done();
      return;
    }
    const timeline = gsap.timeline({ onComplete: done });
    timeline.to(node.querySelectorAll('.lp-veil__word span'), {
      yPercent: -110,
      duration: 0.7,
      ease: 'expo.inOut',
      stagger: 0.03,
      delay: 0.35
    });
    timeline.to(node, { opacity: 0, duration: 0.5, ease: 'power2.inOut' }, '-=0.15');
    // never let a stalled timeline hold the page hostage
    const guard = window.setTimeout(done, 2600);
    return () => {
      timeline.kill();
      window.clearTimeout(guard);
    };
  }, [veiled]);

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
          <div className="lp-veil__word">
            {'HARNESS'.split('').map((letter, index) => (
              <span key={index}>{letter}</span>
            ))}
          </div>
        </div>
      ) : null}

      <nav className="lp-nav" data-stuck={stuck}>
        <Link to="/" className="lp-brand" aria-label="theharness home">
          <img className="lp-brand__lockup" src="/brand/lockup.svg" alt="theharness" />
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
      <TraceScene />
      <Shape />
      <Bento />
      <Surface />
      <Measured />
      <Close />
    </div>
  );
}
