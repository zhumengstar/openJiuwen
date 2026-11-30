#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "${script_dir}/.." && pwd)
source_root=${1:-"${repo_root}/../jiuwenswarm-0.2.5/jiuwenswarm/resources"}
destination="${repo_root}/jiuwenswarm-resources/src/main/resources"

if [[ ! -f "${source_root}/config.yaml" || ! -d "${source_root}/agent/workspace" ]]; then
  echo "Invalid JiuwenSwarm resource source: ${source_root}" >&2
  exit 2
fi

mkdir -p "${destination}"
rsync -a \
  --exclude='agent/workspace/skills/' \
  --exclude='__pycache__/' \
  --exclude='*.pyc' \
  "${source_root}/" "${destination}/"

while IFS= read -r -d '' shell_file; do
  chmod 0755 "${shell_file}"
done < <(find "${destination}" -type f -name '*.sh' -print0)

echo "Synced resources into ${destination} (agent/workspace/skills excluded by owner decision)"
