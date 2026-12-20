#!/usr/bin/env python3
"""Load and startup measurements for theharness. Standard library only.

Run it on the box that hosts the harness (it samples /proc on that machine):

  # Startup: N sequential runs that really call run_command (needs a real model key)
  python3 bench/loadtest.py startup --runs 12

  # Concurrency curve, closed loop: C workers each start a run, wait for it, start the next.
  # Start the harness with MODEL_PROVIDER=stub (and STUB_MODEL_ALLOW_WITH_KEY=true if a key is set)
  python3 bench/loadtest.py curve --levels 4,8,16,32 --duration 30

  # The same curve with tool steps, so sandbox containers are really made (needs a real model key)
  python3 bench/loadtest.py curve --levels 4,8,16 --duration 45 --workload mixed

Environment: HARNESS_URL (default http://127.0.0.1:8082), AUTH_URL (default http://127.0.0.1:8081),
BENCH_EMAIL / BENCH_PASSWORD (signed up on first use, then logged in).
Results are printed as JSON and, with --out FILE, written to FILE.
"""
import argparse, json, os, statistics, subprocess, sys, threading, time, urllib.error, urllib.request

HARNESS = os.environ.get("HARNESS_URL", "http://127.0.0.1:8082")
AUTH = os.environ.get("AUTH_URL", "http://127.0.0.1:8081")
EMAIL = os.environ.get("BENCH_EMAIL", "bench@bench.invalid")
PASSWORD = os.environ.get("BENCH_PASSWORD", "Bench-Pass-9137xq!")
TOOL_PROMPT = "Use run_command to run: echo hello-from-sandbox. Then reply with its output only."
PLAIN_PROMPT = "Say hello."
# A real agent loop: three separate tool steps, so the run makes four model calls (three that ask for a
# command and one that answers). The prompt asks for one command per response, which is what keeps the
# step count in the range a burst is meant to measure.
AGENT_PROMPT = (
    "Work in exactly three steps. In each step call run_command once and wait for its result before "
    "the next step: step 1 run 'echo step-one', step 2 run 'echo step-two', step 3 run 'echo step-three'. "
    "Do not run more than one command per response. After the third result, reply with the three outputs "
    "on one line."
)
# A spread of real tool steps, measured in BENCHMARKS.md: a trivial one, a 385 MiB one, a file scan and a CPU loop.
MIXED_PROMPTS = [
    "Use run_command to run: echo hi. Reply with its output only.",
    'Use run_command to run exactly: python3 -c "x=[0]*50000000; print(len(x))" . Reply with the number only.',
    "Use run_command to run exactly: rg -c foo / 2>/dev/null | wc -l . Reply with the number only.",
    'Use run_command to run exactly: python3 -c "print(sum(i*i for i in range(20000000)))" . Reply with the number only.',
]


def call(method, url, body=None, token=None, timeout=300):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw.decode("utf-8", "replace")
    except Exception as e:  # connection reset, timeout
        return 0, str(e)


def get_token():
    creds = {"email": EMAIL, "password": PASSWORD}
    call("POST", AUTH + "/signup", creds)  # fails harmlessly when the account exists
    status, body = call("POST", AUTH + "/login", creds)
    if status != 200 or "token" not in body:
        sys.exit(f"login failed: {status} {body}")
    return body["token"]


def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    # nearest-rank percentile: no interpolation, so p95 of 12 samples is the 12th (the worst)
    k = max(1, -(-len(s) * p // 100))
    return s[int(k) - 1]


_pick = [0]


def one_run(token, prompt):
    if prompt is MIXED_PROMPTS:
        _pick[0] += 1
        prompt = MIXED_PROMPTS[_pick[0] % len(MIXED_PROMPTS)]
    t0 = time.time()
    status, body = call("POST", HARNESS + "/chat", {"prompt": prompt}, token)
    return status, body, (time.time() - t0) * 1000


def startup(args):
    token = get_token()
    rows, failures = [], []
    for i in range(args.runs):
        status, body, wall = one_run(token, TOOL_PROMPT)
        if status != 200 or not isinstance(body, dict) or "run_id" not in body:
            failures.append({"i": i, "status": status, "body": str(body)[:200]})
            continue
        st, run = call("GET", f"{HARNESS}/runs/{body['run_id']}", token=token)
        if st != 200 or run.get("startup_ms") is None:
            failures.append({"i": i, "run_id": body["run_id"], "why": "no startup_ms (no container was made?)"})
            continue
        rows.append({
            "run_id": body["run_id"],
            "startup_ms": run["startup_ms"],
            "time_to_first_tool_call_ms": run["time_to_first_tool_call_ms"],
            # sandbox_ready_at - first_tool_call_at: the container work alone, with the model's wait taken out
            "sandbox_only_ms": run["sandbox_ready_at"] - run["first_tool_call_at"],
            "total_ms": run["total_ms"],
        })
    out = {"mode": "startup", "runs_requested": args.runs, "runs_measured": len(rows), "failures": failures, "rows": rows}
    for key in ("startup_ms", "sandbox_only_ms", "time_to_first_tool_call_ms", "total_ms"):
        v = [r[key] for r in rows]
        if v:
            out[key] = {"median": statistics.median(v), "p95": pct(v, 95), "worst": max(v), "best": min(v)}
    return out


def cpu_times():
    with open("/proc/stat") as f:
        parts = list(map(int, f.readline().split()[1:]))
    idle = parts[3] + parts[4]
    return sum(parts), idle


def jvm_pid():
    try:
        return int(subprocess.check_output(["pgrep", "-f", "com.agent.app.App"]).split()[0])
    except Exception:
        return None


def sampler(stop, samples, pid):
    prev_total, prev_idle = cpu_times()
    while not stop.is_set():
        time.sleep(1)
        total, idle = cpu_times()
        dt = total - prev_total
        cpu = 100.0 * (1 - (idle - prev_idle) / dt) if dt else 0.0
        prev_total, prev_idle = total, idle
        mem = {}
        with open("/proc/meminfo") as f:
            for line in f:
                k, v = line.split(":")
                if k in ("MemTotal", "MemAvailable"):
                    mem[k] = int(v.split()[0])
        try:
            containers = len(subprocess.run(["sudo", "docker", "ps", "-q", "--filter", "label=app=theharness"], capture_output=True, text=True, timeout=5).stdout.split())
        except Exception:
            containers = -1
        s = {"containers": containers, "cpu_pct": cpu, "load1": os.getloadavg()[0], "mem_avail_mb": mem["MemAvailable"] / 1024}
        if pid:
            try:
                with open(f"/proc/{pid}/status") as f:
                    for line in f:
                        if line.startswith("Threads:"):
                            s["jvm_threads"] = int(line.split()[1])
                        if line.startswith("VmRSS:"):
                            s["jvm_rss_mb"] = int(line.split()[1]) / 1024
            except Exception:
                pass
        samples.append(s)


def level(token, conc, duration, prompt):
    stop_at = time.time() + duration
    lat, codes, errs = [], {}, []
    lock = threading.Lock()
    samples, stop = [], threading.Event()
    th = threading.Thread(target=sampler, args=(stop, samples, jvm_pid()))
    th.start()

    def worker():
        while time.time() < stop_at:
            status, body, ms = one_run(token, prompt)
            with lock:
                codes[status] = codes.get(status, 0) + 1
                if status == 200:
                    lat.append(ms)
                elif len(errs) < 5:
                    errs.append(str(body)[:200])
            if status != 200:
                time.sleep(1.0)  # a refused run backs off, as a client told to retry would, instead of hammering

    t0 = time.time()
    ws = [threading.Thread(target=worker) for _ in range(conc)]
    [w.start() for w in ws]
    [w.join() for w in ws]
    elapsed = time.time() - t0
    stop.set()
    th.join()
    r = {
        "concurrency": conc, "elapsed_s": round(elapsed, 1), "completed": len(lat),
        "http_codes": {str(k): v for k, v in sorted(codes.items())},
        "failures": sum(v for k, v in codes.items() if k != 200),
        "sample_errors": errs,
        "throughput_runs_per_min": round(len(lat) / elapsed * 60, 1),
    }
    if lat:
        r["latency_ms"] = {"p50": round(statistics.median(lat)), "p95": round(pct(lat, 95)), "max": round(max(lat))}
    if samples:
        r["peak"] = {
            "cpu_pct": round(max(s["cpu_pct"] for s in samples), 1),
            "cpu_pct_mean": round(statistics.mean(s["cpu_pct"] for s in samples), 1),
            "load1": round(max(s["load1"] for s in samples), 2),
            "min_mem_avail_mb": round(min(s["mem_avail_mb"] for s in samples)),
            "containers": max(s["containers"] for s in samples),
            "jvm_threads": max((s.get("jvm_threads", 0) for s in samples), default=0),
            "jvm_rss_mb": round(max((s.get("jvm_rss_mb", 0) for s in samples), default=0)),
        }
    return r


def curve(args):
    token = get_token()
    prompt = MIXED_PROMPTS if args.workload == "mixed" else (TOOL_PROMPT if args.tools else PLAIN_PROMPT)
    one_run(token, PLAIN_PROMPT)  # warm-up, not counted
    out = {"mode": "curve", "duration_s_per_level": args.duration, "prompt": args.workload if args.workload else ("run_command" if args.tools else "plain"), "levels": []}
    for c in [int(x) for x in args.levels.split(",")]:
        r = level(token, c, args.duration, prompt)
        out["levels"].append(r)
        print(json.dumps(r), file=sys.stderr)
        time.sleep(args.pause)
    return out


def terminal(run):
    return run.get("status") in ("COMPLETED", "FAILED", "CANCELLED")


def run_record(token, run_id):
    st, run = call("GET", f"{HARNESS}/runs/{run_id}", token=token, timeout=60)
    return run if st == 200 and isinstance(run, dict) else {}


def burst(args):
    """Fire N runs at once, each a real agent loop, then read every run's own timeline back."""
    token = get_token()
    prompts = args.prompt or [AGENT_PROMPT]
    if args.workload == "mixed":
        prompts = MIXED_PROMPTS
    barrier = threading.Barrier(args.concurrency)
    lock = threading.Lock()
    posts = []
    started = time.time()

    def worker(i):
        barrier.wait()
        t0 = time.time()
        status, body, ms = one_run(token, prompts[i % len(prompts)])
        with lock:
            posts.append({"i": i, "status": status, "wall_ms": ms,
                          "run_id": body.get("run_id") if isinstance(body, dict) else None,
                          "body": None if status == 200 else str(body)[:200]})

    threads = [threading.Thread(target=worker, args=(i,)) for i in range(args.concurrency)]
    [t.start() for t in threads]
    [t.join() for t in threads]
    post_wall = time.time() - started

    accepted = [p for p in posts if p["status"] == 200 and p["run_id"]]
    rejected = [p for p in posts if p["status"] != 200]
    deadline = time.time() + args.wait
    rows, unfinished = [], []
    while time.time() < deadline:
        pending = [p for p in accepted if p["run_id"] not in {r["run_id"] for r in rows}]
        if not pending:
            break
        for p in pending:
            run = run_record(token, p["run_id"])
            if terminal(run):
                rows.append({"run_id": p["run_id"], "post_wall_ms": round(p["wall_ms"]),
                             "status": run.get("status"), "error": run.get("error"),
                             "startup_ms": run.get("startup_ms"),
                             "time_to_first_model_call_ms": run.get("time_to_first_model_call_ms"),
                             "time_to_first_model_token_ms": run.get("time_to_first_model_token_ms"),
                             "time_to_first_tool_call_ms": run.get("time_to_first_tool_call_ms"),
                             "total_ms": run.get("total_ms"),
                             "model_calls": sum(1 for e in run.get("events", []) if e.get("kind") == "request"),
                             "tool_calls": len({e.get("label") + str(e.get("ts")) for e in run.get("events", [])
                                                if e.get("kind") == "tool"}) if run.get("events") else None,
                             "tokens": run.get("tokens")})
        time.sleep(2)
    done_ids = {r["run_id"] for r in rows}
    unfinished = [p["run_id"] for p in accepted if p["run_id"] not in done_ids]
    elapsed = time.time() - started

    def stats(key):
        v = [r[key] for r in rows if isinstance(r.get(key), (int, float))]
        if not v:
            return None
        return {"n": len(v), "p50": round(statistics.median(v)), "p95": round(pct(v, 95)),
                "p99": round(pct(v, 99)), "max": round(max(v)), "min": round(min(v))}

    model_calls = sum(r["model_calls"] for r in rows)
    out = {
        "mode": "burst",
        "concurrency": args.concurrency,
        "prompt": "mixed" if args.workload == "mixed" else prompts[0][:80],
        "accepted": len(accepted),
        "rejected": len(rejected),
        "rejected_examples": [p["body"] for p in rejected[:5]],
        "completed": sum(1 for r in rows if r["status"] == "COMPLETED"),
        "failed": sum(1 for r in rows if r["status"] != "COMPLETED"),
        "failed_examples": [{"run_id": r["run_id"], "error": r["error"]} for r in rows if r["status"] != "COMPLETED"][:5],
        "still_running_at_deadline": unfinished,
        "post_wall_s": round(post_wall, 1),
        "all_runs_done_s": round(elapsed, 1),
        "post_latency_ms": stats("post_wall_ms"),
        "model_calls_total": model_calls,
        "model_calls_per_run": stats("model_calls"),
        "model_requests_per_minute": round(model_calls / elapsed * 60, 1) if elapsed else None,
        "runs_per_minute": round(len(rows) / elapsed * 60, 1) if elapsed else None,
        "startup_ms": stats("startup_ms"),
        "time_to_first_model_call_ms": stats("time_to_first_model_call_ms"),
        "time_to_first_model_token_ms": stats("time_to_first_model_token_ms"),
        "time_to_first_tool_call_ms": stats("time_to_first_tool_call_ms"),
        "total_ms": stats("total_ms"),
        "rows": rows,
    }
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("startup"); s.add_argument("--runs", type=int, default=12); s.add_argument("--out")
    c = sub.add_parser("curve"); c.add_argument("--levels", default="4,8,16,32"); c.add_argument("--duration", type=int, default=30)
    c.add_argument("--pause", type=int, default=5); c.add_argument("--tools", action="store_true"); c.add_argument("--workload", choices=["mixed"], help="mixed: a spread of real tool steps, so containers are made"); c.add_argument("--out")
    b = sub.add_parser("burst", help="N runs at once, each a real agent loop; reads every run back")
    b.add_argument("--concurrency", type=int, default=100)
    b.add_argument("--wait", type=int, default=300, help="seconds to wait for every run to finish")
    b.add_argument("--prompt", action="append", help="prompt to use; repeat to spread several")
    b.add_argument("--workload", choices=["mixed"])
    b.add_argument("--out")
    a = ap.parse_args()
    res = {"startup": startup, "curve": curve, "burst": burst}[a.cmd](a)
    text = json.dumps(res, indent=2)
    print(text)
    if a.out:
        open(a.out, "w").write(text + "\n")


if __name__ == "__main__":
    main()
