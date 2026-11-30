#!/bin/bash
# 一键停止（债券报价助手）
# 在项目根目录执行：./scripts/stop.sh 或 ./stop.sh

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

if [ -f "${ROOT}/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  . "${ROOT}/.env"
  set +a
fi
PORT_BACKEND="${PORT_BACKEND:-8511}"
BOND_AGENT_PORT="${BOND_AGENT_PORT:-8090}"

echo ""
echo "=========================================="
echo "  一键停止（债券报价助手）"
echo "  ROOT=$ROOT  PORT=$PORT_BACKEND"
echo "=========================================="
echo ""

# 仅停止「本安装」对应的 systemd
if [ "$(id -u)" -eq 0 ] && systemctl cat bond-assistant-backend &>/dev/null; then
  wd=$(systemctl show -p WorkingDirectory --value bond-assistant-backend 2>/dev/null || true)
  if [ "$wd" = "${BACKEND}" ] || [ "$wd" = "${ROOT}/backend" ]; then
    if systemctl is-active --quiet bond-assistant-backend 2>/dev/null; then
      log_info "停止 systemd 服务: bond-assistant-backend"
      systemctl stop bond-assistant-backend 2>/dev/null || true
      sleep 1
    fi
  fi
fi

# 只清理本实例端口，不按全局 gunicorn 模式杀进程
clear_port "$PORT_BACKEND"

# 停止本安装 Agent
clear_port "$BOND_AGENT_PORT"
agent_pidfile="${ROOT}/.agent.pid"
if [ -f "$agent_pidfile" ]; then
  pid=$(head -n1 "$agent_pidfile" 2>/dev/null || true)
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    log_info "停止 Agent PID $pid"
    kill -TERM "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
  fi
  rm -f "$agent_pidfile"
fi

pidfile="${ROOT}/.backend.pid"
if [ -f "$pidfile" ]; then
  pid=$(head -n1 "$pidfile" 2>/dev/null || true)
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    log_info "停止 PID $pid"
    kill -TERM "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
  fi
  rm -f "$pidfile"
fi

echo ""
log_info "停止完成。"
echo ""
