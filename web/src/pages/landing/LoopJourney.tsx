import { useLayoutEffect, useRef } from 'react';
import { ScrollTrigger, prefersReducedMotion } from './useGsap';

/**
 * The mark comes apart into the loop the harness actually runs.
 *
 * Scroll drives it: the H splits into its two stems and the crossbar, the three
 * pieces take the place of plan / tool / observe, and they pull back into one
 * spinning loop with the run counters underneath. Then the trace slides in and
 * the section hands the page back. Everything is drawn on one canvas from the
 * mark's own geometry, so the pieces are the real letter, not a redraw.
 */

type Piece = {
  d: string;
  cx: number;
  cy: number;
  label: string;
};

const PIECES: Piece[] = [
  { d: 'M4 2 L34 14 L33 49 L33 71 L34 96 L9 108 Z', cx: 21, cy: 55, label: 'plan' },
  { d: 'M33 49 C42 48 56 40 67 40 L67 61 C56 61 42 69 33 71 Z', cx: 50, cy: 55, label: 'tool' },
  { d: 'M66 14 L96 2 L91 108 L66 96 L67 61 L67 40 Z', cx: 78, cy: 55, label: 'observe' }
];

// Half of each piece's own height and how much it grows once it leaves the mark.
// The crossbar is the smallest of the three, so it gets the most room.
const HALF_H = [53, 16, 53];
const GROW = [1, 1.35, 1];

const TRACE = [
  ['step 1', 'plan', 'what changed in the router?'],
  ['step 2', 'tool', 'run_command exit 1'],
  ['step 3', 'observe', 'the registry test is failing'],
  ['done', '4 steps', '14.21s']
];

const clamp01 = (v: number) => (v < 0 ? 0 : v > 1 ? 1 : v);
const seg = (p: number, a: number, b: number) => clamp01((p - a) / (b - a));
const smooth = (t: number) => t * t * (3 - 2 * t);
const lerp = (a: number, b: number, t: number) => a + (b - a) * t;

export default function LoopJourney() {
  const rootRef = useRef<HTMLDivElement | null>(null);
  const stageRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);

  useLayoutEffect(() => {
    const root = rootRef.current;
    const stage = stageRef.current;
    const canvas = canvasRef.current;
    if (!root || !stage || !canvas) return;

    const ctx = canvas.getContext('2d');
    if (!ctx) return;

    const paths = PIECES.map((piece) => new Path2D(piece.d));
    const labels = Array.from(stage.querySelectorAll<HTMLElement>('.lp-journey__node'));
    const counters = stage.querySelector<HTMLElement>('.lp-journey__counters');
    const trace = stage.querySelector<HTMLElement>('.lp-journey__trace');
    const hint = stage.querySelector<HTMLElement>('.lp-journey__hint');
    const captions = Array.from(stage.querySelectorAll<HTMLElement>('.lp-journey__cap'));
    const capWindows: Array<[number, number]> = [
      [0.2, 0.4],
      [0.46, 0.66],
      [0.68, 0.9]
    ];
    const stepEls = counters ? Array.from(counters.querySelectorAll<HTMLElement>('b')) : [];

    let last = 0;

    const draw = (raw: number) => {
      const p = clamp01(raw);
      last = p;

      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const w = stage.clientWidth;
      const h = stage.clientHeight;
      if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
        canvas.width = Math.round(w * dpr);
        canvas.height = Math.round(h * dpr);
        canvas.style.width = `${w}px`;
        canvas.style.height = `${h}px`;
      }

      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, w, h);

      const cx = w / 2;
      const cy = h / 2;
      const scale = Math.min(h * 0.4, w * 0.34, 300) / 110;
      const triR = Math.min(w * 0.3, h * 0.26);
      const loopR = Math.min(w * 0.16, h * 0.19);

      const apart = smooth(seg(p, 0.12, 0.36));
      const loop = smooth(seg(p, 0.4, 0.6));
      const leave = smooth(seg(p, 0.88, 0.98));

      const ink = '247, 244, 236';

      // Where the three pieces sit at each stage, relative to the stage centre.
      // Each piece takes the node nearest its own side of the mark: stems up top,
      // crossbar down the middle, so the three of them never cross on the way out.
      const triangle = [
        { x: -triR * 0.92, y: -triR * 0.52, rot: -0.12 },
        { x: 0, y: triR * 0.92, rot: 0 },
        { x: triR * 0.92, y: -triR * 0.52, rot: 0.12 }
      ];
      const ring = PIECES.map((_, i) => {
        const a = -Math.PI / 2 + (i * Math.PI * 2) / 3;
        return { x: Math.cos(a) * loopR, y: Math.sin(a) * loopR, rot: a + Math.PI / 2 };
      });

      // Connector lines, before the loop takes over.
      const linkAlpha = seg(p, 0.24, 0.4) * (1 - seg(p, 0.44, 0.54));
      if (linkAlpha > 0.001) {
        ctx.strokeStyle = `rgba(${ink}, ${0.22 * linkAlpha})`;
        ctx.lineWidth = 1;
        ctx.beginPath();
        for (let i = 0; i < 3; i += 1) {
          const a = triangle[i];
          const b = triangle[(i + 1) % 3];
          ctx.moveTo(cx + a.x, cy + a.y);
          ctx.lineTo(cx + b.x, cy + b.y);
        }
        ctx.stroke();
      }

      // The loop itself.
      const ringAlpha = seg(p, 0.42, 0.58) * (1 - seg(p, 0.78, 0.86));
      if (ringAlpha > 0.001) {
        ctx.strokeStyle = `rgba(${ink}, ${0.16 * ringAlpha})`;
        ctx.lineWidth = 1;
        ctx.beginPath();
        ctx.arc(cx, cy, loopR, 0, Math.PI * 2);
        ctx.stroke();

        const spin = -Math.PI / 2 + (p - 0.42) * Math.PI * 7;
        const dotX = cx + Math.cos(spin) * loopR;
        const dotY = cy + Math.sin(spin) * loopR;
        ctx.fillStyle = `rgba(245, 200, 107, ${0.9 * ringAlpha})`;
        ctx.beginPath();
        ctx.arc(dotX, dotY, 3.5, 0, Math.PI * 2);
        ctx.fill();
      }

      // The pieces.
      PIECES.forEach((piece, i) => {
        const t1 = { x: (piece.cx - 50) * scale, y: (piece.cy - 55) * scale, rot: 0, sc: scale };
        const t2 = { x: triangle[i].x, y: triangle[i].y, rot: triangle[i].rot, sc: scale * 0.6 * GROW[i] };
        const t3 = { x: ring[i].x, y: ring[i].y, rot: ring[i].rot, sc: scale * 0.4 * GROW[i] };

        const x = lerp(lerp(t1.x, t2.x, apart), t3.x, loop);
        const y = lerp(lerp(t1.y, t2.y, apart), t3.y, loop);
        const rot = lerp(lerp(t1.rot, t2.rot, apart), t3.rot, loop);
        const sc = lerp(lerp(t1.sc, t2.sc, apart), t3.sc, loop);
        // Hold the pieces on the loop until the ring itself goes, so the beat
        // reads as one filled loop instead of a bare circle.
        const alpha = 1 - seg(p, 0.78, 0.86);

        if (alpha <= 0.001) return;
        ctx.save();
        ctx.translate(cx + x, cy + y);
        ctx.rotate(rot);
        ctx.scale(sc, sc);
        ctx.translate(-piece.cx, -piece.cy);
        ctx.globalAlpha = alpha * (1 - leave);
        ctx.fillStyle = `rgb(${ink})`;
        ctx.fill(paths[i]);
        ctx.restore();
      });

      // Labels ride the pieces, dropped clear of them.
      labels.forEach((el, i) => {
        const x = lerp(lerp((PIECES[i].cx - 50) * scale, triangle[i].x, apart), ring[i].x, loop);
        const y = lerp(lerp((PIECES[i].cy - 55) * scale, triangle[i].y, apart), ring[i].y, loop);
        const sc = lerp(lerp(scale, scale * 0.6 * GROW[i], apart), scale * 0.4 * GROW[i], loop);
        const labelDrop = sc * HALF_H[i] + 16;
        const nodeAlpha = seg(p, 0.2, 0.32) * (1 - seg(p, 0.6, 0.7)) * (1 - leave);
        el.style.opacity = String(nodeAlpha);
        el.style.transform = `translate(-50%, -50%) translate(${cx + x}px, ${cy + y + labelDrop}px)`;
      });

      // Counters tick up as the loop closes.
      if (counters) {
        // On a phone the trace panel sits right where the counters are, so they
        // leave as it arrives instead of piling up on top of it.
        const countOut = w < 860 ? seg(p, 0.58, 0.66) : seg(p, 0.72, 0.82);
        const countAlpha = seg(p, 0.48, 0.6) * (1 - countOut);
        counters.style.opacity = String(countAlpha);
        const t = smooth(seg(p, 0.48, 0.66));
        const values = ['4', `${(14.21 * t).toFixed(2)}s`, `$${(0.0019 * t).toFixed(4)}`];
        stepEls.forEach((el, i) => {
          el.textContent = values[i] ?? el.textContent;
        });
      }

      // The trace slides in and settles.
      if (trace) {
        const traceIn = smooth(seg(p, 0.64, 0.8));
        const traceOut = seg(p, 0.92, 1);
        trace.style.opacity = String(traceIn * (1 - traceOut));
        trace.style.transform = `translateY(-50%) translateX(${(1 - traceIn) * 44}px)`;
      }

      captions.forEach((el, i) => {
        const [a, b] = capWindows[i] ?? [0, 0];
        const alpha = smooth(seg(p, a, a + 0.05)) * (1 - smooth(seg(p, b - 0.05, b)));
        el.style.opacity = String(alpha * (1 - leave));
        el.style.transform = `translate(-50%, ${(1 - smooth(seg(p, a, a + 0.07))) * 12}px)`;
      });

      if (hint) {
        hint.style.opacity = String((1 - seg(p, 0.02, 0.1)) * 0.9);
      }
    };

    draw(0);

    const reduced = prefersReducedMotion();
    if (reduced) {
      draw(0.5);
      return;
    }

    const trigger = ScrollTrigger.create({
      trigger: root,
      start: 'top top',
      end: 'bottom bottom',
      scrub: true,
      onUpdate: (self) => draw(self.progress)
    });

    const onResize = () => draw(last);
    window.addEventListener('resize', onResize);

    return () => {
      trigger.kill();
      window.removeEventListener('resize', onResize);
    };
  }, []);

  return (
    <section className="lp-journey" ref={rootRef} aria-label="how a run moves">
      <div className="lp-journey__stage" ref={stageRef}>
        <canvas className="lp-journey__canvas" ref={canvasRef} aria-hidden="true" />

        {PIECES.map((piece) => (
          <span className="lp-journey__node" key={piece.label} aria-hidden="true">
            {piece.label}
          </span>
        ))}

        <div className="lp-journey__counters" aria-hidden="true">
          <span>
            steps <b>4</b>
          </span>
          <span>
            time <b>0.00s</b>
          </span>
          <span>
            cost <b>$0.0000</b>
          </span>
        </div>

        <div className="lp-journey__trace" aria-hidden="true">
          {TRACE.map(([step, kind, text]) => (
            <div className="lp-journey__row" key={step}>
              <span className="lp-journey__step">{step}</span>
              <span className="lp-journey__kind">{kind}</span>
              <span className="lp-journey__text">{text}</span>
            </div>
          ))}
        </div>

        <div className="lp-journey__caps" aria-hidden="true">
          <span className="lp-journey__cap">one loop</span>
          <span className="lp-journey__cap">real tools</span>
          <span className="lp-journey__cap">a trace of every step it took</span>
        </div>

        <p className="lp-journey__hint">scroll</p>
      </div>
    </section>
  );
}
