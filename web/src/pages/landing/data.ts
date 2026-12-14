/**
 * Copy and demo data for the landing page.
 *
 * Everything here is either a fact read from this repo or a limit set in the
 * code. The one illustrative thing is the demo trace below, and the page says
 * so on screen: it is what a run looks like, not a recording of one.
 */

export type TraceKind = 'step' | 'request' | 'tool' | 'message' | 'error';

export type DemoRow = {
  kind: TraceKind;
  depth: number;
  label: string;
  meta: string;
  detail?: string;
};

/** A run of the harness on a small, real kind of task. */
export const demoRun = {
  id: '01J8Z4KQ7R',
  prompt: 'the ToolRegistry test is failing. find out why and fix it.',
  status: 'COMPLETED',
  steps: 4,
  elapsed: '14.21s',
  cost: '$0.0019'
};

export const demoRows: DemoRow[] = [
  {
    kind: 'step',
    depth: 0,
    label: 'step 1',
    meta: '4 steps · 14.21s'
  },
  {
    kind: 'request',
    depth: 1,
    label: 'responses.create',
    meta: '612ms · 1,142→188 tok · $0.0003',
    detail: 'POST /v1/responses · model gpt-5-nano · 2 tools'
  },
  {
    kind: 'tool',
    depth: 1,
    label: 'run_command',
    meta: '6.21s · exit 1',
    detail: 'docker exec 3f9a1c sh -c "mvn -q -Dtest=ToolRegistryTest test"'
  },
  {
    kind: 'error',
    depth: 2,
    label: 'AssertionFailedError',
    meta: 'expected: <1> but was: <0>',
    detail: 'ToolRegistryTest.registersAndResolves — tool not found by name'
  },
  {
    kind: 'request',
    depth: 1,
    label: 'responses.create',
    meta: '704ms · 2,031→241 tok · $0.0005',
    detail: 'previous_response_id resp_01J8Z4… · input function_call_output'
  },
  {
    kind: 'tool',
    depth: 1,
    label: 'run_command',
    meta: '184ms · exit 0',
    detail: 'docker exec 3f9a1c sh -c "sed -n \'1,60p\' src/main/java/com/agent/app/tools/ToolRegistry.java"'
  },
  {
    kind: 'tool',
    depth: 1,
    label: 'run_command',
    meta: '5.90s · exit 0',
    detail: 'docker exec 3f9a1c sh -c "mvn -q -Dtest=ToolRegistryTest test"'
  },
  {
    kind: 'request',
    depth: 1,
    label: 'responses.create',
    meta: '688ms · 2,744→198 tok · $0.0006',
    detail: 'previous_response_id resp_01J8Z4…'
  },
  {
    kind: 'message',
    depth: 1,
    label: 'final message',
    meta: '4 steps · 14.21s',
    detail:
      'Fixed. The registry compared tool names with equals, so a call for "run_command " with a trailing space missed. Names are trimmed and lower-cased before lookup now, and the test passes.'
  }
];

export type Feature = {
  index: string;
  title: string;
  accent: string;
  body: string;
  visual: 'edge' | 'threads' | 'tools' | 'sandbox' | 'store' | 'stream';
};

export const features: Feature[] = [
  {
    index: '01',
    title: 'Netty',
    accent: 'N',
    body: 'netty-all, jackson-databind and java.net.http. No Spring, no reflection, no middleware in the way. A router that is a map and a 65,536 byte body cap.',
    visual: 'edge'
  },
  {
    index: '02',
    title: 'Threads',
    accent: 'T',
    body: 'The event loop never waits on a model. generateAsync hands the call to a virtual thread and completes a future back on the channel.',
    visual: 'threads'
  },
  {
    index: '03',
    title: 'Tools',
    accent: 'o',
    body: 'A tool is a record: name, description, JSON Schema, handler. One register call and the model can see it. A handler that throws goes back to the model as text, not a 500.',
    visual: 'tools'
  },
  {
    index: '04',
    title: 'Sandbox',
    accent: 'S',
    body: 'run_command runs in a container that stays alive for the run, labelled with its id. 30 seconds per command, 16 KB of output, exit code included.',
    visual: 'sandbox'
  },
  {
    index: '05',
    title: 'Checkpoints',
    accent: 'C',
    body: 'Every step is written to runs/<runId>.json in one atomic write, behind a JVM lock and then an OS file lock. /resume starts from the last step, not the prompt.',
    visual: 'store'
  },
  {
    index: '06',
    title: 'Trace',
    accent: 'r',
    body: 'GET /runs/{id}/events streams the run as it happens: request, tool, message, error, each with latency, tokens and cost.',
    visual: 'stream'
  }
];

export type Endpoint = {
  method: 'GET' | 'POST';
  path: string;
  title: string;
  body: string;
};

export const endpoints: Endpoint[] = [
  {
    method: 'GET',
    path: '/health',
    title: 'Liveness',
    body: 'One line of JSON. The only route that does not go through the auth filter.'
  },
  {
    method: 'POST',
    path: '/chat',
    title: 'Run the loop',
    body: 'Takes a prompt, returns run_id and the final text. Tools are called on the way there.'
  },
  {
    method: 'GET',
    path: '/runs',
    title: 'The list',
    body: 'Every run the store knows about, newest first, with status, steps and elapsed.'
  },
  {
    method: 'GET',
    path: '/runs/{id}',
    title: 'One run',
    body: 'The stored record, replayed: prompt, every tool call, every trace event.'
  },
  {
    method: 'GET',
    path: '/runs/{id}/events',
    title: 'Live trace',
    body: 'Server-sent events while the run is open. The console subscribes to this instead of polling.'
  },
  {
    method: 'POST',
    path: '/resume',
    title: 'Continue',
    body: 'Picks up from the last checkpoint. retry_running re-executes a tool call left in RUNNING.'
  }
];

export type Measure = {
  value: string;
  unit?: string;
  label: string;
  note: string;
};

export const measures: Measure[] = [
  {
    value: '1.912',
    unit: 's',
    label: 'median sandbox boot',
    note: '5 cold starts, alpine:latest, Docker 27.5.1 on WSL2, 2026-12-13'
  },
  {
    value: '5',
    label: 'tool steps per prompt',
    note: 'then the run fails with Exceeded max tool call steps'
  },
  {
    value: '30',
    unit: 's',
    label: 'per command',
    note: 'wall clock inside the sandbox before the process is killed'
  },
  {
    value: '16',
    unit: 'KB',
    label: 'of output kept',
    note: 'then truncated and marked, so one command cannot flood the context'
  },
  {
    value: '65,536',
    unit: 'B',
    label: 'largest request body',
    note: 'read by the edge, refused above it'
  },
  {
    value: '30',
    unit: 'min',
    label: 'session idle TTL',
    note: 'Redis, then refresh rotation with a 10 second grace window'
  }
];

export const navLinks = [
  { href: '#trace', label: 'Trace' },
  { href: '#shape', label: 'Architecture' },
  { href: '#surface', label: 'Routes' },
  { href: '#measured', label: 'Limits' }
];

export const repoUrl = 'https://github.com/codesbysaravana/theharness';
