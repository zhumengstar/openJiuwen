#!/bin/bash
# 债券报价助手 - 一键健康检查脚本
# 用法：./health_check.sh

set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

echo ""
echo "=========================================="
echo "  债券报价助手 - 健康检查"
echo "=========================================="
echo ""

# ==================== 1. 服务状态检查 ====================
echo -e "${BLUE}[1] 服务运行状态${NC}"
echo "----------------------------------------"

# systemd 服务状态
if systemctl cat bond-assistant-backend &>/dev/null; then
    if systemctl is-active --quiet bond-assistant-backend 2>/dev/null; then
        echo -e "  systemd 服务: ${GREEN}✓ 运行中${NC}"
    else
        echo -e "  systemd 服务: ${RED}✗ 未运行${NC}"
    fi
else
    echo -e "  systemd 服务: ${YELLOW}! 未安装${NC}"
fi

# Gunicorn 进程检查
GUNICORN_PIDS=$(pgrep -f "gunicorn.*app:app" 2>/dev/null || true)
if [ -n "$GUNICORN_PIDS" ]; then
    echo -e "  Gunicorn 进程: ${GREEN}✓ 运行中 (PID: $GUNICORN_PIDS)${NC}"
else
    echo -e "  Gunicorn 进程: ${RED}✗ 未运行${NC}"
fi

# Nginx 状态
if systemctl is-active --quiet nginx 2>/dev/null; then
    echo -e "  Nginx 服务: ${GREEN}✓ 运行中${NC}"
else
    echo -e "  Nginx 服务: ${RED}✗ 未运行${NC}"
fi

# MariaDB/MySQL 状态
if systemctl is-active --quiet mariadb 2>/dev/null; then
    echo -e "  MariaDB 服务: ${GREEN}✓ 运行中${NC}"
elif systemctl is-active --quiet mysql 2>/dev/null; then
    echo -e "  MySQL 服务: ${GREEN}✓ 运行中${NC}"
else
    echo -e "  数据库服务: ${RED}✗ 未运行${NC}"
fi

echo ""

# ==================== 2. 端口监听检查 ====================
echo -e "${BLUE}[2] 端口监听状态${NC}"
echo "----------------------------------------"

if [ -f "${ROOT}/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  . "${ROOT}/.env"
  set +a
fi
PORT_NGINX="${PORT_NGINX:-8510}"
PORT_BACKEND="${PORT_BACKEND:-8511}"
BOND_AGENT_PORT="${BOND_AGENT_PORT:-8090}"

check_port() {
    local port=$1
    local name=$2
    if netstat -tlnp 2>/dev/null | grep -q ":$port "; then
        echo -e "  端口 $port ($name): ${GREEN}✓ 已监听${NC}"
    elif ss -tlnp 2>/dev/null | grep -q ":$port "; then
        echo -e "  端口 $port ($name): ${GREEN}✓ 已监听${NC}"
    else
        echo -e "  端口 $port ($name): ${RED}✗ 未监听${NC}"
    fi
}

check_port "$PORT_NGINX" "Nginx对外"
check_port "$PORT_BACKEND" "Gunicorn后端"
check_port "$BOND_AGENT_PORT" "Agent"
check_port 3306 "MySQL/MariaDB"

echo ""

# ==================== 3. 数据库连接检查 ====================
echo -e "${BLUE}[3] 数据库连接状态${NC}"
echo "----------------------------------------"

# 从 .env 读取数据库信息
ENV_FILE="$ROOT/.env"
DB_USER=$(grep -E '^DB_USER=' "$ENV_FILE" 2>/dev/null | cut -d= -f2- | tr -d '\r' || true)
_DB_FROM_ENV=$(grep -E '^DB_NAME=' "$ENV_FILE" 2>/dev/null | cut -d= -f2- | tr -d '\r' || true)
DB_USER=${DB_USER:-}
: "${_DB_FROM_ENV:=__YOUR_DB_NAME__}"
printf -v DB_NAME '%s' "$_DB_FROM_ENV"

# 检查数据库是否存在
DB_EXISTS=$(mysql -u root -e "SHOW DATABASES LIKE '$DB_NAME';" 2>/dev/null | grep "$DB_NAME" || true)
if [ -n "$DB_EXISTS" ]; then
    echo -e "  数据库 $DB_NAME: ${GREEN}✓ 存在${NC}"

    # 检查表数量
    TABLE_COUNT=$(mysql -u root -N -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME';" 2>/dev/null || echo "0")
    if [ "$TABLE_COUNT" -gt 0 ]; then
        echo -e "  数据表数量: ${GREEN}✓ $TABLE_COUNT 张${NC}"
    else
        echo -e "  数据表数量: ${RED}✗ 0 张（未初始化）${NC}"
    fi

    # 检查用户权限
    GRANT_CHECK=$(mysql -u root -e "SHOW GRANTS FOR '$DB_USER'@'localhost';" 2>/dev/null | grep -i "ALL\|GRANT" || true)
    if [ -n "$GRANT_CHECK" ]; then
        echo -e "  用户权限 ($DB_USER@localhost): ${GREEN}✓ 已授权${NC}"
    else
        echo -e "  用户权限 ($DB_USER@localhost): ${RED}✗ 未授权${NC}"
    fi

    GRANT_CHECK_127=$(mysql -u root -e "SHOW GRANTS FOR '$DB_USER'@'127.0.0.1';" 2>/dev/null | grep -i "ALL\|GRANT" || true)
    if [ -n "$GRANT_CHECK_127" ]; then
        echo -e "  用户权限 ($DB_USER@127.0.0.1): ${GREEN}✓ 已授权${NC}"
    else
        echo -e "  用户权限 ($DB_USER@127.0.0.1): ${YELLOW}! 未授权（建议添加）${NC}"
    fi
else
    echo -e "  数据库 $DB_NAME: ${RED}✗ 不存在${NC}"
    echo -e "  ${YELLOW}建议执行: mysql -u root -p -e \"CREATE DATABASE $DB_NAME DEFAULT CHARSET utf8mb4;\"${NC}"
fi

echo ""

# ==================== 4. API 健康检查 ====================
echo -e "${BLUE}[4] API 健康检查${NC}"
echo "----------------------------------------"

# 本地 API 检查
API_RESPONSE=$(curl -s --connect-timeout 5 "http://127.0.0.1:${PORT_BACKEND}/api/health" 2>/dev/null || echo '{"status":"error"}')
if echo "$API_RESPONSE" | grep -q '"status":"healthy"'; then
    DB_STATUS=$(echo "$API_RESPONSE" | grep -o '"database":"[^"]*"' | sed 's/"database":"\([^"]*\)"/\1/')
    if [ "$DB_STATUS" = "connected" ]; then
        echo -e "  API 响应: ${GREEN}✓ healthy${NC}"
        echo -e "  数据库连接: ${GREEN}✓ connected${NC}"
    else
        echo -e "  API 响应: ${GREEN}✓ healthy${NC}"
        echo -e "  数据库连接: ${RED}✗ disconnected${NC}"
    fi
else
    echo -e "  API 响应: ${RED}✗ 无响应或异常${NC}"
fi

echo ""

# ==================== 5. 外部访问检查 ====================
echo -e "${BLUE}[5] 外部访问状态${NC}"
echo "----------------------------------------"

# 获取服务器公网IP
PUBLIC_IP=$(curl -s --connect-timeout 5 ifconfig.me 2>/dev/null || curl -s --connect-timeout 5 ip.sb 2>/dev/null || echo "unknown")

if [ "$PUBLIC_IP" != "unknown" ]; then
    echo -e "  服务器公网IP: ${GREEN}$PUBLIC_IP${NC}"
    
    # 从服务器自身测试外部访问
    EXT_RESPONSE=$(curl -s --connect-timeout 5 "http://$PUBLIC_IP:${PORT_NGINX}/" 2>/dev/null | head -c 100 || echo "")
    if [ -n "$EXT_RESPONSE" ]; then
        echo -e "  外部访问: ${GREEN}✓ 可访问${NC}"
        echo -e "  访问地址: http://$PUBLIC_IP:${PORT_NGINX}/"
    else
        echo -e "  外部访问: ${YELLOW}! 可能不可达${NC}"
        echo -e "  ${YELLOW}可能原因:${NC}"
        echo -e "    - 云服务器安全组未开放 ${PORT_NGINX} 端口"
        echo -e "    - 系统防火墙未开放 ${PORT_NGINX} 端口"
    fi
else
    echo -e "  服务器公网IP: ${YELLOW}! 无法获取${NC}"
fi

echo ""

# ==================== 6. 防火墙检查 ====================
echo -e "${BLUE}[6] 防火墙状态${NC}"
echo "----------------------------------------"

# firewall-cmd 检查
if command -v firewall-cmd &>/dev/null; then
    FW_STATUS=$(firewall-cmd --state 2>/dev/null || echo "unknown")
    if [ "$FW_STATUS" = "running" ]; then
        echo -e "  firewalld 状态: ${GREEN}运行中${NC}"
        FW_PORTS=$(firewall-cmd --list-ports 2>/dev/null || echo "")
        if echo "$FW_PORTS" | grep -q "${PORT_NGINX}"; then
            echo -e "  端口 ${PORT_NGINX}: ${GREEN}✓ 已开放${NC}"
        else
            echo -e "  端口 ${PORT_NGINX}: ${RED}✗ 未开放${NC}"
            echo -e "  ${YELLOW}建议执行: firewall-cmd --permanent --add-port=${PORT_NGINX}/tcp && firewall-cmd --reload${NC}"
        fi
    else
        echo -e "  firewalld 状态: ${YELLOW}未运行${NC}"
    fi
else
    echo -e "  firewalld: ${YELLOW}! 未安装${NC}"
fi

# iptables 粗检
if command -v iptables &>/dev/null; then
    IPT_RULES=$(iptables -L INPUT -n 2>/dev/null | grep -c "${PORT_NGINX}" || echo "0")
    if [ "$IPT_RULES" != "0" ]; then
        echo -e "  iptables ${PORT_NGINX}规则: ${GREEN}✓ 存在${NC}"
    else
        echo -e "  iptables ${PORT_NGINX}规则: ${YELLOW}! 不存在${NC}"
    fi
fi


# ==================== 7. 日志检查 ====================
echo -e "${BLUE}[7] 最近日志${NC}"
echo "----------------------------------------"

if [ -f "$ROOT/log/backend.log" ]; then
    echo -e "  后端日志最后5行:"
    tail -5 "$ROOT/log/backend.log" 2>/dev/null | sed 's/^/    /'
else
    echo -e "  后端日志: ${YELLOW}! 文件不存在${NC}"
fi

echo ""

# ==================== 总结 ====================
echo "=========================================="
echo -e "${BLUE}检查完成${NC}"
echo "=========================================="
echo ""
echo -e "访问地址: ${GREEN}http://$PUBLIC_IP:${PORT_NGINX}/${NC}"
echo ""
