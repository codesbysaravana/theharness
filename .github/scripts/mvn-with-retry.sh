#!/usr/bin/env bash
# Runs Maven, retrying only when dependency resolution failed for a reason outside the repo.
#
# Why this exists: on 2026-12-19 the "real container" job failed on a commit whose tree was identical
# to one that had passed seven minutes earlier. The failure was Maven Central answering 429 Too Many
# Requests while resolving maven-failsafe-plugin, which only the docker-it profile needs, so it is not
# in the cache until a run succeeds. A rate limit from Central is not a red test and must not read as
# one, but a real failure must still fail the job on the first attempt.
set -o pipefail

max_attempts=3
log=$(mktemp)
attempt=1

while true; do
    if "$@" 2>&1 | tee "$log"; then
        rm -f "$log"
        exit 0
    fi

    transient='Could not transfer artifact|Could not resolve dependencies|status code: 429|status code: 5[0-9][0-9]|Connection reset|Read timed out|Temporary failure in name resolution'
    if [ "$attempt" -ge "$max_attempts" ] || ! grep -Eq "$transient" "$log"; then
        rm -f "$log"
        exit 1
    fi

    attempt=$((attempt + 1))
    echo "::warning::dependency resolution failed for a transient reason; retrying ($attempt of $max_attempts) in 20s"
    sleep 20
done
