import type { TraceEvent } from './harness';
import { editToDiff, parseUnifiedDiff, writeToDiff, type ParsedDiff } from './diff.ts';

function detailValue(event: TraceEvent, key: string): string | undefined {
  return event.detail?.find(([name]) => name === key)?.[1];
}

function argsOf(event: TraceEvent): Record<string, unknown> | null {
  const raw = detailValue(event, 'arguments') ?? event.meta;
  if (!raw) return null;
  try {
    const parsed: unknown = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? (parsed as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

function str(args: Record<string, unknown>, key: string): string {
  const value = args[key];
  return typeof value === 'string' ? value : '';
}

/**
 * The change a tool call made, in the shape the console draws: get_diff's own text, or the edit_file
 * and write_file arguments rebuilt as a diff. Anything else, or a call whose arguments did not parse,
 * gets null and the plain key/value detail.
 */
export function diffForEvent(event: TraceEvent): ParsedDiff | null {
  if (event.kind !== 'tool') return null;

  if (event.label === 'get_diff') {
    const output = detailValue(event, 'output');
    if (!output) return null;
    const parsed = parseUnifiedDiff(output);
    return parsed.files.length > 0 ? parsed : null;
  }

  const args = argsOf(event);
  if (!args) return null;
  const path = str(args, 'path');
  if (!path) return null;

  if (event.label === 'edit_file') {
    const target = str(args, 'target');
    const replacement = str(args, 'replacement');
    if (!target && !replacement) return null;
    return editToDiff(path, target, replacement);
  }

  if (event.label === 'write_file') {
    const content = str(args, 'content');
    return content ? writeToDiff(path, content) : null;
  }

  return null;
}
