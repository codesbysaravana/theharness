import assert from 'node:assert/strict';
import { test } from 'node:test';
import { editToDiff, parseUnifiedDiff, writeToDiff } from '../src/lib/diff.ts';

const TWO_FILES = [
  'diff --git a/src/a.txt b/src/a.txt',
  'index 1111111..2222222 100644',
  '--- a/src/a.txt',
  '+++ b/src/a.txt',
  '@@ -1,3 +1,4 @@',
  ' one',
  '-two',
  '+TWO',
  '+two and a half',
  ' three',
  'diff --git a/new.md b/new.md',
  'new file mode 100644',
  '--- /dev/null',
  '+++ b/new.md',
  '@@ -0,0 +1,2 @@',
  '+# title',
  '+body',
  ''
].join('\n');

test('reads files, counts and line numbers from a unified diff', () => {
  const parsed = parseUnifiedDiff(TWO_FILES);
  assert.equal(parsed.files.length, 2);
  assert.deepEqual(parsed.trailer, []);

  const [a, b] = parsed.files;
  assert.equal(a.path, 'src/a.txt');
  assert.equal(a.status, 'modified');
  assert.equal(a.added, 2);
  assert.equal(a.removed, 1);
  assert.deepEqual(
    a.hunks[0].lines.map((l) => [l.kind, l.oldNo, l.newNo, l.text]),
    [
      ['ctx', 1, 1, 'one'],
      ['del', 2, undefined, 'two'],
      ['add', undefined, 2, 'TWO'],
      ['add', undefined, 3, 'two and a half'],
      ['ctx', 3, 4, 'three']
    ]
  );

  assert.equal(b.path, 'new.md');
  assert.equal(b.status, 'added');
  assert.equal(b.added, 2);
});

test('a binary file is a file with no hunks', () => {
  const parsed = parseUnifiedDiff(
    ['diff --git a/logo.png b/logo.png', 'new file mode 100644', 'Binary files /dev/null and b/logo.png differ', ''].join('\n')
  );
  assert.equal(parsed.files[0].status, 'binary');
  assert.equal(parsed.files[0].hunks.length, 0);
});

test('a notice after the last hunk goes to the trailer, not into the file', () => {
  const parsed = parseUnifiedDiff(
    ['diff --git a/x b/x', '--- a/x', '+++ b/x', '@@ -1 +1 @@', '-a', '+b', '...[truncated at 60000 characters; pass path to get_diff to report on one directory]'].join('\n')
  );
  assert.equal(parsed.files[0].added, 1);
  assert.equal(parsed.files[0].removed, 1);
  assert.equal(parsed.trailer.length, 1);
  assert.match(parsed.trailer[0], /truncated/);
});

test('text that is not a diff has no files and keeps its words', () => {
  const parsed = parseUnifiedDiff('No changes: the workspace repository matches HEAD (nothing modified, staged or untracked).');
  assert.equal(parsed.files.length, 0);
  assert.equal(parsed.trailer.length, 1);
});

test('a removed line that starts with dashes is still a removed line inside a hunk', () => {
  const parsed = parseUnifiedDiff(['diff --git a/x b/x', '--- a/x', '+++ b/x', '@@ -1,2 +1,1 @@', '--- yaml separator', ' keep'].join('\n'));
  assert.equal(parsed.files[0].removed, 1);
  assert.equal(parsed.files[0].hunks[0].lines[0].text, '-- yaml separator');
});

test('edit_file and write_file calls become the same shape', () => {
  const edit = editToDiff('src/b.txt', 'old line\nsecond', 'new line');
  assert.equal(edit.files[0].removed, 2);
  assert.equal(edit.files[0].added, 1);
  assert.deepEqual(edit.files[0].hunks[0].lines.map((l) => l.kind), ['del', 'del', 'add']);

  const write = writeToDiff('README.md', 'a\nb\n');
  assert.equal(write.files[0].status, 'added');
  assert.equal(write.files[0].added, 2);
  assert.deepEqual(write.files[0].hunks[0].lines.map((l) => l.newNo), [1, 2]);
});
