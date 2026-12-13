/**
 * ============================================================================
 *  MOCK DATA LAYER — the single place the console gets its data from.
 * ============================================================================
 *
 *  The harness has no streaming API yet. Everything the UI renders comes from
 *  this module so it can be swapped for real endpoints in one file.
 *
 *  What the Java server actually exposes today (src/main/java/com/agent/app):
 *    GET  /health                        -> {"status":"ok"}
 *    POST /chat    {"prompt": "..."}     -> {"run_id":"...","response":"..."}
 *    POST /resume  {"run_id":"...","retry_running":false}
 *    FileRunStore writes one snapshot per run to runs/<runId>.json
 *  The authentication module adds POST /login, POST /refresh, GET /me, POST /logout.
 *  There is no GET /runs and no SSE/WebSocket stream: both need to be added
 *  server-side before this module can be replaced.
 *
 *  The trace shape follows LLMService.continueRun: each step is one
 *  POST /v1/responses round trip, then the tool calls it asked for are executed
 *  in the registry, then the loop repeats with previous_response_id. The loop
 *  stops at MAX_TOOL_STEPS (5).
 *
 *  Everything below — run ids, prompts, latencies, token counts, costs — is
 *  fabricated. The per-token rates are illustrative only; do not treat them as
 *  OpenAI pricing.
 * ============================================================================
 */

export type RunStatus = 'IN_PROGRESS' | 'RUNNING' | 'COMPLETED' | 'FAILED';
export type ToolCallStatus = 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED';

/** Mirrors RunRecord.ToolCall in com.agent.app.runs. */
export interface ToolCall {
  callId: string;
  name: string;
  arguments: string;
  status: ToolCallStatus;
  output: string | null;
}

export type TraceKind = 'step' | 'request' | 'tool' | 'message' | 'error';

export interface TraceEvent {
  id: string;
  kind: TraceKind;
  depth: number;
  label: string;
  /** Dim inline detail on the same row. */
  meta?: string;
  /** Body revealed when a tool row is expanded. */
  detail?: Array<[string, string]>;
  latencyMs?: number;
  costUsd?: number;
  tokensIn?: number;
  tokensOut?: number;
  status?: ToolCallStatus;
  error?: string;
  /** Milliseconds to wait before this event appears when replaying a live run. */
  delay?: number;
}

export interface Run {
  runId: string;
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
}

export interface RunSummary {
  runId: string;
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

export const MODEL = 'gpt-5-nano';
export const MAX_TOOL_STEPS = 5;
export const SERVER = ':8082';

/** Illustrative rates used by the mock only. */
const RATE_IN_PER_M = 0.05;
const RATE_OUT_PER_M = 0.4;
const costOf = (tokensIn: number, tokensOut: number) =>
  (tokensIn / 1_000_000) * RATE_IN_PER_M + (tokensOut / 1_000_000) * RATE_OUT_PER_M;

const MINUTE = 60_000;
const now = () => Date.now();
const ago = (minutes: number) => now() - minutes * MINUTE;

let seq = 0;
const ev = (e: Omit<TraceEvent, 'id'>): TraceEvent => ({ id: `ev-${++seq}`, ...e });

/** One POST /v1/responses round trip. */
const request = (opts: {
  tokensIn: number;
  tokensOut: number;
  latencyMs: number;
  previousResponseId?: string;
  error?: string;
  delay?: number;
}): TraceEvent =>
  ev({
    kind: 'request',
    depth: 1,
    label: 'POST /v1/responses',
    meta: opts.previousResponseId ? `previous_response_id ${opts.previousResponseId}` : MODEL,
    latencyMs: opts.latencyMs,
    costUsd: opts.error ? undefined : costOf(opts.tokensIn, opts.tokensOut),
    tokensIn: opts.error ? undefined : opts.tokensIn,
    tokensOut: opts.error ? undefined : opts.tokensOut,
    error: opts.error,
    delay: opts.delay
  });

/** One function_call the model asked for, plus the sandboxed tool run. */
const toolCall = (opts: {
  callId: string;
  args?: string;
  latencyMs: number;
  output: string | null;
  status?: ToolCallStatus;
  delay?: number;
}): TraceEvent =>
  ev({
    kind: 'tool',
    depth: 2,
    label: 'get_current_time',
    meta: opts.args ?? '{}',
    latencyMs: opts.latencyMs,
    costUsd: 0,
    status: opts.status,
    delay: opts.delay,
    detail: [
      ['call_id', opts.callId],
      ['arguments', opts.args ?? '{}'],
      ['output', opts.output ?? '— not returned —']
    ]
  });

const stepRow = (n: number, latencyMs: number, delay?: number): TraceEvent =>
  ev({ kind: 'step', depth: 0, label: `step ${n}`, latencyMs, delay });

/** The output_text item of the response that ended the run. */
const messageRow = (delay?: number): TraceEvent =>
  ev({ kind: 'message', depth: 2, label: 'output_text', delay });

const errorRow = (message: string, delay?: number): TraceEvent =>
  ev({ kind: 'error', depth: 0, label: 'run failed', error: message, delay });

/* -------------------------------------------------------------------------- */
/*  Runs                                                                      */
/* -------------------------------------------------------------------------- */

const liveRun: Run = {
  runId: 'b41d7e08-6c2a-4f13-9a51-2f0c8e7d1a90',
  title: 'Server clock, twice',
  prompt:
    'What time is it on the server right now? Then tell me how many minutes have passed in the timezone offset.',
  status: 'RUNNING',
  model: MODEL,
  maxSteps: MAX_TOOL_STEPS,
  startedAt: now() - 5_000,
  events: [
    stepRow(1, 642, 300),
    request({ tokensIn: 184, tokensOut: 44, latencyMs: 638, delay: 650 }),
    toolCall({
      callId: 'call_Q1w8Zk',
      latencyMs: 4,
      output: '2026-12-13T12:41:07.882+05:30[Asia/Calcutta]',
      delay: 420
    }),
    stepRow(2, 515, 900),
    request({ tokensIn: 231, tokensOut: 51, latencyMs: 512, previousResponseId: 'resp_0f2ab9', delay: 480 }),
    toolCall({
      callId: 'call_R4m2Pd',
      latencyMs: 3,
      output: '2026-12-13T12:41:08.104+05:30[Asia/Calcutta]',
      delay: 1050
    }),
    stepRow(3, 704, 700),
    request({ tokensIn: 268, tokensOut: 62, latencyMs: 704, previousResponseId: 'resp_71c4de', delay: 800 }),
    messageRow(700)
  ],
  finalResponse:
    'The server clock reads 12:41:08 (Asia/Calcutta, UTC+05:30). The offset is +330 minutes, and both tool calls returned within the same second.'
};

const runs: Run[] = [
  liveRun,
  {
    runId: '9f2c1a4e-7b31-4c8d-b0e2-5a61d3c84f27',
    title: 'Current server time',
    prompt: 'What is the current server time?',
    status: 'COMPLETED',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(4),
    endedAt: ago(4) + 1_420,
    finalResponse:
      'The server clock reads 2026-12-13T11:58:42.104+05:30 in Asia/Calcutta, which is UTC+05:30.',
    events: [
      stepRow(1, 615),
      request({ tokensIn: 184, tokensOut: 46, latencyMs: 612 }),
      toolCall({ callId: 'call_YXb2kA', latencyMs: 3, output: '2026-12-13T11:58:42.104+05:30[Asia/Calcutta]' }),
      stepRow(2, 488),
      request({ tokensIn: 212, tokensOut: 58, latencyMs: 488, previousResponseId: 'resp_9c31fa' }),
      messageRow()
    ]
  },
  {
    runId: '3d7a0c62-1f84-4e9b-8d15-6b0e2c9a7f43',
    title: 'Poll the clock until the minute flips',
    prompt: 'Keep checking the clock until it changes to the next minute, then report the change.',
    status: 'FAILED',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(11),
    endedAt: ago(11) + 6_610,
    error: 'Exceeded max tool call steps (5)',
    events: [
      stepRow(1, 606),
      request({ tokensIn: 190, tokensOut: 48, latencyMs: 604 }),
      toolCall({ callId: 'call_Ld93x', latencyMs: 2, output: '2026-12-13T11:51:12.220+05:30[Asia/Calcutta]' }),
      stepRow(2, 621),
      request({ tokensIn: 226, tokensOut: 47, latencyMs: 618, previousResponseId: 'resp_a10b77' }),
      toolCall({ callId: 'call_Mx41p', latencyMs: 3, output: '2026-12-13T11:51:12.998+05:30[Asia/Calcutta]' }),
      stepRow(3, 704),
      request({ tokensIn: 252, tokensOut: 47, latencyMs: 702, previousResponseId: 'resp_b22c19' }),
      toolCall({ callId: 'call_Nv70q', latencyMs: 2, output: '2026-12-13T11:51:13.774+05:30[Asia/Calcutta]' }),
      stepRow(4, 697),
      request({ tokensIn: 278, tokensOut: 46, latencyMs: 694, previousResponseId: 'resp_c43d02' }),
      toolCall({ callId: 'call_Pw28r', latencyMs: 3, output: '2026-12-13T11:51:14.560+05:30[Asia/Calcutta]' }),
      stepRow(5, 750),
      request({ tokensIn: 304, tokensOut: 45, latencyMs: 748, previousResponseId: 'resp_d54e83' }),
      toolCall({ callId: 'call_Qy65s', latencyMs: 2, output: '2026-12-13T11:51:15.331+05:30[Asia/Calcutta]' }),
      errorRow('Exceeded max tool call steps (5)')
    ]
  },
  {
    runId: 'c8e5b190-2a47-4d6f-9c83-1e5f7b0d4a26',
    title: 'Summarise harness capabilities',
    prompt: 'Summarise what this harness can do in three sentences.',
    status: 'FAILED',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(26),
    endedAt: ago(26) + 388,
    error: 'OpenAI API error (401): Incorrect API key provided',
    events: [
      stepRow(1, 388),
      request({
        tokensIn: 0,
        tokensOut: 0,
        latencyMs: 388,
        error: 'OpenAI API error (401): Incorrect API key provided'
      }),
      errorRow('OpenAI API error (401): Incorrect API key provided')
    ]
  },
  {
    runId: '5a19f7d3-8c60-4b2e-a741-9d03c6e18b52',
    title: 'Timezone of the server',
    prompt: 'What timezone is the server running in?',
    status: 'COMPLETED',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(38),
    endedAt: ago(38) + 1_054,
    finalResponse: 'The server runs in Asia/Calcutta, offset +05:30 from UTC.',
    events: [
      stepRow(1, 550),
      request({ tokensIn: 178, tokensOut: 41, latencyMs: 548 }),
      toolCall({ callId: 'call_Tz11a', latencyMs: 2, output: '2026-12-13T11:24:19.077+05:30[Asia/Calcutta]' }),
      stepRow(2, 504),
      request({ tokensIn: 201, tokensOut: 39, latencyMs: 504, previousResponseId: 'resp_e65f94' }),
      messageRow()
    ]
  },
  {
    runId: '0e64c2a9-5b17-4f08-8e39-7c2d1a4b6f80',
    title: 'Interrupted tool call',
    prompt: 'Ask the clock what time it is, twice, in the same run.',
    status: 'RUNNING',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(52),
    error:
      "Tool call 'get_current_time' (call_9g4d1c) was interrupted while RUNNING; resume with retryRunning=true to re-execute",
    events: [
      stepRow(1, 620),
      request({ tokensIn: 186, tokensOut: 44, latencyMs: 618 }),
      toolCall({ callId: 'call_7f3c2b', latencyMs: 2, output: '2026-12-13T11:10:02.441+05:30[Asia/Calcutta]' }),
      stepRow(2, 542),
      request({ tokensIn: 208, tokensOut: 46, latencyMs: 542, previousResponseId: 'resp_f76a05' }),
      toolCall({ callId: 'call_9g4d1c', latencyMs: 0, output: null, status: 'RUNNING' }),
      errorRow(
        "Tool call 'get_current_time' (call_9g4d1c) was interrupted while RUNNING; resume with retryRunning=true to re-execute"
      )
    ]
  },
  {
    runId: '7b3e08d1-4c9a-4a72-b6f5-8d0e1c3a9f17',
    title: 'Compare against London',
    prompt: 'Compare the server time with the time in London right now.',
    status: 'COMPLETED',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(74),
    endedAt: ago(74) + 2_262,
    finalResponse:
      'Server time is 2026-12-13T10:49:58.312+05:30 (Asia/Calcutta). London is UTC+00:00 in December, so it is 05:19:58 there — five and a half hours behind.',
    events: [
      stepRow(1, 643),
      request({ tokensIn: 196, tokensOut: 52, latencyMs: 640 }),
      toolCall({ callId: 'call_Lo12b', latencyMs: 3, output: '2026-12-13T10:49:58.312+05:30[Asia/Calcutta]' }),
      stepRow(2, 814),
      request({ tokensIn: 238, tokensOut: 61, latencyMs: 812, previousResponseId: 'resp_1802aa' }),
      toolCall({ callId: 'call_Lo13c', latencyMs: 2, output: '2026-12-13T10:49:59.004+05:30[Asia/Calcutta]' }),
      stepRow(3, 804),
      request({ tokensIn: 280, tokensOut: 96, latencyMs: 804, previousResponseId: 'resp_2903bb' }),
      messageRow()
    ]
  },
  {
    runId: '1c92a4f7-6d38-4b51-9f27-e0a85c3d7b64',
    title: 'Hello plus timestamp',
    prompt: 'Say hello, and include the time you read from the clock.',
    status: 'COMPLETED',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(96),
    endedAt: ago(96) + 974,
    finalResponse: 'Hello. The clock reads 2026-12-13T10:27:44.905+05:30 in Asia/Calcutta.',
    events: [
      stepRow(1, 610),
      request({ tokensIn: 180, tokensOut: 43, latencyMs: 608 }),
      toolCall({ callId: 'call_Hi77z', latencyMs: 2, output: '2026-12-13T10:27:44.905+05:30[Asia/Calcutta]' }),
      stepRow(2, 364),
      request({ tokensIn: 205, tokensOut: 44, latencyMs: 364, previousResponseId: 'resp_3a14cc' }),
      messageRow()
    ]
  },
  {
    runId: 'd40f6b28-9e15-4a03-b8c7-2f61d05a3e91',
    title: 'What does the tool return',
    prompt: 'What exactly does get_current_time return? Show me one example value.',
    status: 'COMPLETED',
    model: MODEL,
    maxSteps: MAX_TOOL_STEPS,
    startedAt: ago(133),
    endedAt: ago(133) + 1_338,
    finalResponse:
      'It returns ZonedDateTime.now().toString() — for example 2026-12-13T09:50:12.733+05:30[Asia/Calcutta]: ISO-8601 with the offset and the zone id in brackets.',
    events: [
      stepRow(1, 702),
      request({ tokensIn: 192, tokensOut: 49, latencyMs: 700 }),
      toolCall({ callId: 'call_Ex30m', latencyMs: 2, output: '2026-12-13T09:50:12.733+05:30[Asia/Calcutta]' }),
      stepRow(2, 636),
      request({ tokensIn: 214, tokensOut: 88, latencyMs: 636, previousResponseId: 'resp_4b25dd' }),
      messageRow()
    ]
  }
];

/* -------------------------------------------------------------------------- */
/*  Read API                                                                  */
/* -------------------------------------------------------------------------- */

const clone = <T,>(value: T): T => structuredClone(value);

function summarise(run: Run, events: TraceEvent[]): RunSummary {
  const requests = events.filter((e) => e.kind === 'request' && !e.error);
  return {
    runId: run.runId,
    title: run.title,
    prompt: run.prompt,
    status: run.status,
    model: run.model,
    steps: events.filter((e) => e.kind === 'step').length,
    maxSteps: run.maxSteps,
    tokens: requests.reduce((sum, e) => sum + (e.tokensIn ?? 0) + (e.tokensOut ?? 0), 0),
    costUsd: requests.reduce((sum, e) => sum + (e.costUsd ?? 0), 0),
    elapsedMs: (run.endedAt ?? now()) - run.startedAt,
    startedAt: run.startedAt,
    error: run.error
  };
}

/** A live run is listed part-way through, the way a real list would catch it. */
const LIST_EVENT_LIMIT = 4;

export function listRuns(): RunSummary[] {
  return runs
    .map((run) =>
      summarise(
        run,
        run.status === 'RUNNING' && run === liveRun ? run.events.slice(0, LIST_EVENT_LIMIT) : run.events
      )
    )
    .sort((a, b) => b.startedAt - a.startedAt);
}

export function getRun(runId: string): Run | null {
  const run = runs.find((r) => r.runId === runId);
  return run ? clone(run) : null;
}

/**
 * Emits the run as it fills in. A finished run arrives in one update; a live run
 * replays its events on their recorded delays. Returns an unsubscribe function.
 *
 * Swapping to a real backend: replace the body with
 *   fetch(`/runs/${id}`) then an EventSource on `/runs/${id}/events`.
 */
export function subscribeRun(runId: string, onUpdate: (run: Run | null) => void): () => void {
  const base = runs.find((r) => r.runId === runId);
  if (!base) {
    onUpdate(null);
    return () => {};
  }

  const isLive = base === liveRun && base.status === 'RUNNING';
  if (!isLive) {
    onUpdate(clone(base));
    return () => {};
  }

  let cancelled = false;
  let timer: number | undefined;
  const state: Run = {
    ...clone(base),
    status: 'RUNNING',
    startedAt: Date.now(),
    endedAt: undefined,
    finalResponse: undefined,
    events: []
  };

  onUpdate(clone(state));

  let index = 0;
  const emit = () => {
    if (cancelled) return;
    const next = base.events[index];
    index += 1;
    state.events = [...state.events, next];
    onUpdate(clone(state));

    if (index < base.events.length) {
      timer = window.setTimeout(emit, base.events[index].delay ?? 800);
      return;
    }
    state.status = 'COMPLETED';
    state.endedAt = Date.now();
    state.finalResponse = base.finalResponse;
    onUpdate(clone(state));
  };

  timer = window.setTimeout(emit, base.events[0]?.delay ?? 400);
  return () => {
    cancelled = true;
    if (timer) window.clearTimeout(timer);
  };
}

import { authorizedFetch } from './auth';

export { signIn, signUp, signOut, useAuth, restoreSession, authorizedFetch, isAuthenticated } from './auth';

export interface BackendRunSummary {
  run_id: string;
  user_id?: string;
  status: RunStatus;
  step: number;
  container_id?: string;
}

/**
 * Fetches persisted runs from GET /runs via Vite proxy with in-memory JWT + 401 refresh.
 * Returns null if the harness server is offline so the fixture runs remain viewable.
 */
export async function fetchBackendRuns(): Promise<BackendRunSummary[] | null> {
  try {
    const res = await authorizedFetch('/api/runs');
    if (!res.ok) {
      return null;
    }
    const data = (await res.json()) as { runs?: BackendRunSummary[] };
    return Array.isArray(data.runs) ? data.runs : [];
  } catch {
    return null;
  }
}
