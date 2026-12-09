#!/usr/bin/env bash
set -euo pipefail
durable_root="$(cd "$(dirname "$0")/../../../.." && pwd)"
durable_tmp="$(mktemp -d)"
trap 'rm -rf "$durable_tmp"' EXIT
cd "$durable_root"
durable_maven_args=()
if [[ -n "${DURABLE_MAVEN_REPOSITORY:-}" ]]; then
  durable_maven_args+=("-Dmaven.repo.local=$DURABLE_MAVEN_REPOSITORY")
fi
mvn -B -ntp -T1C ${durable_maven_args[@]+"${durable_maven_args[@]}"} -f agentscope-durable/pom.xml \
  -Pdurable-standalone -pl :agentscope-durable-example-spring-ai-chatclient -am package \
  -DskipTests -Djacoco.skip=true
durable_jar="$durable_root/agentscope-examples/durable/integrated/spring-ai-chatclient/target/agentscope-durable-example-spring-ai-chatclient.jar"
for phase in start resume; do
  java -jar "$durable_jar" \
    --durable.spring-ai.phase="$phase" \
    --durable.spring-ai.data-directory="$durable_tmp/data" \
    | tee "$durable_tmp/$phase.log"
done
grep -q \
  'phase=START .*turnStatus=WAITING executionState=RUNNING sideEffectPresent=false sideEffect=none modelInvocations=1' \
  "$durable_tmp/start.log"
grep -q \
  'phase=RESUME .*turnStatus=SUCCEEDED executionState=SUCCEEDED sideEffectPresent=true sideEffect=once modelInvocations=2 answer=Sandbox result applied: recovered' \
  "$durable_tmp/resume.log"
start_exec="$(sed -n 's/.*executionId=\([^ ]*\).*/\1/p' "$durable_tmp/start.log")"
resume_exec="$(sed -n 's/.*executionId=\([^ ]*\).*/\1/p' "$durable_tmp/resume.log")"
[[ -n "$start_exec" && "$start_exec" == "$resume_exec" ]]
