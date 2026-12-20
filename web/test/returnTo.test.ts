import assert from 'node:assert/strict';
import { test } from 'node:test';
import { DEFAULT_AFTER_SIGN_IN, afterSignIn } from '../src/lib/returnTo.ts';

test('a deep link survives sign-in', () => {
  const target = afterSignIn({ from: { pathname: '/runs/01J8Z0Q4', search: '', hash: '' } });
  assert.equal(target, '/runs/01J8Z0Q4');
});

test('the query and fragment of the link are kept', () => {
  const target = afterSignIn({ from: { pathname: '/runs/01J8Z0Q4', search: '?tab=trace', hash: '#call-3' } });
  assert.equal(target, '/runs/01J8Z0Q4?tab=trace#call-3');
});

test('a conversation deep link is kept too', () => {
  assert.equal(afterSignIn({ from: { pathname: '/conversations/abc' } }), '/conversations/abc');
});

test('no remembered page lands on the runs list', () => {
  assert.equal(afterSignIn(undefined), DEFAULT_AFTER_SIGN_IN);
  assert.equal(afterSignIn(null), DEFAULT_AFTER_SIGN_IN);
  assert.equal(afterSignIn({}), DEFAULT_AFTER_SIGN_IN);
  assert.equal(afterSignIn({ from: null }), DEFAULT_AFTER_SIGN_IN);
  assert.equal(afterSignIn({ from: { search: '?x=1' } }), DEFAULT_AFTER_SIGN_IN);
});

test('signing in from the sign-in page itself does not loop', () => {
  assert.equal(afterSignIn({ from: { pathname: '/signin' } }), DEFAULT_AFTER_SIGN_IN);
});

test('a link that leaves the console is not followed after sign-in', () => {
  assert.equal(afterSignIn({ from: { pathname: '//evil.example/runs' } }), DEFAULT_AFTER_SIGN_IN);
  assert.equal(afterSignIn({ from: { pathname: 'https://evil.example' } }), DEFAULT_AFTER_SIGN_IN);
  assert.equal(afterSignIn({ from: { pathname: '/\\evil.example' } }), DEFAULT_AFTER_SIGN_IN);
  assert.equal(afterSignIn({ from: { pathname: 'runs/abc' } }), DEFAULT_AFTER_SIGN_IN);
});

test('junk in search and hash is dropped, not glued on', () => {
  assert.equal(afterSignIn({ from: { pathname: '/runs/a', search: 'tab=trace', hash: 'call-3' } }), '/runs/a');
});
