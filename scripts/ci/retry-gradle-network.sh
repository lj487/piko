#!/usr/bin/env bash
# Retry only transient dependency/network failures. Never hide a compiler/test failure.
set -uo pipefail
log_dir="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
log="$(mktemp "$log_dir/piko-gradle-network.XXXXXX")"
trap 'rm -f "$log"' EXIT
for attempt in 1 2 3; do
    "$@" 2>&1 | tee "$log"
    status=${PIPESTATUS[0]}
    if [[ "$status" == 0 ]]; then exit 0; fi
    if ! grep -Eiq 'Received status code (429|502|503|504)|HTTP[^[:digit:]]*(429|502|503|504)|Too Many Requests|Connection timed out|Read timed out|Connection reset|Temporary failure in name resolution|UnknownHostException|ConnectException' "$log"; then
        exit "$status"
    fi
    # A genuine compilation error or failed test must never be treated as infrastructure.
    if grep -Eq '(^e: |Compilation error|There were failing tests|[0-9]+ tests? completed, [1-9][0-9]* failed)' "$log"; then
        exit "$status"
    fi
    if [[ "$attempt" == 3 ]]; then
        echo "::warning::Transient Gradle network failures exhausted after three attempts"
        exit 75
    fi
    echo "::warning::Transient Gradle network failure; retry $((attempt+1))/3"
    sleep "$((attempt*20))"
done
