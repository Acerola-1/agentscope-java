#!/bin/bash
# Live A/B driver for todo_write receipt modes. Requires EXP_API_KEY / EXP_BASE_URL in env.
# Optional: EXP_MODEL (default qwen3.8-max).
# Prereq: from repo root, install modules and build classpath (see HANDOFF.md).
# usage: run-ab.sh <repeats> [firstRunIndex]
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
CP_FILE="$REPO_ROOT/agentscope-examples/documentation/target/todo-ab-cp.txt"
CP="$REPO_ROOT/agentscope-examples/documentation/target/classes:$(cat "$CP_FILE")"
cd "$REPO_ROOT" || exit 1
START="${2:-1}"
END=$(("${1:-3}"))
for i in $(seq "$START" "$END"); do
  for mode in baseline keepFull receipt; do
    echo "=== RUN $mode r$i $(date +%H:%M:%S) ==="
    java -cp "$CP" io.agentscope.examples.documentation2.exp.TodoAbExperiment "$mode" "r$i"
  done
done
echo "=== ALL DONE ==="
