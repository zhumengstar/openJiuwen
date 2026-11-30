#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "${script_dir}/.." && pwd)
runtime_root=${JIUWENSWARM_RUNTIME_DIR:-${JIUWENSWARM_DATA_DIR:-${HOME}/.jiuwenswarm-java}/runtime}
python_command=${JIUWENSWARM_PYTHON:-python3}
node_command=${JIUWENSWARM_NODE:-node}
skill=base
skip_node=0
skip_jdk=0

usage() {
  echo "Usage: $0 [--skill <group>] [--skip-node] [--skip-jdk]"
  echo "Groups: base, advanced-daily-report, ascend-pytorch, ascend-analysis, gitcode-api,"
  echo "        playwright, deepsearch, ppt-creation, skill-creator, enterprise-doc, skill-omni"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --skill) skill=${2:?--skill requires a value}; shift 2 ;;
    --skip-node) skip_node=1; shift ;;
    --skip-jdk) skip_jdk=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ "${skip_jdk}" -eq 0 ]]; then
  java_home_resolved=$("${script_dir}/bootstrap-jdk21-linux.sh" --print-java-home)
  echo "JDK 21 ready: ${java_home_resolved}"
fi

requirements_file="${repo_root}/scripts/requirements/${skill}.txt"
if [[ ! -f "${requirements_file}" ]]; then
  echo "Unknown skill dependency group: ${skill}" >&2
  usage >&2
  exit 2
fi

if ! command -v "${python_command}" >/dev/null 2>&1; then
  echo "Python executable is unavailable: ${python_command}" >&2
  exit 1
fi
python_minor=$("${python_command}" -c 'import sys; print(sys.version_info.minor)')
if [[ "$("${python_command}" -c 'import sys; print(sys.version_info.major)')" != 3 ]] \
    || ((python_minor < 11 || python_minor >= 14)); then
  echo "Python 3.11-3.13 is required" >&2
  exit 1
fi

python_runtime="${runtime_root}/python"
mkdir -p "${runtime_root}"
if [[ ! -x "${python_runtime}/bin/python" ]]; then
  "${python_command}" -m venv "${python_runtime}"
fi
"${python_runtime}/bin/python" -m pip install --upgrade pip
"${python_runtime}/bin/python" -m pip install -r "${requirements_file}"

if [[ "${skip_node}" -eq 0 ]]; then
  if ! command -v "${node_command}" >/dev/null 2>&1; then
    echo "Node executable is unavailable: ${node_command}" >&2
    exit 1
  fi
  node_major=$("${node_command}" --version | sed 's/^v//' | cut -d. -f1)
  if ((node_major < 20)); then
    echo "Node 20+ is required" >&2
    exit 1
  fi
  node_runtime="${runtime_root}/node/scripts"
  mkdir -p "${node_runtime}"
  # scripts/ also hosts the Linux shell scripts; install only the Node project entries.
  rsync -a --delete \
    "${repo_root}/scripts/package.json" \
    "${repo_root}/scripts/package-lock.json" \
    "${repo_root}/scripts/bridge" \
    "${node_runtime}/"
  npm ci --omit=dev --prefix "${node_runtime}"
fi

echo "Runtime ready: ${runtime_root}"
echo "Set JIUWENSWARM_PYTHON=${python_runtime}/bin/python to use the managed Python runtime."
