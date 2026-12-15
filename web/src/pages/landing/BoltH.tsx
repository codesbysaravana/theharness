type Props = {
  className?: string;
};

/**
 * The harness mark: a single H cut like a bolt.
 *
 * One closed path, no strokes, so it stays crisp at splash size and at 16px.
 * The stem ends are sheared on a steep diagonal and the crossbar steps up in
 * the middle, which is what gives the counters their lightning notch instead of
 * a plain right angle. Filled with currentColor so the callers own the colour.
 */
export default function BoltH({ className = '' }: Props) {
  return (
    <svg className={className} viewBox="0 0 100 110" aria-hidden="true" focusable="false">
      <path
        d="M4 2 L34 14 L33 45 L44 33 L56 33 L67 45 L66 14 L96 2 L91 108 L66 96 L67 65 L56 53 L44 53 L33 65 L34 96 L9 108 Z"
        fill="currentColor"
      />
    </svg>
  );
}
