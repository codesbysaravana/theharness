# React Bits components (vendored)

Copied from [reactbits.dev](https://reactbits.dev) (repo: `DavidHDev/react-bits`, MIT licence).
They are copy-in components, not an npm dependency, so the source sits here and is edited locally.

| Component | Upstream path | Why it is here |
| --- | --- | --- |
| `StatusMark` | `src/ts-default/Micro/StatusMark` | The status glyph in the run header and the runs table: pending ring → spinning arc → check / cross. Animates between states, which is what a run status actually does. |
| `Counter` | `src/ts-default/Components/Counter` | The live counters on the `[ trace ]` bar (events, tokens, cost). Odometer digits that roll as values arrive, instead of text that snaps. |
| `Noise` | `src/ts-default/Animations/Noise` | A fine grain over the near-black ground so large flat areas have texture without a gradient or a glow. Runs at 12fps and ~2% opacity. |

Deliberately left out: background effects (Aurora, Grainient, Threads), card treatments
(SpotlightCard, TiltedCard, BorderGlow), and `AnimatedList` (it brings `@hugeicons/react`
and a card layout that fights the hairline table). None of them survive contact with a
console that is supposed to look like a tool.

Local edits: `StatusMark` is used with `strike={false}` so completed rows are not struck
through; nothing else was changed apart from removing unused props at the call sites.
