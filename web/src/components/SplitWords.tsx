import type { CSSProperties } from 'react';
import { useReveal } from '../lib/motion';

type Props = {
  text: string;
  className?: string;
  /** Milliseconds before the first word moves. */
  delay?: number;
};

/**
 * Word-by-word mask reveal: each word climbs out of its own overflow box,
 * 26ms apart, on an expo-out curve. The words are real text, so selection,
 * screen readers and search still see a normal sentence.
 */
export default function SplitWords({ text, className = '', delay = 0 }: Props) {
  const { ref, revealed } = useReveal<HTMLSpanElement>({ onScroll: true });

  return (
    <span
      ref={ref}
      className={`split ${className}`.trim()}
      data-revealed={revealed}
      style={{ '--split-delay': `${delay}ms` } as CSSProperties}
    >
      {text.split(' ').map((word, index) => (
        <span className="split__w" key={`${word}-${index}`}>
          <span className="split__i" style={{ '--i': index } as CSSProperties}>
            {word}
          </span>
        </span>
      ))}
    </span>
  );
}
