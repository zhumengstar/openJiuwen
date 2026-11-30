#!/bin/bash
# 启动/停止两台 wealth-mcp 数据服务（Python 实现）。
# 用法：bash start-mcp.sh [start|stop|restart|status]（默认 start）
#
# wealth-mcp 真源在 workshop（workshop/mcp/wealth-mcp，场景侧 mcp/*.ref.yaml 仅引用
# 声明）；发布包优先用内嵌 mcp/wealth-mcp（make-release.sh 自 workshop 拷贝），
# 开发仓直接定位真源（也可用 WEALTHPILOT_MCP_DIR 显式指定）。
# 数据源默认 excel + 画像格式（<wealth-mcp>/data/wealth_profile.xlsx）；仓库不带
# 业务数据，首次运行先在 wealth-mcp 目录执行 python scripts/make_templates.py
# 生成空白模板并填入已脱敏数据（规范见 wealth-mcp/README.md「数据模板」）。
# 可用环境变量覆盖：WEALTH_DATA_SOURCE / WEALTH_EXCEL_PATH /
# CUSTOMER_MCP_PORT / PRODUCT_MCP_PORT。首次运行需先在 wealth-mcp 目录装依赖：
#   pip install -r requirements.txt -i https://pypi.tuna.tsinghua.edu.cn/simple
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# wealth-mcp 目录解析：发布包内嵌优先，开发仓回落 workshop 真源（WEALTHPILOT_MCP_DIR 可覆盖）
if [[ -n "${WEALTHPILOT_MCP_DIR:-}" ]]; then
  MCP_DIR="$WEALTHPILOT_MCP_DIR"
elif [[ -d "$ROOT/mcp/wealth-mcp" ]]; then
  MCP_DIR="$ROOT/mcp/wealth-mcp"
else
  MCP_DIR="$ROOT/../../../workshop/mcp/wealth-mcp"
fi
LOG_DIR="$ROOT/logs"
PID_FILE="$LOG_DIR/mcp.pids"
CMD="${1:-start}"

CUSTOMER_PORT="${CUSTOMER_MCP_PORT:-3101}"
PRODUCT_PORT="${PRODUCT_MCP_PORT:-3102}"

# MSYS $! 返回 msys pid；taskkill 需要 Windows pid（经 /proc/<pid>/winpid 映射，取不到则原样回退）
winpid() { cat "/proc/$1/winpid" 2>/dev/null || echo "$1"; }

stop() {
  if [[ -f "$PID_FILE" ]]; then
    # pid 文件每行一个 pid（start() 逐行写入；曾因同行双 pid 导致 read 拿到 "a b" 整串、taskkill 静默失败）
    while read -r pid; do
      [[ -n "$pid" ]] || continue
      wpid="$(winpid "$pid")"
      taskkill //F //PID "$wpid" >/dev/null 2>&1 || kill "$pid" >/dev/null 2>&1 || true
      echo "stopped pid=$pid (winpid=$wpid)"
    done < "$PID_FILE"
    rm -f "$PID_FILE"
  fi
  # 端口兜底恒执行：pid 文件缺失/失效/杀完仍残留监听时按端口清理（冒烟实证 pid 映射不可靠）
  for port in "$CUSTOMER_PORT" "$PRODUCT_PORT"; do
    pid="$(netstat -ano | grep ":$port " | grep -i listen | awk '{print $NF}' | head -1 || true)"
    if [[ -n "$pid" ]]; then
      taskkill //F //PID "$pid" >/dev/null 2>&1 || true
      echo "stopped port=$port pid=$pid"
    fi
  done
  sleep 2
}

start() {
  if [[ ! -d "$MCP_DIR" ]]; then
    echo "缺少 $MCP_DIR（应为发布包内嵌 mcp/wealth-mcp 或 workshop 真源 workshop/mcp/wealth-mcp）" >&2
    exit 1
  fi
  mkdir -p "$LOG_DIR"
  cd "$MCP_DIR"
  export WEALTH_DATA_SOURCE="${WEALTH_DATA_SOURCE:-excel}"
  export WEALTH_EXCEL_PATH="${WEALTH_EXCEL_PATH:-data/wealth_profile.xlsx}"
  export PYTHONIOENCODING=utf-8

  nohup python -m wealth_mcp.customer_server > "$LOG_DIR/mcp_customer.log" 2>&1 &
  CUSTOMER_PID=$!
  nohup python -m wealth_mcp.product_server > "$LOG_DIR/mcp_product.log" 2>&1 &
  PRODUCT_PID=$!
  # 逐行写入（stop 按行读取；见 stop() 内注释）
  echo "$CUSTOMER_PID" > "$PID_FILE"
  echo "$PRODUCT_PID" >> "$PID_FILE"
  echo "customer :$CUSTOMER_PORT pid=$CUSTOMER_PID (winpid=$(winpid "$CUSTOMER_PID"))"
  echo "product  :$PRODUCT_PORT pid=$PRODUCT_PID (winpid=$(winpid "$PRODUCT_PID"))"

  # 健康检查（最多等 ~20s）
  for port in "$CUSTOMER_PORT" "$PRODUCT_PORT"; do
    ok=""
    for _ in $(seq 1 10); do
      if curl -sf "http://127.0.0.1:$port/health" >/dev/null 2>&1; then ok=1; break; fi
      sleep 2
    done
    if [[ -z "$ok" ]]; then
      echo "健康检查失败：http://127.0.0.1:$port/health（日志见 $LOG_DIR/mcp_*.log）" >&2
      tail -n 20 "$LOG_DIR"/mcp_*.log >&2 || true
      exit 1
    fi
    curl -s "http://127.0.0.1:$port/health"; echo
  done
}

status() {
  for port in "$CUSTOMER_PORT" "$PRODUCT_PORT"; do
    pid="$(netstat -ano | grep ":$port " | grep -i listen | awk '{print $NF}' | head -1 || true)"
    if [[ -n "$pid" ]]; then
      echo "port=$port listening pid=$pid"
      curl -s "http://127.0.0.1:$port/health"; echo
    else
      echo "port=$port 未监听"
    fi
  done
}

case "$CMD" in
  start) start ;;
  stop) stop ;;
  restart) stop; start ;;
  status) status ;;
  *) echo "用法: $0 [start|stop|restart|status]" >&2; exit 1 ;;
esac
