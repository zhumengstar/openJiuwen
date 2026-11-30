#!/bin/bash
# 一键启动（债券报价助手）
# 在项目根目录执行：./scripts/start.sh 或 ./start.sh
# 若报 "cannot execute: required file not found" 请执行: sed -i 's/\r$//' start.sh

set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
BACKEND="${ROOT}/backend"

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'
log_info()  { echo -e "${GREEN}[INFO]${NC} $*"; }
log_warn()  { echo -e "${YELLOW}[WARN]${NC} $*"; }
log_error() { echo -e "${RED}[ERROR]${NC} $*"; }

# shellcheck source=service_port_utils.sh
. "${SCRIPT_DIR}/service_port_utils.sh"

# 加载本目录 .env（端口/配置以本安装为准，勿误用其它路径上的同名 systemd）
if [ -f "${ROOT}/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  . "${ROOT}/.env"
  set +a
fi
PORT_BACKEND="${PORT_BACKEND:-8511}"
BOND_AGENT_HOST="${BOND_AGENT_HOST:-127.0.0.1}"
BOND_AGENT_PORT="${BOND_AGENT_PORT:-8090}"
START_AGENT="${START_AGENT:-1}"

PYTHON="${BACKEND}/venv/bin/python"
[ -x "$PYTHON" ] || PYTHON=$(command -v python3 2>/dev/null || command -v python 2>/dev/null)
[ -z "$PYTHON" ] && { log_error "未找到 python"; exit 127; }

echo ""
echo "=========================================="
echo "  一键启动（债券报价助手）"
echo "  ROOT=$ROOT  PORT=$PORT_BACKEND"
echo "=========================================="
echo ""

# 仅当 systemd 单元的 WorkingDirectory 指向本安装时才走 systemd
use_systemd=0
if [ "$(id -u)" -eq 0 ] && systemctl cat bond-assistant-backend &>/dev/null; then
  wd=$(systemctl show -p WorkingDirectory --value bond-assistant-backend 2>/dev/null || true)
  if [ "$wd" = "${BACKEND}" ] || [ "$wd" = "${ROOT}/backend" ]; then
    use_systemd=1
  fi
fi

if [ "$use_systemd" -eq 1 ]; then
  if systemctl is-active --quiet bond-assistant-backend 2>/dev/null; then
    log_info "bond-assistant-backend 已在运行中"
  else
    log_info "启动 bond-assistant-backend (systemd)..."
    systemctl start bond-assistant-backend
    sleep 2
    if ! systemctl is-active --quiet bond-assistant-backend 2>/dev/null; then
      log_error "bond-assistant-backend 启动失败"
      journalctl -u bond-assistant-backend -n 50 --no-pager 2>/dev/null || true
      exit 3
    fi
  fi
  systemctl status bond-assistant-backend --no-pager 2>/dev/null || true
  log_info "启动完成。"
  echo ""
  exit 0
fi

pids=$(port_pids "$PORT_BACKEND" | sort -u | tr '\n' ' ' | sed 's/[[:space:]]\+$//')
if [ -n "$pids" ]; then
  log_warn "端口 $PORT_BACKEND 已被占用，PID: $pids"
  log_info "服务可能已在运行中。如需重启请执行 ./scripts/restart.sh"
  exit 0
fi

export PYTHONPATH="${ROOT}${PYTHONPATH:+:$PYTHONPATH}"
mkdir -p "${ROOT}/log"

GUNICORN_BIN=""
[ -x "${BACKEND}/venv/bin/gunicorn" ] && GUNICORN_BIN="${BACKEND}/venv/bin/gunicorn"
[ -z "$GUNICORN_BIN" ] && GUNICORN_BIN=$(command -v gunicorn 2>/dev/null || true)

log_info "启动 Backend (port=$PORT_BACKEND)..."
(
  cd "$BACKEND" || exit 1
  if [ -n "$GUNICORN_BIN" ]; then
    exec "$GUNICORN_BIN" -c "${BACKEND}/gunicorn_config.py" "app:app"
  else
    exec "$PYTHON" app.py
  fi
) >> "${ROOT}/log/backend.log" 2>&1 &
BACKEND_PID=$!
sleep 2
if ! kill -0 "$BACKEND_PID" 2>/dev/null; then
  log_error "Backend 启动失败，请查看 log/backend.log"
  exit 2
fi
echo "$BACKEND_PID" > "${ROOT}/.backend.pid"
log_info "Backend 已启动 (PID=$BACKEND_PID)。"
log_info "健康检查: http://127.0.0.1:${PORT_BACKEND}/api/health"
log_info "登录页:   http://127.0.0.1:${PORT_BACKEND}/login.html"

if [ "$START_AGENT" = "1" ] || [ "$START_AGENT" = "true" ]; then
  AGENT_BIN=""
  [ -x "${BACKEND}/venv/bin/bond-agent-serve" ] && AGENT_BIN="${BACKEND}/venv/bin/bond-agent-serve"
  if [ -z "$AGENT_BIN" ]; then
    log_warn "未找到 bond-agent-serve，跳过 Agent（请先 ./scripts/bootstrap.sh）"
  else
    agent_pids=$(port_pids "$BOND_AGENT_PORT" | sort -u | tr '\n' ' ' | sed 's/[[:space:]]\+$//')
    if [ -n "$agent_pids" ]; then
      log_warn "Agent 端口 $BOND_AGENT_PORT 已被占用，PID: $agent_pids"
    else
      mkdir -p "${ROOT}/data" "${ROOT}/log"
      log_info "启动 Agent (host=$BOND_AGENT_HOST port=$BOND_AGENT_PORT)..."
      (
        cd "$ROOT" || exit 1
        exec "$AGENT_BIN" --host "$BOND_AGENT_HOST" --port "$BOND_AGENT_PORT"
      ) >> "${ROOT}/log/agent.log" 2>&1 &
      AGENT_PID=$!
      sleep 2
      if ! kill -0 "$AGENT_PID" 2>/dev/null; then
        log_error "Agent 启动失败，请查看 log/agent.log"
        exit 4
      fi
      echo "$AGENT_PID" > "${ROOT}/.agent.pid"
      log_info "Agent 已启动 (PID=$AGENT_PID)。"
    fi
  fi
fi

echo ""
log_info "启动完成。"
echo ""
