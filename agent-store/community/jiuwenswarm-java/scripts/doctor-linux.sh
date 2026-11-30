#!/usr/bin/env bash
set -uo pipefail

failures=0
warnings=0

pass() { printf 'PASS  %s\n' "$1"; }
warn() { printf 'WARN  %s\n' "$1"; warnings=$((warnings + 1)); }
fail() { printf 'FAIL  %s\n' "$1" >&2; failures=$((failures + 1)); }

if [[ -r /etc/os-release ]]; then
  # shellcheck disable=SC1091
  source /etc/os-release
  if [[ "${ID:-}" == "ubuntu" && ("${VERSION_ID:-}" == "22.04" || "${VERSION_ID:-}" == "24.04") ]]; then
    pass "Ubuntu ${VERSION_ID} is in the release matrix"
  else
    fail "Ubuntu 22.04 or 24.04 is required; found ${PRETTY_NAME:-unknown Linux}"
  fi
else
  fail "Cannot read /etc/os-release"
fi

architecture=$(uname -m)
if [[ "${architecture}" == "x86_64" ]]; then
  pass "Architecture is x86_64"
else
  fail "x86_64 is required; found ${architecture}"
fi

java_home_override=${JIUWENSWARM_JAVA_HOME:-${JAVA_HOME:-}}
java_command=java
javac_command=javac
if [[ -n "${java_home_override}" ]]; then
  java_command="${java_home_override}/bin/java"
  javac_command="${java_home_override}/bin/javac"
fi
if command -v "${java_command}" >/dev/null 2>&1 && command -v "${javac_command}" >/dev/null 2>&1; then
  java_version=$("${java_command}" -version 2>&1 | head -n 1)
  java_major=$("${java_command}" -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.version =/{print $2; exit}' | cut -d. -f1)
  if [[ "${java_major}" == "21" ]]; then
    pass "JDK ${java_major} is available (${java_version})"
  else
    fail "JDK 21 is required (${java_version})"
  fi
else
  fail "java and javac must both be on PATH"
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "${script_dir}/.." && pwd)
wrapper_properties="${repo_root}/.mvn/wrapper/maven-wrapper.properties"
if [[ -x "${repo_root}/mvnw" ]] && grep -q 'apache-maven/3.9.16/' "${wrapper_properties}" 2>/dev/null; then
  pass "Maven Wrapper 3.9.16 is configured"
else
  maven_command=${MAVEN_CMD:-mvn}
  maven_version=$("${maven_command}" -version 2>/dev/null | head -n 1)
  if [[ "${maven_version}" == *'Apache Maven 3.9.16'* ]]; then
    pass "Maven 3.9.16 is available through MAVEN_CMD/PATH"
  else
    fail "Maven 3.9.16 is required; provide a wrapper or set MAVEN_CMD to its executable"
  fi
fi

node_command=${JIUWENSWARM_NODE:-node}
if command -v "${node_command}" >/dev/null 2>&1; then
  node_version=$("${node_command}" --version 2>/dev/null)
  node_major=${node_version#v}
  node_major=${node_major%%.*}
  if [[ "${node_major}" =~ ^[0-9]+$ ]] && ((node_major >= 20)); then
    pass "Node ${node_version} is available"
  else
    fail "Node 20+ is required; found ${node_version}"
  fi
else
  fail "Node executable is unavailable: ${node_command}"
fi

python_command=${JIUWENSWARM_PYTHON:-python3}
if command -v "${python_command}" >/dev/null 2>&1; then
  python_version=$("${python_command}" -c 'import sys; print(".".join(map(str, sys.version_info[:3])))' 2>/dev/null)
  python_minor=$(printf '%s' "${python_version}" | cut -d. -f2)
  if [[ "${python_version}" == 3.* && "${python_minor}" =~ ^[0-9]+$ ]] && ((python_minor >= 11 && python_minor < 14)); then
    pass "Python ${python_version} is available"
  else
    fail "Python 3.11-3.13 is required; found ${python_version:-unknown}"
  fi
else
  fail "Python executable is unavailable: ${python_command}"
fi

if command -v bwrap >/dev/null 2>&1; then
  pass "bubblewrap is available for confined Agent command execution"
else
  fail "bubblewrap is required for the Agent command tool; install the Ubuntu bubblewrap package"
fi

free_kib=$(df -Pk . | awk 'NR==2 {print $4}')
if [[ "${free_kib}" =~ ^[0-9]+$ ]] && ((free_kib >= 5242880)); then
  pass "At least 5 GiB of disk space is free"
elif [[ "${free_kib}" =~ ^[0-9]+$ ]] && ((free_kib >= 2097152)); then
  warn "Less than 5 GiB is free; the build can proceed but optional dependencies may not fit"
elif [[ "${free_kib}" =~ ^[0-9]+$ ]]; then
  fail "Less than 2 GiB is free; refusing an online build"
else
  warn "Could not determine free disk space"
fi

if command -v curl >/dev/null 2>&1; then
  if curl --silent --show-error --head --max-time 5 https://repo.maven.apache.org/maven2/ >/dev/null 2>&1; then
    pass "Maven Central is reachable"
  else
    warn "Maven Central is not reachable; cached/offline builds may still work"
  fi
else
  warn "curl is unavailable; network reachability was not checked"
fi

printf '\nResult: %d failure(s), %d warning(s)\n' "${failures}" "${warnings}"
exit "${failures}"
