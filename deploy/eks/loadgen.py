#!/usr/bin/env python3
"""Fire N concurrent real agent runs at theharness and record what each one did.

Every run is a real gpt-4o-mini loop that must call run_command in a sandbox pod.
Writes one JSON object per run to --out, so the analysis never depends on this process's memory.
"""
import argparse, json, threading, time, urllib.request, urllib.error, sys

TERMINAL = {"COMPLETED", "FAILED", "INTERRUPTED", "CANCELED", "CANCELLED"}

def call(method, url, body=None, token=None, timeout=120):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, raw, time.time() - t0
    except urllib.error.HTTPError as e:
        return e.code, e.read(), time.time() - t0
    except Exception as e:
        return -1, str(e).encode(), time.time() - t0

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:8082")
    ap.add_argument("--auth", default="http://127.0.0.1:8081")
    ap.add_argument("--n", type=int, default=10)
    ap.add_argument("--email", default=None)
    ap.add_argument("--password", default="HarnessLoad!2026")
    ap.add_argument("--prompt", default="Use the run_command tool to print the current directory and the hostname, then reply with one short sentence saying what you ran.")
    ap.add_argument("--out", default="load.jsonl")
    ap.add_argument("--timeout", type=float, default=300.0)
    ap.add_argument("--conversations", action="store_true", help="one conversation per run")
    args = ap.parse_args()

    email = args.email or "load-%d@example.com" % int(time.time())
    code, raw, _ = call("POST", args.auth + "/signup", {"email": email, "password": args.password})
    if code != 200:
        code, raw, _ = call("POST", args.auth + "/login", {"email": email, "password": args.password})
    if code != 200:
        print("auth failed", code, raw[:400]); sys.exit(1)
    token = json.loads(raw)["token"]
    print("signed in as", email, flush=True)

    bases = [b.strip() for b in args.base.split(",") if b.strip()]
    results = [None] * args.n
    barrier = threading.Barrier(args.n)

    def one(i):
        base = bases[i % len(bases)]
        conv = None
        if args.conversations:
            c, r, _ = call("POST", base + "/conversations", {}, token)
            if c in (200, 201):
                try: conv = json.loads(r).get("conversation_id")
                except Exception: conv = None
        body = {"prompt": args.prompt, "async": True}
        if conv: body["conversation_id"] = conv
        barrier.wait()
        code, raw, post_ms = call("POST", base + "/chat", body, token)
        rec = {"i": i, "base": base, "post_code": code, "post_ms": round(post_ms * 1000),
               "post_body": raw[:600].decode("utf-8", "replace")}
        run_id = None
        if code in (200, 202):
            try: run_id = json.loads(raw).get("run_id")
            except Exception: pass
        rec["run_id"] = run_id
        if run_id:
            deadline = time.time() + args.timeout
            last = None
            while time.time() < deadline:
                c, r, _ = call("GET", base + "/runs/" + run_id, None, token)
                if c == 200:
                    try: last = json.loads(r)
                    except Exception: last = None
                    if last and last.get("status") in TERMINAL:
                        break
                time.sleep(0.5)
            # The sandbox startup phases are collected on a side thread once the pod is ready, so the
            # event can land just after the run reaches a terminal state. One more read picks it up.
            time.sleep(0.5)
            c, r, _ = call("GET", base + "/runs/" + run_id, None, token)
            if c == 200:
                try: last = json.loads(r)
                except Exception: pass
            rec["final"] = last
            rec["done_ms"] = round((time.time() - (time.time() - post_ms)) * 0)  # placeholder, replaced below
        results[i] = rec

    t0 = time.time()
    threads = [threading.Thread(target=one, args=(i,)) for i in range(args.n)]
    for t in threads: t.start()
    for t in threads: t.join()
    wall = time.time() - t0

    with open(args.out, "w") as f:
        for rec in results:
            if rec is not None:
                f.write(json.dumps(rec) + "\n")
    print("wall_seconds %.1f" % wall, flush=True)

if __name__ == "__main__":
    main()
