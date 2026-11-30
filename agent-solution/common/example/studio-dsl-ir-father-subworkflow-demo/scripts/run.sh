#!/usr/bin/env bash
# Run father/sub-workflow IR demo. Secrets from env / local .env only — never committed.
# Process environment wins: .env fills only keys that are not already set.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

# Load .env without clobbering variables already present in the process env
# (matches .env.example / README "process env takes precedence").
load_dotenv() {
  local file="$1"
  [[ -f "$file" ]] || return 0
  local line key val
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    [[ -z "${line//[[:space:]]/}" || "$line" =~ ^[[:space:]]*# ]] && continue
    [[ "$line" == *=* ]] || continue
    key="${line%%=*}"
    val="${line#*=}"
    key="${key#"${key%%[![:space:]]*}"}"
    key="${key%"${key##*[![:space:]]}"}"
    val="${val#"${val%%[![:space:]]*}"}"
    val="${val%"${val##*[![:space:]]}"}"
    if [[ "$val" =~ ^\".*\"$ || "$val" =~ ^\'.*\'$ ]]; then
      val="${val:1:${#val}-2}"
    fi
    [[ -n "$key" ]] || continue
    # Skip if already set in the environment (even empty export counts as set).
    # Bash 3.2 (macOS /bin/bash) has no [[ -v ]]; declare -p works for both.
    if declare -p "$key" >/dev/null 2>&1; then
      continue
    fi
    export "${key}=${val}"
  done < "$file"
}

load_dotenv .env

OFFLINE=0
for a in "$@"; do
  if [[ "$a" == "--offline" ]]; then
    OFFLINE=1
    break
  fi
done
if [[ "${DEMO_OFFLINE:-}" == "1" || "${DEMO_OFFLINE:-}" == "true" ]]; then
  OFFLINE=1
fi

if [[ "$OFFLINE" -eq 0 ]]; then
  if [[ -z "${LLM_API_KEY:-}" || "${LLM_API_KEY}" == "your-api-key-here" ]]; then
    echo "LLM_API_KEY missing. export it, or run with --offline / DEMO_OFFLINE=true." >&2
    exit 2
  fi
fi

# Child code nodes declare sandbox; allow local python fallback for the demo.
export STUDIO_DSL_SANDBOX_STRICT="${STUDIO_DSL_SANDBOX_STRICT:-false}"

mvn -q -DskipTests package exec:java -Dexec.args="$*"
