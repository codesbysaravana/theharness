import { authorizedFetch } from './auth';
import { costOf } from './rates';

export { signIn, signUp, signOut, useAuth, restoreSession, authorizedFetch, isAuthenticated } from './auth';

export type RunStatus = 'IN_PROGRESS' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'INTERRUPTED' | 'CANCELLED';
export type ToolCallStatus = 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED';
export type TraceKind = 'step' | 'request' | 'tool' | 'stdout' | 'message' | 'error' | 'sandbox';

export interface ToolCall {
  callId: string;
  name: string;
  arguments: string;
  status: ToolCallStatus;
  output: string | null;
}

export interface TraceEvent {
  id: string;
  /** Epoch millis from the harness clock when the event was made. */
  ts?: number;
  kind: TraceKind;
  depth: number;
  label: string;
  meta?: string;
  detail?: Array<[string, string]>;
  latencyMs?: number;
  costUsd?: number;
  tokensIn?: number;
  tokensOut?: number;
  status?: ToolCallStatus;
  error?: string;
}

/**
 * Why a run stopped: the thrown class, its message and its frames. The run's `error` is the sentence
 * a reader sees; this is the machine detail behind it.
 */
export interface Failure {
  at: number;
  kind?: string;
  exception?: string;
  message?: string;
  stackTrace?: string;
  step?: number;
}

export interface Run {
  runId: string;
  userId?: string;
  containerId?: string;
  conversationId?: string;
  title: string;
  prompt: string;
  status: RunStatus;
  model: string;
  maxSteps: number;
  startedAt: number;
  endedAt?: number;
  events: TraceEvent[];
  finalResponse?: string;
  error?: string;
  failure?: Failure;
  hasInterruptedTool?: boolean;
}

export interface RunSummary {
  runId: string;
  userId?: string;
  containerId?: string;
  conversationId?: string;
  title: string;
  prompt: string;
  status: RunStatus;
  model: string;
  steps: number;
  maxSteps: number;
  tokens: number;
  costUsd: number;
  elapsedMs: number;
  startedAt: number;
  error?: string;
}

export const MAX_TOOL_STEPS = 12;
export const SERVER = ':8082';

interface BackendFailure {
  at: number;
  kind?: string;
  exception?: string;
  message?: string;
  stack_trace?: string;
  step?: number;
}

interface BackendRunSummary {
  run_id: string;
  user_id?: string;
  conversation_id?: string;
  status: RunStatus;
  step: number;
  container_id?: string;
  prompt?: string;
  error?: string;
  started_at?: number;
  ended_at?: number;
  tokens?: number;
  failure?: BackendFailure;
}

interface BackendTraceEvent {
  id: string;
  /** Epoch millis from the harness clock when the event was made. */
  ts?: number;
  kind: TraceKind;
  depth: number;
  label: string;
  meta?: string;
  detail?: Array<[string, string]>;
  latency_ms?: number;
  tokens_in?: number;
  tokens_out?: number;
  cost_usd?: number;
  status?: ToolCallStatus;
  error?: string;
}

interface BackendToolCall {
  call_id: string;
  name: string;
  arguments: string;
  status: ToolCallStatus;
  output?: string;
}

interface BackendRunDetail extends BackendRunSummary {
  last_response_id?: string;
  admitted_at?: number;
  sandbox_ready_at?: number;
  startup_ms?: number;
  total_ms?: number;
  first_model_call_at?: number;
  first_model_token_at?: number;
  first_tool_call_at?: number;
  sandbox_wait_ms?: number;
  queue_wait_ms?: number;
  final_response?: string;
  current_tool_calls?: BackendToolCall[];
  events?: BackendTraceEvent[];
}

export class ResumeConflictError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'ResumeConflictError';
  }
}

function titleFromPrompt(prompt: string | undefined, runId: string): string {
  if (!prompt || !prompt.trim()) {
    return `Run ${runId.slice(0, 8)}`;
  }
  const clean = prompt.trim();
  return clean.length > 56 ? `${clean.slice(0, 56)}…` : clean;
}

function mapTraceEvent(ev: BackendTraceEvent, model: string): TraceEvent {
  const costUsd =
    ev.cost_usd ?? (ev.tokens_in !== undefined || ev.tokens_out !== undefined ? costOf(model, ev.tokens_in, ev.tokens_out) : undefined);
  return {
    id: ev.id,
    ts: ev.ts,
    kind: ev.kind,
    depth: ev.depth,
    label: ev.label,
    meta: ev.meta,
    detail: ev.detail,
    latencyMs: ev.latency_ms,
    tokensIn: ev.tokens_in,
    tokensOut: ev.tokens_out,
    costUsd,
    status: ev.status,
    error: ev.error
  };
}

/**
 * The model a run actually called, read off its own trace. The console used to print a constant here,
 * which is a lie as soon as MODEL_NAME is set: the first request event carries the model that was used.
 */
function mapFailure(failure: BackendFailure | undefined): Failure | undefined {
  if (!failure) return undefined;
  return {
    at: failure.at,
    kind: failure.kind,
    exception: failure.exception,
    message: failure.message,
    stackTrace: failure.stack_trace,
    step: failure.step
  };
}

function modelOf(events: BackendTraceEvent[]): string {
  const first = events.find((e) => e.kind === 'request' && e.meta && !e.meta.startsWith('previous_response_id'));
  return first?.meta ?? '';
}

function mapRunDetail(data: BackendRunDetail): Run {
  const model = modelOf(data.events ?? []);
  let events: TraceEvent[] = (data.events ?? []).map((ev) => mapTraceEvent(ev, model));
  if (events.length === 0 && (data.step > 0 || (data.current_tool_calls?.length ?? 0) > 0 || data.final_response)) {
    events = [];
    if (data.step > 0) {
      events.push({ id: `step-${data.step}`, kind: 'step', depth: 0, label: `step ${data.step}` });
    }
    if (data.last_response_id) {
      events.push({
        id: `req-${data.last_response_id}`,
        kind: 'request',
        depth: 1,
        label: 'POST /v1/responses',
        meta: `previous_response_id ${data.last_response_id}`
      });
    }
    for (const tc of data.current_tool_calls ?? []) {
      events.push({
        id: tc.call_id,
        kind: 'tool',
        depth: 2,
        label: tc.name,
        meta: tc.arguments || '{}',
        status: tc.status,
        detail: [
          ['call_id', tc.call_id],
          ['arguments', tc.arguments || '{}'],
          ['output', tc.output ?? '— not returned —']
        ]
      });
    }
    if (data.final_response) {
      events.push({ id: `msg-${data.run_id}`, kind: 'message', depth: 2, label: 'output_text' });
    }
  }

  const startedAt = data.started_at ?? Date.now();
  return {
    runId: data.run_id,
    userId: data.user_id,
    containerId: data.container_id,
    conversationId: data.conversation_id,
    title: titleFromPrompt(data.prompt, data.run_id),
    prompt: data.prompt ?? '',
    status: data.status,
    model,
    maxSteps: MAX_TOOL_STEPS,
    startedAt,
    endedAt: data.ended_at,
    events,
    finalResponse: data.final_response,
    error: data.error,
    failure: mapFailure(data.failure),
    hasInterruptedTool: (data.current_tool_calls ?? []).some((tc) => tc.status === 'RUNNING')
  };
}

/** The timing figures a run keeps for itself, which the trace view reads instead of re-deriving. */
export interface RunTiming {
  admittedAt?: number;
  sandboxReadyAt?: number;
  startupMs?: number;
  totalMs?: number;
  firstModelCallAt?: number;
  firstModelTokenAt?: number;
  firstToolCallAt?: number;
  sandboxWaitMs?: number;
  queueWaitMs?: number;
}

export async function getRunTiming(runId: string): Promise<RunTiming> {
  const res = await authorizedFetch(`/api/runs/${encodeURIComponent(runId)}`);
  if (!res.ok) {
    return {};
  }
  const data = (await res.json()) as BackendRunDetail;
  return {
    admittedAt: data.admitted_at,
    sandboxReadyAt: data.sandbox_ready_at,
    startupMs: data.startup_ms,
    totalMs: data.total_ms,
    firstModelCallAt: data.first_model_call_at,
    firstModelTokenAt: data.first_model_token_at,
    firstToolCallAt: data.first_tool_call_at,
    sandboxWaitMs: data.sandbox_wait_ms,
    queueWaitMs: data.queue_wait_ms
  };
}

export async function listRuns(limit = 100): Promise<RunSummary[]> {
  const qs = limit > 0 ? `?limit=${encodeURIComponent(String(limit))}` : '';
  const res = await authorizedFetch(`/api/runs${qs}`);
  if (!res.ok) {
    throw new Error(`Failed to load runs (${res.status}).`);
  }
  const data = (await res.json()) as { runs?: BackendRunSummary[] };
  const rows = Array.isArray(data.runs) ? data.runs : [];
  return rows.map((r) => {
    const startedAt = r.started_at ?? Date.now();
    const endedAt = r.ended_at;
    return {
      runId: r.run_id,
      userId: r.user_id,
      containerId: r.container_id,
      conversationId: r.conversation_id,
      title: titleFromPrompt(r.prompt, r.run_id),
      prompt: r.prompt ?? '',
      status: r.status,
      model: '',
      steps: r.step,
      maxSteps: MAX_TOOL_STEPS,
      tokens: r.tokens ?? 0,
      costUsd: 0,
      elapsedMs: endedAt ? Math.max(0, endedAt - startedAt) : 0,
      startedAt,
      error: r.error
    };
  });
}

/** A failed run, as the errors view reads it: the summary row plus the exception behind it. */
export interface FailedRun {
  runId: string;
  title: string;
  status: RunStatus;
  startedAt: number;
  endedAt?: number;
  error?: string;
  failure?: Failure;
}

export async function listFailures(limit = 50): Promise<FailedRun[]> {
  const res = await authorizedFetch(`/api/errors?limit=${encodeURIComponent(String(limit))}`);
  if (!res.ok) {
    throw new Error(`Failed to load failures (${res.status}).`);
  }
  const data = (await res.json()) as { errors?: BackendRunSummary[] };
  const rows = Array.isArray(data.errors) ? data.errors : [];
  return rows.map((row) => ({
    runId: row.run_id,
    title: titleFromPrompt(row.prompt, row.run_id),
    status: row.status,
    startedAt: row.started_at ?? Date.now(),
    endedAt: row.ended_at,
    error: row.error,
    failure: mapFailure(row.failure)
  }));
}

export async function getRun(runId: string): Promise<Run | null> {
  const res = await authorizedFetch(`/api/runs/${encodeURIComponent(runId)}`);
  if (res.status === 404 || res.status === 403 || res.status === 401) {
    return null;
  }
  if (!res.ok) {
    throw new Error(`Failed to load run (${res.status}).`);
  }
  const data = (await res.json()) as BackendRunDetail;
  return mapRunDetail(data);
}

export async function startRun(
  prompt: string,
  conversationId?: string
): Promise<{ runId: string; status: RunStatus }> {
  const res = await authorizedFetch('/api/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(conversationId ? { prompt, conversation_id: conversationId, async: true } : { prompt, async: true })
  });
  const data = (await res.json()) as { run_id?: string; status?: RunStatus; error?: string };
  if (!res.ok || !data.run_id) {
    throw new Error(data.error || `Run failed (${res.status}).`);
  }
  return { runId: data.run_id, status: data.status ?? 'IN_PROGRESS' };
}

export async function resumeRun(runId: string, retryRunning = false): Promise<{ runId: string; status: RunStatus }> {
  const res = await authorizedFetch('/api/resume', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ run_id: runId, retry_running: retryRunning, async: true })
  });
  const data = (await res.json()) as { run_id?: string; status?: RunStatus; error?: string };
  if (res.status === 409) {
    throw new ResumeConflictError(data.error || 'Tool call was interrupted while RUNNING.');
  }
  if (!res.ok) {
    throw new Error(data.error || `Resume failed (${res.status}).`);
  }
  return { runId: data.run_id ?? runId, status: data.status ?? 'IN_PROGRESS' };
}

export async function cancelRun(runId: string): Promise<void> {
  const res = await authorizedFetch(`/api/runs/${encodeURIComponent(runId)}/cancel`, {
    method: 'POST'
  });
  if (!res.ok) {
    const data = (await res.json().catch(() => ({}))) as { error?: string };
    throw new Error(data.error || `Cancel failed (${res.status}).`);
  }
}

/**
 * Streams live run updates over SSE (`GET /api/runs/:id/events`) via authorizedFetch
 * so Bearer JWT headers and 401 refresh-retry work natively.
 */
export interface StreamDelta {
  kind: 'text' | 'reasoning';
  text: string;
}

/**
 * `onDelta` gets each piece of model output as it streams (`event: delta`), and `null` whenever a
 * snapshot, update or done event arrives, because by then the finished call is in the run itself.
 */
function isTerminalRunStatus(status: RunStatus): boolean {
  return status === 'COMPLETED' || status === 'FAILED' || status === 'INTERRUPTED' || status === 'CANCELLED';
}

function mergeRunUpdate(prev: Run | null, incoming: Run, replaceEvents: boolean): Run {
  if (!prev || replaceEvents) {
    return incoming;
  }
  const mergedEvents = [...prev.events];
  for (const ev of incoming.events) {
    const idx = ev.id ? mergedEvents.findIndex((existing) => existing.id === ev.id) : -1;
    if (idx >= 0) {
      mergedEvents[idx] = ev;
    } else {
      mergedEvents.push(ev);
    }
  }
  return {
    ...prev,
    ...incoming,
    events: mergedEvents
  };
}

export function subscribeRun(
  runId: string,
  onUpdate: (run: Run | null) => void,
  onDelta?: (delta: StreamDelta | null) => void
): () => void {
  const controller = new AbortController();
  let cancelled = false;
  let currentRun: Run | null = null;
  let lastCursor: string | null = null;

  const RECONNECT_DELAYS_MS = [1000, 2000, 5000];

  const sleep = (ms: number) =>
    new Promise<void>((resolve) => {
      const timer = setTimeout(resolve, ms);
      controller.signal.addEventListener(
        'abort',
        () => {
          clearTimeout(timer);
          resolve();
        },
        { once: true }
      );
    });

  const pump = async () => {
    let reconnectAttempt = 0;

    while (!cancelled) {
      try {
        const headers: Record<string, string> = { Accept: 'text/event-stream' };
        if (lastCursor !== null) {
          headers['Last-Event-ID'] = lastCursor;
        }
        const res = await authorizedFetch(`/api/runs/${encodeURIComponent(runId)}/events`, {
          headers,
          signal: controller.signal
        });
        if (cancelled) return;

        if (res.status === 404 || res.status === 403 || res.status === 401 || !res.ok || !res.body) {
          onUpdate(null);
          return;
        }

        reconnectAttempt = 0;
        const reader = res.body.getReader();
        const decoder = new TextDecoder();
        let buffer = '';

        const processBlock = (rawBlock: string) => {
          const parsed = parseSseBlock(rawBlock);
          if (!parsed) return;
          if (parsed.type === 'delta') {
            onDelta?.(parsed.delta);
            return;
          }
          if (parsed.id) {
            lastCursor = parsed.id;
          }
          const isSnapshot = parsed.eventName === 'snapshot';
          const isTerminalInitialDone = parsed.eventName === 'done' && currentRun === null;
          currentRun = mergeRunUpdate(currentRun, parsed.run, isSnapshot || isTerminalInitialDone);
          onDelta?.(null);
          onUpdate(currentRun);
        };

        while (!cancelled) {
          const { done, value } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });

          let boundary = buffer.indexOf('\n\n');
          while (boundary !== -1) {
            const rawBlock = buffer.slice(0, boundary);
            buffer = buffer.slice(boundary + 2);
            processBlock(rawBlock);
            boundary = buffer.indexOf('\n\n');
          }
        }
        if (buffer.trim()) {
          processBlock(buffer);
        }

        if (cancelled || (currentRun && isTerminalRunStatus(currentRun.status))) {
          return;
        }
      } catch {
        if (cancelled || controller.signal.aborted) {
          return;
        }
      }

      if (reconnectAttempt >= RECONNECT_DELAYS_MS.length) {
        try {
          const fallback = await getRun(runId);
          if (!cancelled) onUpdate(fallback);
        } catch {
          if (!cancelled && !currentRun) onUpdate(null);
        }
        return;
      }

      const delayMs = RECONNECT_DELAYS_MS[reconnectAttempt++];
      await sleep(delayMs);
    }
  };

  void pump();
  return () => {
    cancelled = true;
    controller.abort();
  };
}

type ParsedSseBlock =
  | { type: 'delta'; delta: StreamDelta }
  | { type: 'run'; eventName: string; id: string | null; run: Run };

function parseSseBlock(block: string): ParsedSseBlock | null {
  let id: string | null = null;
  let eventName = '';
  const dataLines: string[] = [];
  for (const rawLine of block.split(/\r?\n/)) {
    if (rawLine.startsWith('id:')) {
      id = rawLine.slice(3).trim();
    } else if (rawLine.startsWith('event:')) {
      eventName = rawLine.slice(6).trim();
    } else if (rawLine.startsWith('data:')) {
      dataLines.push(rawLine.slice(5).trimStart());
    }
  }
  if (dataLines.length === 0) return null;
  try {
    if (eventName === 'delta') {
      const delta = JSON.parse(dataLines.join('\n')) as { kind?: string; text?: string };
      if (typeof delta.text === 'string' && delta.text) {
        return {
          type: 'delta',
          delta: { kind: delta.kind === 'reasoning' ? 'reasoning' : 'text', text: delta.text }
        };
      }
      return null;
    }
    const parsed = JSON.parse(dataLines.join('\n')) as BackendRunDetail;
    return { type: 'run', eventName, id, run: mapRunDetail(parsed) };
  } catch {
    return null;
  }
}

/* --- conversations -------------------------------------------------------
   A conversation is the thread; a run is one turn inside it. The console lists
   conversations, opens one, and types the next turn into it with the same
   conversation_id, which is what makes the harness carry the earlier turns.
   ------------------------------------------------------------------------- */

export interface ConversationSummary {
  conversationId: string;
  title: string;
  createdAt: number;
  updatedAt: number;
  turnCount: number;
  lastStatus?: RunStatus;
  lastRunId?: string;
  lastPrompt?: string;
}

export interface ConversationTurn {
  turnId: string;
  runId: string;
  prompt: string;
  status: RunStatus;
  response?: string;
  error?: string;
  createdAt: number;
  endedAt?: number;
}

export interface Conversation extends ConversationSummary {
  turns: ConversationTurn[];
}

interface BackendConversationSummary {
  conversation_id: string;
  title?: string;
  created_at?: number;
  updated_at?: number;
  turn_count?: number;
  last_status?: RunStatus;
  last_run_id?: string;
  last_prompt?: string;
}

interface BackendTurn {
  turn_id: string;
  run_id: string;
  prompt?: string;
  status: RunStatus;
  response?: string;
  error?: string;
  created_at?: number;
  ended_at?: number;
}

interface BackendConversationDetail extends BackendConversationSummary {
  turns?: BackendTurn[];
}

function mapConversationSummary(data: BackendConversationSummary): ConversationSummary {
  return {
    conversationId: data.conversation_id,
    title: (data.title ?? '').trim(),
    createdAt: data.created_at ?? Date.now(),
    updatedAt: data.updated_at ?? data.created_at ?? Date.now(),
    turnCount: data.turn_count ?? 0,
    lastStatus: data.last_status,
    lastRunId: data.last_run_id,
    lastPrompt: data.last_prompt
  };
}

function mapTurn(data: BackendTurn): ConversationTurn {
  return {
    turnId: data.turn_id,
    runId: data.run_id,
    prompt: data.prompt ?? '',
    status: data.status,
    response: data.response,
    error: data.error,
    createdAt: data.created_at ?? Date.now(),
    endedAt: data.ended_at
  };
}

export async function listConversations(): Promise<ConversationSummary[]> {
  const res = await authorizedFetch('/api/conversations');
  if (!res.ok) {
    throw new Error(`Failed to load conversations (${res.status}).`);
  }
  const data = (await res.json()) as { conversations?: BackendConversationSummary[] };
  const rows = Array.isArray(data.conversations) ? data.conversations : [];
  return rows.map(mapConversationSummary);
}

export async function getConversation(conversationId: string): Promise<Conversation | null> {
  const res = await authorizedFetch(`/api/conversations/${encodeURIComponent(conversationId)}`);
  if (res.status === 404 || res.status === 403 || res.status === 401) {
    return null;
  }
  if (!res.ok) {
    throw new Error(`Failed to load conversation (${res.status}).`);
  }
  const data = (await res.json()) as BackendConversationDetail;
  const summary = mapConversationSummary(data);
  return { ...summary, turns: (data.turns ?? []).map(mapTurn) };
}

/** Opens an empty conversation, so the first turn already has an id to land in. */
export async function createConversation(title: string): Promise<ConversationSummary> {
  const res = await authorizedFetch('/api/conversations', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title })
  });
  const data = (await res.json().catch(() => ({}))) as BackendConversationSummary & { error?: string };
  if (!res.ok || !data.conversation_id) {
    throw new Error(data.error || `Could not start a conversation (${res.status}).`);
  }
  return mapConversationSummary(data);
}

/** Starts a conversation with its first turn already in flight, and returns both ids. */
export async function startConversation(prompt: string): Promise<{ conversationId: string; runId: string }> {
  const conversation = await createConversation(prompt);
  try {
    const run = await startRun(prompt, conversation.conversationId);
    return { conversationId: conversation.conversationId, runId: run.runId };
  } catch (cause) {
    throw cause;
  }
}

/** Adds a turn to an existing conversation and returns the run that will answer it. */
export async function continueConversation(
  conversationId: string,
  prompt: string
): Promise<{ runId: string }> {
  const run = await startRun(prompt, conversationId);
  return { runId: run.runId };
}

export function isTurnLive(status: RunStatus | undefined): boolean {
  return status === 'IN_PROGRESS' || status === 'RUNNING';
}
