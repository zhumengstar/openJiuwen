#!/bin/bash
# 股票组合风险评估与计量 - Linux/macOS 启动脚本

set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

echo "=========================================="
echo "  股票组合风险评估与计量 - 启动中..."
echo "=========================================="

# 检查 Python 版本（POSIX 兼容，避免 GNU grep -P 在 macOS 崩溃）
PYTHON_VERSION=$(python3 -c "import sys; print(f'{sys.version_info.major}.{sys.version_info.minor}')" 2>/dev/null || echo "未知")
echo "Python 版本: $PYTHON_VERSION"

# 创建虚拟环境（如果不存在）
if [ ! -d "venv" ]; then
    echo "创建虚拟环境..."
    python3 -m venv venv
fi

# 激活虚拟环境
source venv/bin/activate

# 安装依赖
echo "安装依赖..."
pip install -r requirements.txt -q

# 复制环境变量模板（如果 .env 不存在）
if [ ! -f ".env" ]; then
    cp .env.example .env
    echo "已创建 .env 文件，可根据需要修改配置"
fi

# 启动服务
echo ""
echo "启动 Flask 服务..."
echo "访问地址: http://localhost:5200"
echo "=========================================="
python backend/app.py
