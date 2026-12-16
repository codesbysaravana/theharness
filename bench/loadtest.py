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


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("startup"); s.add_argument("--runs", type=int, default=12); s.add_argument("--out")
    c = sub.add_parser("curve"); c.add_argument("--levels", default="4,8,16,32"); c.add_argument("--duration", type=int, default=30)
    c.add_argument("--pause", type=int, default=5); c.add_argument("--tools", action="store_true"); c.add_argument("--workload", choices=["mixed"], help="mixed: a spread of real tool steps, so containers are made"); c.add_argument("--out")
    a = ap.parse_args()
    res = startup(a) if a.cmd == "startup" else curve(a)
    text = json.dumps(res, indent=2)
    print(text)
    if a.out:
        open(a.out, "w").write(text + "\n")


if __name__ == "__main__":
    main()
