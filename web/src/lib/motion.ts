import { useEffect, useRef, useState, type RefObject } from 'react';

/**
 * Small, dependency-free motion helpers.
 *
 * Rules they follow: nothing loops while the pointer is still, every spring
 * parks itself once it settles, and prefers-reduced-motion turns all of it off.
 * Rows in a table never animate after they land: a reader must be able to trust
 * that the line they are looking at is still there.
 */

export function useReducedMotion(): boolean {
  const [reduced, setReduced] = useState(
    () => typeof window !== 'undefined' && window.matchMedia('(prefers-reduced-motion: reduce)').matches
  );

  useEffect(() => {
    const query = window.matchMedia('(prefers-reduced-motion: reduce)');
    const onChange = () => setReduced(query.matches);
    query.addEventListener('change', onChange);
    return () => query.removeEventListener('change', onChange);
  }, []);

  return reduced;
}

/** Reveals once the element is on screen. `onScroll: false` reveals on mount. */
export function useReveal<T extends HTMLElement>(options: { onScroll?: boolean; rootMargin?: string } = {}) {
  const { onScroll = true, rootMargin = '0px 0px -6% 0px' } = options;
  const ref = useRef<T | null>(null);
  const [revealed, setRevealed] = useState(false);
  const reduced = useReducedMotion();

  useEffect(() => {
    if (reduced || !onScroll) {
      const id = requestAnimationFrame(() => setRevealed(true));
      return () => cancelAnimationFrame(id);
    }
    const element = ref.current;
    if (!element) return;
    const observer = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (entry.isIntersecting) {
            setRevealed(true);
            observer.disconnect();
          }
        }
      },
      { rootMargin, threshold: 0.12 }
    );
    observer.observe(element);
    return () => observer.disconnect();
  }, [onScroll, rootMargin, reduced]);

  return { ref, revealed };
}

/**
 * Spring follow for cards and buttons. Writes --mx/--my (px pull), --rx/--ry
 * (deg tilt) and, with `spotlight`, --sx/--sy/--spot for a cursor highlight.
 * Amplitudes stay small on purpose: a console should not sway while you read it.
 */
export function useSpringPointer<T extends HTMLElement>(
  options: { pull?: number; tilt?: number; spotlight?: boolean } = {}
): RefObject<T | null> {
  const { pull = 0, tilt = 0, spotlight = false } = options;
  const ref = useRef<T | null>(null);
  const reduced = useReducedMotion();

  useEffect(() => {
    const element = ref.current;
    if (!element || reduced) return;

    const target = { x: 0, y: 0 };
    const value = { x: 0, y: 0 };
    const velocity = { x: 0, y: 0 };
    let frame = 0;

    const step = () => {
      let energy = 0;
      for (const axis of ['x', 'y'] as const) {
        const force = (target[axis] - value[axis]) * 0.18;
        velocity[axis] = (velocity[axis] + force) * 0.74;
        value[axis] += velocity[axis];
        energy += Math.abs(velocity[axis]) + Math.abs(target[axis] - value[axis]);
      }
      element.style.setProperty('--mx', `${value.x.toFixed(2)}px`);
      element.style.setProperty('--my', `${value.y.toFixed(2)}px`);
      if (tilt) {
        element.style.setProperty('--rx', `${((-value.y / 18) * tilt).toFixed(2)}deg`);
        element.style.setProperty('--ry', `${((value.x / 18) * tilt).toFixed(2)}deg`);
      }
      frame = energy > 0.03 ? requestAnimationFrame(step) : 0;
    };

    const kick = () => {
      if (!frame) frame = requestAnimationFrame(step);
    };

    const onMove = (event: PointerEvent) => {
      const rect = element.getBoundingClientRect();
      if (!rect.width || !rect.height) return;
      const nx = (event.clientX - rect.left) / rect.width - 0.5;
      const ny = (event.clientY - rect.top) / rect.height - 0.5;
      target.x = nx * pull * 2;
      target.y = ny * pull * 2;
      if (spotlight) {
        element.style.setProperty('--sx', `${((nx + 0.5) * 100).toFixed(2)}%`);
        element.style.setProperty('--sy', `${((ny + 0.5) * 100).toFixed(2)}%`);
        element.style.setProperty('--spot', '1');
      }
      kick();
    };

    const onLeave = () => {
      target.x = 0;
      target.y = 0;
      if (spotlight) element.style.setProperty('--spot', '0');
      kick();
    };

    element.addEventListener('pointermove', onMove);
    element.addEventListener('pointerleave', onLeave);
    return () => {
      element.removeEventListener('pointermove', onMove);
      element.removeEventListener('pointerleave', onLeave);
      if (frame) cancelAnimationFrame(frame);
    };
  }, [pull, tilt, spotlight, reduced]);

  return ref;
}

/** How far an element has been read through, 0 to 1, read once per frame. */
export function useScrollProgress<T extends HTMLElement>(): { ref: RefObject<T | null>; progress: number } {
  const ref = useRef<T | null>(null);
  const [progress, setProgress] = useState(0);

  useEffect(() => {
    const element = ref.current;
    if (!element) return;
    let frame = 0;

    const read = () => {
      frame = 0;
      const rect = element.getBoundingClientRect();
      const span = rect.height + window.innerHeight * 0.5;
      const seen = window.innerHeight * 0.75 - rect.top;
      setProgress(span > 0 ? Math.min(1, Math.max(0, seen / span)) : 0);
    };

    const onScroll = () => {
      if (!frame) frame = requestAnimationFrame(read);
    };

    read();
    window.addEventListener('scroll', onScroll, { passive: true });
    window.addEventListener('resize', onScroll);
    return () => {
      window.removeEventListener('scroll', onScroll);
      window.removeEventListener('resize', onScroll);
      if (frame) cancelAnimationFrame(frame);
    };
  }, []);

  return { ref, progress };
}

/** Page scroll, for the hairline under the top bar. */
export function usePageScroll(): { progress: number; scrolled: boolean } {
  const [state, setState] = useState({ progress: 0, scrolled: false });

  useEffect(() => {
    let frame = 0;
    const read = () => {
      frame = 0;
      const max = document.documentElement.scrollHeight - window.innerHeight;
      const y = window.scrollY;
      setState({ progress: max > 0 ? Math.min(1, y / max) : 0, scrolled: y > 12 });
    };
    const onScroll = () => {
      if (!frame) frame = requestAnimationFrame(read);
    };
    read();
    window.addEventListener('scroll', onScroll, { passive: true });
    window.addEventListener('resize', onScroll);
    return () => {
      window.removeEventListener('scroll', onScroll);
      window.removeEventListener('resize', onScroll);
      if (frame) cancelAnimationFrame(frame);
    };
  }, []);

  return state;
}

/** Counts to a number once, with an ease-out. Reduced motion jumps to the end. */
export function useCountUp(value: number, duration = 820): number {
  const reduced = useReducedMotion();
  const [shown, setShown] = useState(reduced ? value : 0);
  const from = useRef(reduced ? value : 0);

  useEffect(() => {
    if (reduced) {
      from.current = value;
      setShown(value);
      return;
    }
    const start = performance.now();
    const begin = from.current;
    let frame = 0;
    const tick = (time: number) => {
      const k = Math.min(1, (time - start) / duration);
      const eased = 1 - Math.pow(1 - k, 3);
      setShown(begin + (value - begin) * eased);
      if (k < 1) {
        frame = requestAnimationFrame(tick);
      } else {
        from.current = value;
      }
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [value, duration, reduced]);

  return shown;
}
