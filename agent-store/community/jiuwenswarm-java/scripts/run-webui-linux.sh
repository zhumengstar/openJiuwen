#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "${script_dir}/.." && pwd)
api_config=
frontend_root="${repo_root}/jiuwenswarm-channel/web/frontend"
data_dir=${JIUWENSWARM_JAVA_DATA_DIR:-${JIUWENSWARM_DATA_DIR:-${HOME}/.jiuwenswarm-java}}
frontend_port=${FRONTEND_PORT:-5174}
agent_port=${AGENT_SERVER_PORT:-18093}
web_port=${WEB_PORT:-18999}

while (($# > 0)); do
  case "$1" in
    --data-dir|--server-port|--gateway-port)
      [[ $# -ge 2 ]] || { printf '%s requires a value\n' "$1" >&2; exit 2; }
      case "$1" in
        --data-dir) data_dir=$2 ;;
        --server-port) agent_port=$2 ;;
        --gateway-port) web_port=$2 ;;
      esac
      shift 2
      ;;
    --api-config)
      [[ $# -ge 2 ]] || { printf '%s\n' '--api-config requires a file path' >&2; exit 2; }
      api_config=$2
      shift 2
      ;;
    --frontend-port)
      [[ $# -ge 2 ]] || { printf '%s\n' '--frontend-port requires a port' >&2; exit 2; }
      frontend_port=$2
      shift 2
      ;;
    --help|-h)
      printf 'Usage: %s [--data-dir DIR] [--api-config FILE] [--server-port PORT] [--gateway-port PORT] [--frontend-port PORT]\n' "$0"
      exit 0
      ;;
    *)
      printf 'Unknown option: %s\n' "$1" >&2
      exit 2
      ;;
  esac
done

java_home_resolved=$("${script_dir}/bootstrap-jdk21-linux.sh" --print-java-home)
export JAVA_HOME=${java_home_resolved}
export JIUWENSWARM_JAVA_HOME=${java_home_resolved}
export PATH="${JAVA_HOME}/bin:${PATH}"

node_command=${JIUWENSWARM_NODE:-node}
command -v "${node_command}" >/dev/null 2>&1 || {
  printf 'Node is unavailable: %s\n' "${node_command}" >&2
  exit 1
}
node_path=$(command -v "${node_command}")
node_version=$("${node_path}" --version)
node_major=${node_version#v}
node_major=${node_major%%.*}
if [[ ! "${node_major}" =~ ^[0-9]+$ ]] || ((node_major < 20)); then
  printf 'Node 20+ is required; found %s. Set JIUWENSWARM_NODE to a newer executable.\n' \
    "${node_version}" >&2
  exit 1
fi
export PATH="$(dirname -- "${node_path}"):${PATH}"

read_json_value() {
  "${node_command}" -e '
    const fs = require("node:fs");
    const data = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
    const value = data[process.argv[2]];
    if (value !== undefined && value !== null) process.stdout.write(String(value));
  ' "$1" "$2"
}

if [[ -n "${api_config}" ]]; then
  [[ -f "${api_config}" && ! -L "${api_config}" ]] || {
    printf 'API config must be a regular non-symbolic-link file: %s\n' "${api_config}" >&2
    exit 1
  }
  export LLM_API_BASE=$(read_json_value "${api_config}" API_BASE)
  export LLM_API_KEY=$(read_json_value "${api_config}" API_KEY)
  export LLM_MODEL_NAME=$(read_json_value "${api_config}" MODEL_NAME)
  export LLM_PROVIDER=$(read_json_value "${api_config}" MODEL_PROVIDER)
  export LLM_SSL_VERIFY=$(read_json_value "${api_config}" LLM_SSL_VERIFY)
  export LLM_SSL_VERIFY=${LLM_SSL_VERIFY:-true}
else
  export LLM_API_BASE=${LLM_API_BASE:-${API_BASE:-}}
  export LLM_API_KEY=${LLM_API_KEY:-${API_KEY:-}}
  export LLM_MODEL_NAME=${LLM_MODEL_NAME:-${MODEL_NAME:-}}
  export LLM_PROVIDER=${LLM_PROVIDER:-${MODEL_PROVIDER:-OpenAI}}
  export LLM_SSL_VERIFY=${LLM_SSL_VERIFY:-true}
fi

mkdir -p "${data_dir}"
export JIUWENSWARM_JAVA_DATA_DIR=$(cd -- "${data_dir}" && pwd -P)
export JIUWENSWARM_DATA_DIR=${JIUWENSWARM_JAVA_DATA_DIR}
for port in "${agent_port}" "${web_port}" "${frontend_port}"; do
  [[ "$port" =~ ^[0-9]+$ ]] && ((port > 0 && port < 65536)) || { printf 'Invalid port\n' >&2; exit 2; }
done
[[ "${agent_port}" != "${web_port}" && "${agent_port}" != "${frontend_port}" && "${web_port}" != "${frontend_port}" ]] || {
  printf 'Server, Gateway and Vite require distinct ports\n' >&2; exit 2;
}
"${node_path}" --input-type=module - "${agent_port}" "${web_port}" "${frontend_port}" <<'JS'
import net from 'node:net';
for (const port of process.argv.slice(2)) {
  const probe=net.createServer();
  await new Promise((resolve,reject)=>{
    probe.once('error',()=>reject(new Error(`Port ${port} is unavailable; stop its owner explicitly first`)));
    probe.listen(Number(port),'127.0.0.1',()=>probe.close(resolve));
  });
}
JS

server_jar="${repo_root}/jiuwenswarm-server/target/jiuwenswarm-server-0.2.5-SNAPSHOT-exec.jar"
[[ -f "${server_jar}" ]] || {
  printf 'Server JAR is missing: %s\n' "${server_jar}" >&2
  printf '%s\n' 'Build it with: mvn -B -pl jiuwenswarm-server -am package -DskipTests' >&2
  exit 1
}
[[ -d "${frontend_root}/node_modules" ]] || {
  printf 'Frontend dependencies are missing. Run npm ci in: %s\n' "${frontend_root}" >&2
  exit 1
}

runtime_dir=${JIUWENSWARM_RUNTIME_DIR:-${JIUWENSWARM_JAVA_DATA_DIR:-${HOME}/.jiuwenswarm-java}/runtime}
log_dir="${runtime_dir}/dev-webui-logs"
mkdir -p "${log_dir}"

children=()
stop_children() {
  local pid
  for pid in "${children[@]}"; do
    if kill -0 "${pid}" 2>/dev/null; then
      kill "${pid}" 2>/dev/null || true
    fi
  done
  wait "${children[@]}" 2>/dev/null || true
}
trap stop_children EXIT INT TERM

export AGENT_SERVER_PORT=${agent_port}
export AGENT_SERVER_URL="ws://127.0.0.1:${agent_port}/ws"
export WEB_HOST=127.0.0.1
export WEB_PORT=${web_port}
export GATEWAY_PORT=${GATEWAY_PORT:-0}
export FRONTEND_PORT=${frontend_port}

java -jar "${server_jar}" --server.address=127.0.0.1 --server.port="${agent_port}" >"${log_dir}/agentserver.log" 2>&1 &
children+=("$!")
wait_port() {
  local port=$1 pid=$2
  for ((attempt=0; attempt<90; attempt++)); do
    kill -0 "${pid}" 2>/dev/null || return 1
    if (exec 3<>"/dev/tcp/127.0.0.1/${port}") 2>/dev/null; then return 0; fi
    sleep 1
  done
  printf 'Service did not become ready on port %s\n' "${port}" >&2
  return 1
}
wait_port "${agent_port}" "${children[0]}"
java -Dloader.main=com.openjiuwen.swarm.gateway.AppGateway \
  -cp "${server_jar}" org.springframework.boot.loader.launch.PropertiesLauncher \
  >"${log_dir}/gateway.log" 2>&1 &
children+=("$!")
wait_port "${web_port}" "${children[1]}"
curl --fail --silent "http://127.0.0.1:${web_port}/api/capabilities" >/dev/null
(
  cd "${frontend_root}"
  unset LLM_API_KEY API_KEY LLM_API_BASE API_BASE LLM_MODEL_NAME MODEL_NAME
  exec "${node_path}" node_modules/vite/bin/vite.js --host 127.0.0.1 --port "${frontend_port}" --strictPort
) >"${log_dir}/vite.log" 2>&1 &
children+=("$!")
wait_port "${frontend_port}" "${children[2]}"

printf 'AgentServer: ws://127.0.0.1:%s/ws\n' "${agent_port}"
printf 'Gateway:    ws://127.0.0.1:%s/ws\n' "${web_port}"
printf 'WebUI:      http://127.0.0.1:%s\n' "${frontend_port}"
printf 'Logs:       %s\n' "${log_dir}"
printf '%s\n' 'Models: saved backend configuration takes precedence over environment fallback.'
printf '%s\n' 'Press Ctrl-C to stop all three processes.'

wait -n "${children[@]}"
printf '%s\n' 'One WebUI process exited; stopping the remaining processes.' >&2
exit 1
