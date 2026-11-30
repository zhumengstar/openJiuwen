#!/usr/bin/env bash

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROFILE="core"
INSTALL_GLOBAL=0
STRICT_OPTIONAL=0

usage() {
    cat <<'EOF'
用法：bash deploy/install.sh [选项]

  --profile core               选择部署范围，当前仅支持core
  --install-global-opsctl     可选创建/usr/local/bin/opsctl链接
  --strict-optional            全局链接失败时返回非零
  --preflight-only             只执行预检
  --help                       查看帮助
EOF
}

PREFLIGHT_ONLY=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --profile) shift; [ "$#" -gt 0 ] || { usage >&2; exit 30; }; PROFILE="$1" ;;
        --install-global-opsctl) INSTALL_GLOBAL=1 ;;
        --strict-optional) STRICT_OPTIONAL=1 ;;
        --preflight-only) PREFLIGHT_ONLY=1 ;;
        --help|-h) usage; exit 0 ;;
        *) usage >&2; exit 30 ;;
    esac
    shift
done
case "$PROFILE" in core) ;; *) printf '无效部署档位：%s\n' "$PROFILE" >&2; exit 30 ;; esac

OPSCTL_SESSION_ID="${OPSCTL_SESSION_ID:-$(date -u +%Y%m%dT%H%M%SZ)-install-$$}"
export OPSCTL_SESSION_ID

OPSCTL="${SCRIPT_DIR}/opsctl"
[ -x "$OPSCTL" ] || chmod +x "$OPSCTL" "${SCRIPT_DIR}/opsctl-lib/"*.sh
# install.sh always installs the extracted release in place. This prevents an
# unrelated /opt/onto-agent directory from turning a fresh install into an
# accidental upgrade dispatch.
ONTO_AGENT_INSTALL_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
export ONTO_AGENT_INSTALL_DIR

ensure_env_file() {
    local env_file="${SCRIPT_DIR}/../backend/.env"
    local example_file="${SCRIPT_DIR}/../backend/.env.example"
    if [ ! -f "$env_file" ]; then
        [ -f "$example_file" ] || {
            printf '[install][ERROR] 缺少认证配置模板：%s\n' "$example_file" >&2
            exit 20
        }
        cp "$example_file" "$env_file"
    fi
    chmod 600 "$env_file"
}

persist_port_settings() {
    local env_file="${SCRIPT_DIR}/../backend/.env" key value temp_file
    [ -f "$env_file" ] || return 0
    for key in BACKEND_PORT FRONTEND_PORT FRONTEND_HTTPS_PORT MCP_SERVER_PORT; do
        value="${!key:-}"
        [ -n "$value" ] || continue
        temp_file="$(mktemp "${env_file}.tmp.XXXXXX")"
        awk -v key="$key" -v value="$value" '
            BEGIN { updated = 0 }
            $0 ~ "^[[:space:]]*" key "[[:space:]]*=" {
                if (!updated) { print key "=" value; updated = 1 }
                next
            }
            { print }
            END { if (!updated) print key "=" value }
        ' "$env_file" > "$temp_file"
        mv "$temp_file" "$env_file"
    done
}

ensure_env_file
persist_port_settings

INSTALL_HAD_WARNING=0
run_opsctl_allow_warn() {
    local rc
    set +e
    "$OPSCTL" "$@"
    rc=$?
    set -e
    case "$rc" in
        0) return 0 ;;
        10)
            printf '[install][WARN] opsctl操作完成，但存在需要关注的警告\n' >&2
            INSTALL_HAD_WARNING=1
            return 0
            ;;
        *) return "$rc" ;;
    esac
}

MANIFEST="${SCRIPT_DIR}/release-manifest.json"
[ -f "$MANIFEST" ] || MANIFEST="${SCRIPT_DIR}/manifest.json"
if [ "$PREFLIGHT_ONLY" -eq 1 ]; then
    run_opsctl_allow_warn preflight --manifest "$MANIFEST" --profile "$PROFILE"
    printf '[install][PASS] 预检完成：profile=%s，报告：%s/.onto-runtime/opsctl/reports/%s/01-preflight\n' \
        "$PROFILE" "$(cd "${SCRIPT_DIR}/.." && pwd)" "$OPSCTL_SESSION_ID"
    exit 0
fi
run_opsctl_allow_warn install

if [ "$INSTALL_GLOBAL" -eq 1 ]; then
    target="/usr/local/bin/opsctl"
    if [ "$(id -u)" -ne 0 ]; then
        if command -v sudo >/dev/null 2>&1; then
            sudo ln -sfn "${OPSCTL}" "$target"
        else
            printf '[install][WARN] 无root或sudo权限，未创建%s\n' "$target" >&2
            [ "$STRICT_OPTIONAL" -eq 1 ] && exit 10 || exit 0
        fi
    else
        if [ -e "$target" ] && [ ! -L "$target" ]; then
            printf '[install][WARN] %s已存在且不是本工具链接，拒绝覆盖\n' "$target" >&2
            [ "$STRICT_OPTIONAL" -eq 1 ] && exit 10 || exit 0
        fi
        ln -sfn "${OPSCTL}" "$target"
    fi
fi

if [ "$INSTALL_HAD_WARNING" -eq 1 ]; then
    printf '[install][WARN] 安装及验收完成，存在需要关注的警告：profile=%s，报告：%s/.onto-runtime/opsctl/reports/%s\n' \
        "$PROFILE" "$(cd "${SCRIPT_DIR}/.." && pwd)" "$OPSCTL_SESSION_ID"
else
    printf '[install][PASS] 安装及验收成功：profile=%s，报告：%s/.onto-runtime/opsctl/reports/%s\n' \
        "$PROFILE" "$(cd "${SCRIPT_DIR}/.." && pwd)" "$OPSCTL_SESSION_ID"
fi
