/**
 * Dollars per million tokens, per model. A model that is not here gets no cost figure at all: the
 * console used to price every run at one model's rates, which is a number that means nothing for any
 * other model. Adding a model means adding its published price, not guessing one.
 */
const RATES: Record<string, { in: number; out: number }> = {
  'gpt-4o-mini': { in: 0.15, out: 0.6 }
};

export const costOf = (model: string, tokensIn = 0, tokensOut = 0): number | undefined => {
  const rate = RATES[model];
  if (!rate) {
    return undefined;
  }
  return (tokensIn / 1_000_000) * rate.in + (tokensOut / 1_000_000) * rate.out;
};
