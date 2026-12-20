#!/usr/bin/env python3
import json, sys, statistics

def pct(xs, p):
    if not xs: return None
    xs = sorted(xs)
    k = max(0, min(len(xs) - 1, int(round((p / 100.0) * (len(xs) - 1)))))
    return xs[k]

rows = [json.loads(l) for l in open(sys.argv[1]) if l.strip()]
codes = {}
statuses = {}
tot, startup, ttfm, steps, tokens = [], [], [], [], []
errors = []
for r in rows:
    codes[r["post_code"]] = codes.get(r["post_code"], 0) + 1
    f = r.get("final") or {}
    st = f.get("status", "NO_RECORD")
    statuses[st] = statuses.get(st, 0) + 1
    if f.get("total_ms"): tot.append(f["total_ms"])
    if f.get("startup_ms") is not None: startup.append(f["startup_ms"])
    if f.get("time_to_first_model_call_ms") is not None: ttfm.append(f["time_to_first_model_call_ms"])
    if f.get("step") is not None: steps.append(f["step"])
    if f.get("tokens"): tokens.append(f["tokens"])
    if f.get("error"): errors.append(f["error"][:200])

def show(name, xs, unit="ms"):
    if not xs: print(f"{name}: none"); return
    print(f"{name}: n={len(xs)} p50={pct(xs,50):.0f}{unit} p95={pct(xs,95):.0f}{unit} p99={pct(xs,99):.0f}{unit} min={min(xs)}{unit} max={max(xs)}{unit}")

print("runs:", len(rows))
print("post codes:", codes)
print("final statuses:", statuses)
show("completion total_ms", tot)
show("sandbox startup_ms", startup)
show("first_model_call_ms", ttfm)
print("steps: total=%s avg=%s" % (sum(steps), round(statistics.mean(steps), 2) if steps else 0))
print("tokens: total=%s" % sum(tokens))
if errors:
    print("errors (%d):" % len(errors))
    from collections import Counter
    for e, c in Counter(errors).most_common(6): print("  %dx %s" % (c, e))
