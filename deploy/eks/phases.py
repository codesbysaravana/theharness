#!/usr/bin/env python3
"""Split sandbox pod startup into the phases it actually spent its time in.

Reads the JSONL that loadgen.py writes (one object per run, the run's final record under "final")
and prints, per phase, the p50 and p95 across the runs that reported it. The timestamps come from
the cluster's own record of the pod - its creationTimestamp, its PodScheduled and Ready conditions,
its container's startedAt and the scheduler/kubelet events - which the harness writes onto the run
as one "sandbox startup phases" event.

    deploy/eks/phases.py load-100.jsonl [load-400.jsonl ...]

A phase the cluster did not report for a run is -1 and that run is left out of that phase's sample
rather than counted as zero, so a missing event can never look like a free phase.
"""
import json
import sys


def pct(xs, p):
    if not xs:
        return None
    xs = sorted(xs)
    k = max(0, min(len(xs) - 1, int(round((p / 100.0) * (len(xs) - 1)))))
    return xs[k]


# name, from-key, to-key, what it means
PHASES = [
    ("api create", "requested_ms", "created_ms",
     "harness asked for the pod -> the API server made it"),
    ("scheduler", "created_ms", "scheduled_ms",
     "pod created -> a node accepted it"),
    ("kubelet start", "scheduled_ms", "pulling_ms",
     "scheduled -> the kubelet began pulling the image (workspace mount happens here)"),
    ("image pull", "pulling_ms", "pulled_ms",
     "image pull, or nothing when the image was already on the node"),
    ("container create", "pulled_ms", "containers_created_ms",
     "image present -> the runtime created the container"),
    ("container start", "containers_created_ms", "started_ms",
     "container created -> its process started"),
    ("ready", "started_ms", "ready_ms",
     "container started -> the pod's Ready condition flipped"),
    ("total", "requested_ms", "ready_ms",
     "harness asked for the pod -> ready"),
]


def phases_of(record):
    for event in record.get("events") or []:
        if event.get("kind") == "sandbox" and event.get("label") == "sandbox startup phases":
            try:
                return json.loads(event.get("meta") or "{}")
            except ValueError:
                return None
    return None


def main():
    files = sys.argv[1:]
    if not files:
        print(__doc__.strip())
        return 2
    for path in files:
        rows = [json.loads(line) for line in open(path) if line.strip()]
        samples = {name: [] for name, _, _, _ in PHASES}
        startup_ms = []
        seen = 0
        for row in rows:
            final = row.get("final") or {}
            if final.get("startup_ms") is not None:
                startup_ms.append(final["startup_ms"])
            phases = phases_of(final)
            if not phases:
                continue
            seen += 1
            for name, frm, to, _ in PHASES:
                a, b = phases.get(frm, -1), phases.get(to, -1)
                if a and b and a > 0 and b > 0 and b >= a:
                    samples[name].append(b - a)

        print("== %s  runs=%d  with phases=%d" % (path, len(rows), seen))
        if startup_ms:
            print("   admitted->sandbox ready (startup_ms): p50=%dms p95=%dms"
                  % (pct(startup_ms, 50), pct(startup_ms, 95)))
        print("   %-18s %8s %8s %8s %6s" % ("phase", "p50", "p95", "mean", "n"))
        for name, _, _, _ in PHASES:
            xs = samples[name]
            if not xs:
                print("   %-18s %8s %8s %8s %6d" % (name, "-", "-", "-", 0))
                continue
            print("   %-18s %7dms %7dms %7dms %6d"
                  % (name, pct(xs, 50), pct(xs, 95), sum(xs) // len(xs), len(xs)))
        print()
    return 0


if __name__ == "__main__":
    sys.exit(main())
