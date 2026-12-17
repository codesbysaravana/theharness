import type { DiffFile, DiffLine, ParsedDiff } from '../lib/diff';

/** How many lines of one file are drawn before the rest are summarised. */
const MAX_LINES_PER_FILE = 400;

const STATUS_LABEL: Record<DiffFile['status'], string> = {
  modified: 'modified',
  added: 'added',
  deleted: 'deleted',
  renamed: 'renamed',
  binary: 'binary'
};

function Gutter({ line }: { line: DiffLine }) {
  return (
    <span className="dline__gutter" aria-hidden="true">
      <span>{line.oldNo ?? ''}</span>
      <span>{line.newNo ?? ''}</span>
    </span>
  );
}

function FileBlock({ file }: { file: DiffFile }) {
  const all = file.hunks.flatMap((hunk) => hunk.lines);
  const shown = all.slice(0, MAX_LINES_PER_FILE);
  const hidden = all.length - shown.length;

  return (
    <div className="dfile">
      <div className="dfile__head">
        <span className="dfile__path">{file.path}</span>
        <span className={`chip dfile__status dfile__status--${file.status}`}>{STATUS_LABEL[file.status]}</span>
        <span className="dfile__count">
          {file.added > 0 ? <span className="dfile__added">+{file.added}</span> : null}
          {file.removed > 0 ? <span className="dfile__removed">−{file.removed}</span> : null}
        </span>
      </div>

      {file.hunks.length === 0 ? (
        <div className="dfile__empty">{file.status === 'binary' ? 'binary file, no text to show' : 'no changed lines'}</div>
      ) : (
        <div className="dfile__body">
          {shown.map((line, index) => (
            <div className={`dline dline--${line.kind}`} key={index}>
              <Gutter line={line} />
              <span className="dline__sign" aria-hidden="true">
                {line.kind === 'add' ? '+' : line.kind === 'del' ? '-' : line.kind === 'note' ? '\\' : ' '}
              </span>
              <span className="dline__text">{line.text === '' ? '\u00a0' : line.text}</span>
            </div>
          ))}
          {hidden > 0 ? <div className="dfile__empty">… {hidden} more line(s) not shown</div> : null}
        </div>
      )}
    </div>
  );
}

export default function DiffView({ diff }: { diff: ParsedDiff }) {
  if (diff.files.length === 0 && diff.trailer.length === 0) {
    return null;
  }

  const added = diff.files.reduce((total, file) => total + file.added, 0);
  const removed = diff.files.reduce((total, file) => total + file.removed, 0);

  return (
    <div className="diff">
      {diff.files.length > 0 ? (
        <div className="diff__summary">
          <span>
            {diff.files.length} file{diff.files.length === 1 ? '' : 's'}
          </span>
          <span className="dfile__added">+{added}</span>
          <span className="dfile__removed">−{removed}</span>
        </div>
      ) : null}

      {diff.files.map((file) => (
        <FileBlock file={file} key={file.path} />
      ))}

      {diff.trailer.map((line, index) => (
        <div className="diff__note" key={index}>
          {line}
        </div>
      ))}
    </div>
  );
}
