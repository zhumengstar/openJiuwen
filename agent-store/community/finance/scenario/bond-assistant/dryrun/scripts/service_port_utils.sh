# -*- shell-script -*-
# 供 restart_backend.sh / restart_all.sh / stop_all.sh 等脚本 source
# 用法：在定义 ROOT 后执行: . "${ROOT}/service_port_utils.sh"

# 列出占用某 TCP 端口的 PID（lsof 优先，其次 fuser）
port_pids() {
  local port="$1"
  if command -v lsof &>/dev/null; then
    lsof -i ":$port" -t 2>/dev/null || true
    return 0
  fi
  if command -v fuser &>/dev/null; then
    fuser "$port/tcp" 2>/dev/null | tr ' ' '\n' | grep -oE '[0-9]+' || true
    return 0
  fi
  return 0
}

# 清理端口占用：TERM 后若仍占用则 KILL
clear_port() {
  local port="$1"
  local pids
  pids="$(port_pids "$port" | sort -u | tr '\n' ' ' | sed 's/[[:space:]]\+$//')"
  [ -z "$pids" ] && return 0
  echo "[WARN] 检测到端口 $port 已被占用，尝试清理进程: $pids" >&2
  echo "$pids" | xargs -r kill -TERM 2>/dev/null || true
  sleep 1
  pids="$(port_pids "$port" | sort -u | tr '\n' ' ' | sed 's/[[:space:]]\+$//')"
  [ -z "$pids" ] && return 0
  echo "[WARN] 端口 $port 仍被占用，强制结束: $pids" >&2
  echo "$pids" | xargs -r kill -9 2>/dev/null || true
  sleep 1
}

# systemd 单元须 active，否则打印日志并返回非 0
require_systemd_active() {
  local unit="$1"
  local lines="${2:-80}"
  sleep 1
  if systemctl is-active --quiet "$unit" 2>/dev/null; then
    return 0
  fi
  echo "[WARN] $unit 未处于 active，最近日志：" >&2
  journalctl -u "$unit" -n "$lines" --no-pager 2>/dev/null || true
  return 1
}
