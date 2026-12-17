import assert from 'node:assert/strict';
import { test } from 'node:test';
import { diffForEvent } from '../src/lib/diffForEvent.ts';
import type { TraceEvent } from '../src/lib/harness.ts';

function tool(label: string, detail: Array<[string, string]>, meta?: string): TraceEvent {
  return { id: 'e1', kind: 'tool', depth: 2, label, detail, meta };
}

test('get_diff output becomes files', () => {
  const diff = diffForEvent(
    tool('get_diff', [
      ['call_id', 'c1'],
      ['output', ['diff --git a/a.txt b/a.txt', '--- a/a.txt', '+++ b/a.txt', '@@ -1 +1 @@', '-old', '+new'].join('\n')]
    ])
  );
  assert.equal(diff?.files.length, 1);
  assert.equal(diff?.files[0].path, 'a.txt');
  assert.equal(diff?.files[0].added, 1);
});

test('get_diff that found nothing shows no diff', () => {
  const diff = diffForEvent(tool('get_diff', [['output', 'No changes: the workspace repository matches HEAD.']]));
  assert.equal(diff, null);
});

test('edit_file arguments become a diff of the replacement', () => {
  const args = JSON.stringify({ path: 'src/app.py', target: 'print("hi")', replacement: 'print("hello")' });
  const diff = diffForEvent(tool('edit_file', [['arguments', args]]));
  assert.equal(diff?.files[0].path, 'src/app.py');
  assert.equal(diff?.files[0].removed, 1);
  assert.equal(diff?.files[0].added, 1);
  assert.equal(diff?.files[0].hunks[0].lines[0].kind, 'del');
});

test('write_file arguments become one added file', () => {
  const args = JSON.stringify({ path: 'notes.md', content: '# a\n# b\n' });
  const diff = diffForEvent(tool('write_file', [['arguments', args]]));
  assert.equal(diff?.files[0].status, 'added');
  assert.equal(diff?.files[0].added, 2);
});

test('other tools and unreadable arguments get no diff', () => {
  assert.equal(diffForEvent(tool('run_command', [['arguments', '{"command":"ls"}']])), null);
  assert.equal(diffForEvent(tool('edit_file', [['arguments', '{not json']])), null);
  assert.equal(diffForEvent({ id: 'm', kind: 'message', depth: 1, label: 'output_text' }), null);
});

test('a tool call with no detail at all is left alone', () => {
  assert.equal(diffForEvent({ id: 'e2', kind: 'tool', depth: 2, label: 'get_diff' }), null);
});
