#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
swarm_root=$(cd -- "${script_dir}/.." && pwd)
runtime_root=${AGENT_RUNTIME_JAVA_DIR:-"${swarm_root}/../agent-runtime-java"}

if [[ ! -d "${runtime_root}/.git" || ! -f "${runtime_root}/pom.xml" ]]; then
  echo "Agent Runtime Java checkout not found: ${runtime_root}" >&2
  echo "Clone the develop branch as documented in docs/agent-runtime-java-development.md" >&2
  exit 1
fi

runtime_branch=$(git -C "${runtime_root}" branch --show-current)
if [[ "${runtime_branch}" != "develop" ]]; then
  echo "Agent Runtime Java must be on develop; found: ${runtime_branch:-detached HEAD}" >&2
  exit 1
fi

if [[ -n "$(git -C "${runtime_root}" status --porcelain)" ]]; then
  echo "Agent Runtime Java checkout must be clean before producing a SHA-qualified build" >&2
  exit 1
fi

runtime_sha=$(git -C "${runtime_root}" rev-parse HEAD)
runtime_sha_short=${runtime_sha:0:12}
runtime_revision=$(sed -nE \
  's/^[[:space:]]*<revision>([^<]+)<\/revision>[[:space:]]*$/\1/p' \
  "${runtime_root}/pom.xml" | head -n 1)
if [[ -z "${runtime_revision}" ]]; then
  echo "Cannot read the Agent Runtime Java revision from ${runtime_root}/pom.xml" >&2
  exit 1
fi

# Reuse the runtime location used by earlier JiuwenSwarm installations before
# asking the bootstrap script to download a second JDK 21 distribution.
legacy_java_home="${HOME}/.jiuwenswarm/runtime/jdk-21"
if [[ -z "${JIUWENSWARM_JAVA_HOME:-}" && -x "${legacy_java_home}/bin/java" ]]; then
  export JIUWENSWARM_JAVA_HOME=${legacy_java_home}
fi

java_home_resolved=$("${script_dir}/bootstrap-jdk21-linux.sh" --print-java-home)
export JAVA_HOME=${java_home_resolved}
export JIUWENSWARM_JAVA_HOME=${java_home_resolved}
export PATH="${JAVA_HOME}/bin:${PATH}"

local_version="${runtime_revision}-develop-${runtime_sha_short}"
printf 'Building Agent Runtime Java %s from %s\n' "${local_version}" "${runtime_sha}"
"${swarm_root}/mvnw" -B -f "${runtime_root}/pom.xml" \
  -pl :agent-service-app,:agent-service-adapters-agentcore -am \
  -Drevision="${local_version}" -DskipTests install

if (($# == 0)); then
  set -- -pl jiuwenswarm-server -am test
fi

printf 'Building JiuwenSwarm with agent-runtime.version=%s\n' "${local_version}"
"${swarm_root}/mvnw" -B -f "${swarm_root}/pom.xml" \
  -Dagent-runtime.version="${local_version}" "$@"
