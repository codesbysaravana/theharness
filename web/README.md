# web/ — the harness console

Frontend only. No server code, no build coupling to Maven: this folder has its own
`package.json`, and `pom.xml` never reads it.

## Run it

```bash
cd web
npm install
npm run dev        # http://localhost:5173
npm run build      # typecheck + bundle into web/dist
npm run preview    # serve the built bundle
```

## Stack

| Piece | Why |
| --- | --- |
| React 19 + Vite | the stack you asked for; `tsc -b` runs before every build |
| `react-router-dom` | client-side routes: `/`, `/runs`, `/runs/:runId`, `/signin` |
| `lenis` | smooth document scrolling, including route-change scroll reset |
| React Bits | three copy-in components, vendored in `src/components/reactbits` (see its README) |
| Geist / Geist Mono (`@fontsource-variable`) | self-hosted, so the console renders the same offline |

## The landing page

`/` is a marketing page, and it is deliberately separate from the console:

- It is a lazy route in `src/App.tsx`, outside `Shell`, so it never passes through the auth gate.
- `src/pages/landing/` is the only place that imports `gsap` and `ScrollTrigger`. Vite puts them in
  their own chunk (`LandingPage-*.js`), so the console bundle does not grow.
- Its styles live in `src/pages/landing/landing.css`, scoped under `.lp`. It reads the tokens in
  `tokens.css` and writes none of them.
- `src/pages/landing/data.ts` holds the copy, the endpoint list and the demo trace. The trace is
  illustrative and the page labels it that way.

## Where things live

```
src/
  lib/harness.ts        ← ALL data. mock today, one module to swap.
  lib/format.ts         durations, costs, relative times
  lib/hooks.ts          useRun (subscription), useNow (1s tick)
  components/Shell.tsx  top bar, page frame, footer, grain overlay
  components/TraceTree.tsx   the trace reader + tool-call expansion
  pages/RunsPage.tsx    runs list
  pages/RunPage.tsx     single run: header, request, trace
  pages/SignInPage.tsx  admin sign-in card
  styles/               tokens + one file per screen
```

## Replacing the mock

`src/lib/harness.ts` is the only file that knows where data comes from. It exports
`listRuns()`, `getRun()`, `subscribeRun()` and `signIn()`. The harness today exposes
`GET /health`, `POST /chat`, `POST /resume` and writes `runs/<runId>.json` through
`FileRunStore`; there is no list endpoint and no stream yet, so a real swap needs:

1. `GET /runs` returning `RunSummary[]` (read the `runs/` folder, or index it).
2. `GET /runs/:id` returning a `Run` built from the stored `RunRecord`.
3. A stream (`GET /runs/:id/events` as SSE, or a WebSocket) so `subscribeRun` can push
   instead of replaying scripted delays.

Until then every number on screen is fabricated, and the footer says so.

## Design rules this follows

- Near-black ground, 1px hairlines instead of shadows, no gradients.
- Colour only for status: green completed, red failed, gold reserved for the accent
  (brand dot, active nav, primary action, the live pulse).
- Run header is one title plus one small-text row: status glyph, elapsed, model, run id.
- Trace nesting is indentation only; latency and cost are right-aligned on every row.
- `[ trace ]` and a live counter share a baseline on the streaming panel.

## Metadata

`index.html` carries the title pattern (`Runs · theharness console`, set per route in
`useDocumentTitle`), description, theme-color, OG and Twitter tags, and `public/og.png`
(the 1200x630 share card, generated from the product's own type and trace rows).
`public/robots.txt` disallows indexing: this is a single-admin console.

One thing to change before deploying: `og:image` and `twitter:image` are relative
(`/og.png`). Social crawlers need absolute URLs, so set them to
`https://<your-origin>/og.png` when there is a real origin.
