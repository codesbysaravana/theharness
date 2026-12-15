type Props = {
  className?: string;
};

/**
 * The harness mark: a single H cut like a bolt.
 *
 * One closed path, no strokes, so it stays crisp at splash size and at nav size.
 * The stem ends are sheared on a steep diagonal and the crossbar is a curved
 * ribbon that rises from the left stem to the right one, so it reads as a bolt
 * running through the letter instead of a flat bar. Filled with currentColor so
 * the callers own the colour.
 */
export default function BoltH({ className = '' }: Props) {
  return (
    <svg className={className} viewBox="0 0 100 110" aria-hidden="true" focusable="false">
      <path
        d="M4 2 L34 14 L33 49 C42 48 56 40 67 40 L66 14 L96 2 L91 108 L66 96 L67 61 C56 61 42 69 33 71 L34 96 L9 108 Z"
        fill="currentColor"
      />
    </svg>
  );
}
