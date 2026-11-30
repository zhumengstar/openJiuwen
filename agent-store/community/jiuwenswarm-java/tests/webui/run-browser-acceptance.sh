#!/usr/bin/env bash
set -euo pipefail
suite_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "${suite_dir}/../.." && pwd)
[[ $# == 0 ]] || {
  printf 'Usage: %s\n' "$0" >&2; exit 2;
}
export WEBUI_TEST_ROOT
WEBUI_TEST_ROOT=$(mktemp -d /tmp/swarm-webui-acceptance-XXXXXX)
export WEBUI_TEST_URL=http://127.0.0.1:5274
printf 'Retained acceptance data: %s\n' "${WEBUI_TEST_ROOT}"
children=()
cleanup() {
  for pid in "${children[@]}"; do kill "${pid}" 2>/dev/null || true; done
  wait "${children[@]}" 2>/dev/null || true
}
trap cleanup EXIT INT TERM
node "${suite_dir}/fake-model.mjs" >"${WEBUI_TEST_ROOT}/fixture.log" 2>&1 &
children+=("$!")
test_java_home=$("${repo_root}/scripts/bootstrap-jdk21-linux.sh" --print-java-home)
node "${suite_dir}/search-proxy-fixture.mjs" "${WEBUI_TEST_ROOT}" "${test_java_home}" >"${WEBUI_TEST_ROOT}/search-fixture.log" 2>&1 &
children+=("$!")
for ((attempt=0; attempt<30; attempt++)); do
  [[ -f "${WEBUI_TEST_ROOT}/search-fixture/hosts" ]] && break
  kill -0 "${children[1]}" 2>/dev/null || { printf 'Search fixture exited\n' >&2; exit 1; }
  sleep 1
done
start_stack() {
  env -u LLM_API_BASE -u LLM_API_KEY -u LLM_MODEL_NAME -u LLM_PROVIDER \
  -u API_BASE -u API_KEY -u MODEL_NAME -u MODEL_PROVIDER \
  HTTPS_PROXY=http://127.0.0.1:18395 NO_PROXY=localhost,127.0.0.1 \
  FREE_SEARCH_DDG_ENABLED=true FREE_SEARCH_BING_ENABLED=true \
  JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=${WEBUI_TEST_ROOT}/search-fixture/truststore.p12 -Djavax.net.ssl.trustStorePassword=fixture-only -Djdk.net.hosts.file=${WEBUI_TEST_ROOT}/search-fixture/hosts" \
  bash "${repo_root}/scripts/run-webui-linux.sh" \
  --data-dir "${WEBUI_TEST_ROOT}/data" --server-port 18193 --gateway-port 19099 \
  --frontend-port 5274 >"${WEBUI_TEST_ROOT}/launcher.log" 2>&1 &
  stack_pid=$!
  children+=("${stack_pid}")
}
wait_ready() {
for ((attempt=0; attempt<120; attempt++)); do
  for pid in "${children[@]}"; do kill -0 "${pid}" 2>/dev/null || { printf 'Test service exited\n' >&2; exit 1; }; done
  if curl --fail --silent "${WEBUI_TEST_URL}/api/capabilities" >/dev/null; then break; fi
  sleep 1
done
curl --fail --silent "${WEBUI_TEST_URL}/api/capabilities" >/dev/null
}
start_stack
wait_ready
npm run test:browser --prefix "${suite_dir}"
kill "${stack_pid}"
wait "${stack_pid}" || true
children=("${children[@]:0:2}")
start_stack
wait_ready
node "${suite_dir}/restart-recovery.mjs"
