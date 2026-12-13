import { useLayoutEffect, useRef, type DependencyList, type RefObject } from 'react';
import gsap from 'gsap';
import { ScrollTrigger } from 'gsap/ScrollTrigger';

gsap.registerPlugin(ScrollTrigger);

export { gsap, ScrollTrigger };

export function prefersReducedMotion(): boolean {
  return typeof window !== 'undefined' && window.matchMedia('(prefers-reduced-motion: reduce)').matches;
}

/**
 * One GSAP context per component, scoped to its root element. Everything
 * created inside it is reverted on unmount, so leaving the landing page cannot
 * leave a ScrollTrigger behind for the console routes.
 */
export function useGsapScope<T extends HTMLElement = HTMLDivElement>(
  setup: (scope: T) => void,
  deps: DependencyList = []
): RefObject<T | null> {
  const root = useRef<T | null>(null);

  useLayoutEffect(() => {
    const element = root.current;
    if (!element) return;
    const context = gsap.context(() => setup(element), element);
    return () => context.revert();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps);

  return root;
}
