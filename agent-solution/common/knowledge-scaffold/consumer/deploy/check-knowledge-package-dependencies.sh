#!/usr/bin/env bash
# Report Python imports in a knowledge package that are not available in the
# target JiuwenBox runtime.  The package is never executed.

set -euo pipefail

SELF=${BASH_SOURCE[0]}
while [ -L "$SELF" ] && command -v readlink >/dev/null 2>&1; do
    LINK_TARGET=$(readlink -- "$SELF")
    case "$LINK_TARGET" in
        /*) SELF=$LINK_TARGET ;;
        *)
            case $SELF in
                */*) SELF=${SELF%/*}/$LINK_TARGET ;;
                *) SELF=$LINK_TARGET ;;
            esac
            ;;
    esac
done
# Resolve the directory with shell built-ins only. This runs before the lib is
# sourced, so calling `dirname` here would turn a missing coreutils into a
# misleading "lib/jiuwenbox-common.sh not found" instead of naming the real cause.
case $SELF in
    */*) SELF_DIR=${SELF%/*} ;;
    *) SELF_DIR=. ;;
esac
SCRIPT_DIR=$(cd -- "${SELF_DIR:-/}" && pwd)
COMMON_LIB="${SCRIPT_DIR}/lib/jiuwenbox-common.sh"
[ -f "$COMMON_LIB" ] || { printf 'missing lib/jiuwenbox-common.sh\n' >&2; exit 2; }
. "$COMMON_LIB"

PACKAGE_DIR=""
CONTAINER=""
PYTHON_BIN="$DEFAULT_PYTHON_BIN"
STAGING_DIR=""

usage() {
    cat <<EOF
Usage: $(basename "$0") <knowledge-package-dir> [options]

Scan .py files without executing them and report imports unavailable in the
selected JiuwenBox Python runtime. Exit 0 when no imports are missing, 1 when
missing imports are found, and 2 for an invalid invocation or environment.

Options:
  --container NAME    JiuwenBox container (default: auto-detect)
  --python-bin PATH   Python interpreter inside the container
  -h, --help          Show this help
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --container) [ $# -ge 2 ] || die "--container requires a value"; CONTAINER=$2; shift 2 ;;
        --python-bin) [ $# -ge 2 ] || die "--python-bin requires a value"; PYTHON_BIN=$2; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        -*) usage >&2; die "unknown option: $1" ;;
        *) [ -z "$PACKAGE_DIR" ] || die "only one package directory may be supplied"; PACKAGE_DIR=$1; shift ;;
    esac
done

[ -n "$PACKAGE_DIR" ] || { usage >&2; exit 2; }
[ -d "$PACKAGE_DIR" ] || die "knowledge package directory does not exist: $PACKAGE_DIR"
PACKAGE_DIR=$(cd -- "$PACKAGE_DIR" && pwd)

cleanup() {
    if [ -n "$STAGING_DIR" ] && [ -n "$CONTAINER" ]; then
        docker exec "$CONTAINER" rm -rf "$STAGING_DIR" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT INT TERM HUP

require_docker
CONTAINER=$(resolve_container "$CONTAINER" "$JIUWENBOX_KEYWORD" "JiuwenBox" "--container")
require_running "$CONTAINER" "JiuwenBox"
require_jiuwenbox_container "$CONTAINER" ""
probe_runtime "$CONTAINER" "$PYTHON_BIN"

STAGING_DIR="/tmp/onto-dependency-scan-$(date +%s)-$$"
docker exec "$CONTAINER" mkdir -p "$STAGING_DIR"
docker cp "$PACKAGE_DIR/." "$CONTAINER:$STAGING_DIR/" >/dev/null

printf 'Scanning package: %s\n' "$PACKAGE_DIR"
printf 'Runtime: %s (%s) in %s\n' "$R_PYVER" "$R_ARCH" "$CONTAINER"

SCAN_STATUS=0
# 2>&1 必须写在 heredoc 重定向之前；放在结束符之后会被解析成一条只含重定向的
# 空命令（退出状态恒为 0），吞掉 docker exec 的真实退出码。
if SCAN_OUTPUT=$(docker exec -i \
    -e "ONTO_PACKAGE_ROOT=$STAGING_DIR" \
    "$CONTAINER" "$PYTHON_BIN" - 2>&1 <<'PY'
import ast
import importlib.metadata as metadata
import importlib.util
import os
import sys

root = os.environ["ONTO_PACKAGE_ROOT"]
stdlib = set(getattr(sys, "stdlib_module_names", ()))
installed = metadata.packages_distributions()
# packages_distributions() is keyed by import root (e.g. ``yaml``), which is
# exactly what AST import scanning produces. Distribution names are not used
# here because they often differ from the import name (PyYAML, scikit-learn).
available = set(installed)

# JiuwenBox injects the ontology-script SDK into the sandbox runtime image.
# It is deliberately not installed as a normal Python distribution, so it is
# absent from ``importlib.metadata.packages_distributions()`` and may also be
# outside the interpreter's default ``sys.path`` when this scanner is run via
# ``docker exec``.  Treat the platform-owned import root as available; the
# scanner is intended to find dependencies that the knowledge package itself
# must ship, not JiuwenBox's own SDK.
platform_roots = {"shared_capabilities"}

# Names shipped by the package itself are not third-party dependencies.
local_roots = set()
for directory, _, files in os.walk(root):
    for filename in files:
        if filename.endswith(".py"):
            local_roots.add(filename[:-3])
    for filename in files:
        if filename == "__init__.py":
            local_roots.add(os.path.basename(directory))

imports = {}
parse_errors = []
for directory, _, files in os.walk(root):
    for filename in files:
        if not filename.endswith(".py"):
            continue
        path = os.path.join(directory, filename)
        try:
            with open(path, "r", encoding="utf-8") as handle:
                tree = ast.parse(handle.read(), filename=path)
        except (OSError, UnicodeError, SyntaxError) as exc:
            parse_errors.append((path, str(exc)))
            continue
        names = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                names.update(alias.name.split(".")[0] for alias in node.names)
            elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
                names.add(node.module.split(".")[0])
        for name in names:
            imports.setdefault(name, []).append(path)

for path, error in parse_errors:
    print("ERROR\tparse\t%s\t%s" % (path, error.replace("\t", " ")))

missing = []
for name in sorted(imports):
    if name in stdlib or name in local_roots or name in available or name in platform_roots:
        continue
    # Built-in modules are not represented by distribution metadata.
    if name in sys.builtin_module_names:
        continue
    # ``stdlib_module_names`` is unavailable on older Python versions.  A
    # finder check covers those versions and extension modules without
    # importing arbitrary package code.
    try:
        if importlib.util.find_spec(name) is not None:
            continue
    except (ImportError, ModuleNotFoundError, AttributeError, ValueError):
        pass
    missing.append(name)
    for path in imports[name]:
        print("MISSING\t%s\t%s" % (name, path))

for name in sorted(imports):
    if name not in missing:
        print("OK\t%s\t%s" % (name, ",".join(imports[name])))

print("SUMMARY\tfiles=%d\timports=%d\tmissing=%d\tparse_errors=%d" % (
    sum(1 for d, _, fs in os.walk(root) for f in fs if f.endswith(".py")),
    len(imports), len(missing), len(parse_errors)))
raise SystemExit(2 if parse_errors else (1 if missing else 0))
PY
); then
    SCAN_STATUS=0
else
    SCAN_STATUS=$?
fi

printf '%s\n' "$SCAN_OUTPUT" | while IFS=$'\t' read -r kind field1 field2; do
    case "$kind" in
        MISSING) printf 'MISSING: %s (in %s)\n' "$field1" "$field2" ;;
        ERROR) printf 'ERROR: %s: %s\n' "$field1" "$field2" ;;
        SUMMARY) printf '%s\n' "$field1 $field2" ;;
    esac
done

# Belt and braces: re-derive the status from the output, but only when the
# scanner reported success -- a parse failure (2) must not be downgraded to 1.
if [ "$SCAN_STATUS" -eq 0 ] &&
    printf '%s\n' "$SCAN_OUTPUT" | grep -q '^MISSING[[:space:]]'; then
    SCAN_STATUS=1
fi

case "$SCAN_STATUS" in
    0) printf 'No missing third-party imports detected.\n' ;;
    1) printf 'Missing imports detected; prepare matching offline wheels before installation.\n' >&2 ;;
    *) printf 'Dependency scan could not complete.\n' >&2; exit 2 ;;
esac
exit "$SCAN_STATUS"
