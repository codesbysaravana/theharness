#!/usr/bin/env python3
"""Times git_clone against the network and against the local mirror cache.

The tool clones shallow (depth 1, single branch, no tags, no submodules), so each measurement runs
exactly those flags. The cached case is what a run gets once the mirror exists and is inside
CLONE_CACHE_TTL_SECONDS: the clone comes off local disk with no fetch at all.

    python3 bench/clonecache.py --reps 3 --out bench/results/clone-cache.json
"""
import argparse
import json
import os
import shutil
import statistics
import subprocess
import tempfile
import time

REPOS = [
    "https://github.com/octocat/Hello-World",
    "https://github.com/pallets/flask",
]

CLONE_FLAGS = ["--depth", "1", "--single-branch", "--no-tags", "--no-recurse-submodules"]


def timed(command):
    start = time.monotonic()
    result = subprocess.run(command, capture_output=True, text=True)
    ms = int((time.monotonic() - start) * 1000)
    if result.returncode != 0:
        raise SystemExit("%s failed: %s" % (" ".join(command), result.stderr[-400:]))
    return ms


def tree_bytes(path):
    total = 0
    for root, _, files in os.walk(path):
        for name in files:
            full = os.path.join(root, name)
            if os.path.isfile(full) and not os.path.islink(full):
                total += os.path.getsize(full)
    return total


def measure(repo, reps, workdir):
    direct_ms = []
    direct_bytes = []
    for index in range(reps):
        target = os.path.join(workdir, "direct-%d" % index)
        direct_ms.append(timed(["git", "-c", "credential.helper=", "clone", *CLONE_FLAGS, "--", repo, target]))
        direct_bytes.append(tree_bytes(target))
        shutil.rmtree(target, ignore_errors=True)

    mirror = os.path.join(workdir, "mirror.git")
    mirror_ms = timed(["git", "-c", "credential.helper=", "clone", "--mirror", "--quiet", "--", repo, mirror])
    mirror_bytes = tree_bytes(mirror)

    warm_ms = []
    warm_bytes = []
    for index in range(reps):
        target = os.path.join(workdir, "warm-%d" % index)
        warm_ms.append(timed(["git", "clone", *CLONE_FLAGS, "--", "file://" + mirror, target]))
        warm_bytes.append(tree_bytes(target))
        shutil.rmtree(target, ignore_errors=True)

    shutil.rmtree(mirror, ignore_errors=True)

    return {
        "repo": repo,
        "direct_clone_ms": direct_ms,
        "direct_clone_median_ms": int(statistics.median(direct_ms)),
        "direct_clone_bytes": direct_bytes[0] if direct_bytes else 0,
        "mirror_clone_ms": mirror_ms,
        "mirror_bytes": mirror_bytes,
        "warm_clone_ms": warm_ms,
        "warm_clone_median_ms": int(statistics.median(warm_ms)),
        "warm_clone_bytes": warm_bytes[0] if warm_bytes else 0,
        "speedup": round(statistics.median(direct_ms) / max(1, statistics.median(warm_ms)), 2),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--reps", type=int, default=3)
    parser.add_argument("--out", default="")
    parser.add_argument("--repo", action="append", default=None)
    args = parser.parse_args()

    repos = args.repo or REPOS
    results = []
    for repo in repos:
        workdir = tempfile.mkdtemp(prefix="clonecache-")
        try:
            row = measure(repo, args.reps, workdir)
        finally:
            shutil.rmtree(workdir, ignore_errors=True)
        results.append(row)
        print(json.dumps(row), flush=True)

    report = {"reps": args.reps, "measured_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "results": results}
    if args.out:
        os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
        with open(args.out, "w") as handle:
            json.dump(report, handle, indent=2)
            handle.write("\n")
    print(json.dumps({"out": args.out or None, "repos": len(results)}))


if __name__ == "__main__":
    main()
