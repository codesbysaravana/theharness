/**
 * Reads the unified diff text that get_diff returns, and builds the same shape from an edit_file or
 * write_file call, so the console can show changes as a diff instead of as JSON.
 */

export type DiffLineKind = 'add' | 'del' | 'ctx' | 'note';

export interface DiffLine {
  kind: DiffLineKind;
  text: string;
  oldNo?: number;
  newNo?: number;
}

export interface DiffHunk {
  header: string;
  lines: DiffLine[];
}

export type DiffFileStatus = 'modified' | 'added' | 'deleted' | 'renamed' | 'binary';

export interface DiffFile {
  path: string;
  status: DiffFileStatus;
  added: number;
  removed: number;
  hunks: DiffHunk[];
}

export interface ParsedDiff {
  files: DiffFile[];
  /** Lines that belong to no file: a truncation notice, "No changes: ...", a skipped-files note. */
  trailer: string[];
}

const FILE_HEADER = /^diff --git a\/(.+?) b\/(.+)$/;
const HUNK_HEADER = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/;

export function parseUnifiedDiff(text: string): ParsedDiff {
  const files: DiffFile[] = [];
  const trailer: string[] = [];
  let file: DiffFile | null = null;
  let hunk: DiffHunk | null = null;
  let oldNo = 0;
  let newNo = 0;

  const lines = text.split('\n');
  if (lines.length > 0 && lines[lines.length - 1] === '') lines.pop();

  for (const line of lines) {
    const header = FILE_HEADER.exec(line);
    if (header) {
      file = { path: header[2], status: 'modified', added: 0, removed: 0, hunks: [] };
      files.push(file);
      hunk = null;
      continue;
    }

    const hunkHeader = HUNK_HEADER.exec(line);
    if (hunkHeader) {
      if (!file) {
        file = { path: '(unknown file)', status: 'modified', added: 0, removed: 0, hunks: [] };
        files.push(file);
      }
      hunk = { header: line, lines: [] };
      file.hunks.push(hunk);
      oldNo = Number(hunkHeader[1]);
      newNo = Number(hunkHeader[2]);
      continue;
    }

    if (file && hunk) {
      const first = line[0];
      if (first === '+') {
        hunk.lines.push({ kind: 'add', text: line.slice(1), newNo: newNo++ });
        file.added++;
        continue;
      }
      if (first === '-') {
        hunk.lines.push({ kind: 'del', text: line.slice(1), oldNo: oldNo++ });
        file.removed++;
        continue;
      }
      if (first === ' ' || line === '') {
        hunk.lines.push({ kind: 'ctx', text: line.slice(1), oldNo: oldNo++, newNo: newNo++ });
        continue;
      }
      if (first === '\\') {
        hunk.lines.push({ kind: 'note', text: line });
        continue;
      }
      // Anything else ends the diff body: a notice appended after the last hunk.
      hunk = null;
      file = null;
      trailer.push(line);
      continue;
    }

    if (file) {
      if (line.startsWith('new file mode')) file.status = 'added';
      else if (line.startsWith('deleted file mode')) file.status = 'deleted';
      else if (line.startsWith('rename from') || line.startsWith('rename to')) file.status = 'renamed';
      else if (line.startsWith('Binary files')) file.status = 'binary';
      else if (line.startsWith('+++ b/') && file.path === '(unknown file)') file.path = line.slice(6);
      // index, ---, +++, similarity and mode lines carry nothing the reader needs
      continue;
    }

    if (line.trim()) trailer.push(line);
  }

  return { files, trailer };
}

function splitLines(text: string): string[] {
  if (text === '') return [];
  const lines = text.split('\n');
  if (lines[lines.length - 1] === '') lines.pop();
  return lines;
}

/** What an edit_file call changed: the target text out, the replacement in. */
export function editToDiff(path: string, target: string, replacement: string): ParsedDiff {
  const removed = splitLines(target);
  const added = splitLines(replacement);
  const lines: DiffLine[] = [
    ...removed.map((text): DiffLine => ({ kind: 'del', text })),
    ...added.map((text): DiffLine => ({ kind: 'add', text }))
  ];
  return {
    files: [
      {
        path,
        status: 'modified',
        added: added.length,
        removed: removed.length,
        hunks: [{ header: 'edit_file: one exact replacement', lines }]
      }
    ],
    trailer: []
  };
}

/** What a write_file call wrote: the whole file, shown as added lines. */
export function writeToDiff(path: string, content: string): ParsedDiff {
  const added = splitLines(content);
  return {
    files: [
      {
        path,
        status: 'added',
        added: added.length,
        removed: 0,
        hunks: [
          {
            header: 'write_file: the whole file as written',
            lines: added.map((text, index): DiffLine => ({ kind: 'add', text, newNo: index + 1 }))
          }
        ]
      }
    ],
    trailer: []
  };
}
