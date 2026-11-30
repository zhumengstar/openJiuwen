#!/usr/bin/env bash
# =============================================================================
# verify-image-format.sh
# =============================================================================
# Verify Docker image tarballs use legacy docker-archive format (not OCI).
#
# Background: customer environments run Docker < 20.10 and some 国产化 distros
# that fail to `docker load` OCI-format tars (oci-layout + blobs/sha256/...).
# `docker save` on buildkit-enabled hosts can produce OCI layout even when
# asked for legacy — this script catches that before tars ship.
#
# Usage:
#   scripts/verify-image-format.sh [directory]
#
# Default directory: ./images
# Exits 0 if all *.tar are legacy docker-archive (or no tars found).
# Exits 1 if any tar is OCI format, missing manifest.json, or malformed.
#
# Requires python3 (standard on all deploy hosts). No Node/Bun needed.
# =============================================================================

set -euo pipefail

DIR="${1:-./images}"

if [ ! -d "$DIR" ]; then
  echo "[skip] directory does not exist: $DIR"
  exit 0
fi

# Collect *.tar (nullglob handles the no-match case)
shopt -s nullglob
tars=("$DIR"/*.tar)
shopt -u nullglob

if [ "${#tars[@]}" -eq 0 ]; then
  echo "[skip] no .tar files in $DIR"
  exit 0
fi

fail=0
for tar in "${tars[@]}"; do
  # Inline python3 — same logic as scripts/da-packer/src/lib/image-format.ts
  # (kept in sync deliberately; both gates must agree).
  result=$(python3 -c "
import tarfile, json, sys
path = '$tar'
try:
    t = tarfile.open(path)
except Exception as e:
    print(f'FAIL: cannot open tar: {e}')
    sys.exit(1)

names = {n.lstrip('./') for n in t.getnames()}

# Detect OCI layout explicitly — clearer error than 'missing manifest'
is_oci_layout = 'oci-layout' in names
has_blobs_dir = any(n.startswith('blobs/') for n in names)
if is_oci_layout or has_blobs_dir:
    signals = []
    if is_oci_layout:
        signals.append('oci-layout file')
    if has_blobs_dir:
        signals.append('blobs/ directory')
    print(f\"FAIL: OCI layout detected ({' + '.join(signals)}). Legacy docker-archive required — re-run with DOCKER_BUILDKIT=0 or convert with DA_Deploy/oci2legacy.py\")
    sys.exit(1)

if 'manifest.json' not in names:
    sample = sorted(names)[:5]
    more = f' (and {len(names) - 5} more)' if len(names) > 5 else ''
    print(f'FAIL: manifest.json not found at tar root. Top-level: {sample}{more}')
    sys.exit(1)

# Read manifest.json content
manifest_member = None
for m in t.getmembers():
    if m.name.lstrip('./') == 'manifest.json':
        manifest_member = m
        break
if manifest_member is None:
    print('FAIL: manifest.json listed but not extractable')
    sys.exit(1)

f = t.extractfile(manifest_member)
if f is None:
    print('FAIL: manifest.json listed but not readable')
    sys.exit(1)

raw = f.read().decode('utf-8', errors='replace')
try:
    parsed = json.loads(raw)
except Exception as e:
    print(f'FAIL: manifest.json is not valid JSON: {e}')
    sys.exit(1)

if not isinstance(parsed, list) or len(parsed) == 0:
    print('FAIL: manifest.json must be a non-empty array (legacy docker-archive schema)')
    sys.exit(1)

first = parsed[0]
if not isinstance(first, dict):
    print('FAIL: manifest.json[0] must be an object')
    sys.exit(1)

missing = [k for k in ('Config', 'RepoTags', 'Layers') if k not in first]
if missing:
    print(f'FAIL: manifest.json[0] missing required keys: {missing}')
    sys.exit(1)

layers = first['Layers']
if not isinstance(layers, list):
    print('FAIL: manifest.json[0].Layers must be an array')
    sys.exit(1)

repo_tags = first['RepoTags']
tags_str = ','.join(repo_tags) if isinstance(repo_tags, list) else str(repo_tags)
print(f\"OK: legacy docker-archive ({tags_str}, {len(layers)} layers)\")
" 2>&1) || fail=1
  echo "$(basename "$tar"): $result"
done

if [ "$fail" -ne 0 ]; then
  echo ""
  echo "[FAIL] one or more tarballs are not legacy docker-archive format"
  exit 1
fi

echo ""
echo "[OK] all ${#tars[@]} tarball(s) are legacy docker-archive format"
exit 0
