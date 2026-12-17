import assert from 'node:assert/strict';
import { test } from 'node:test';
import { costOf } from '../src/lib/rates.ts';

test('a model with a published rate is priced', () => {
  const cost = costOf('gpt-4o-mini', 1_000_000, 1_000_000);
  assert.equal(cost, 0.75);
});

test('a model with no rate gets no figure at all, not a borrowed one', () => {
  assert.equal(costOf('gpt-5.5', 1_000_000, 1_000_000), undefined);
  assert.equal(costOf('', 1_000, 1_000), undefined);
});
