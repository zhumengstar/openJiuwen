#!/usr/bin/env bash
# 启动证券 QA 提示词优化 Web 演示（macOS / Linux）
set -e
cd "$(dirname "$0")"
echo "启动 sec-qa-prompt-opt-kit Web 演示..."
python backend/app.py