"""risk-llm-coach Web 演示环境配置（FastAPI 后端与前端共用）"""

import os

from dotenv import load_dotenv

load_dotenv()

# FastAPI 后端服务（默认 5306，与 liqrisk 5304 / mktrisk 5305 错开）
API_HOST = os.getenv("API_HOST", "127.0.0.1")
API_PORT = int(os.getenv("API_PORT", "5306"))

# 前端页面静态目录
FRONTEND_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "frontend")

# 引擎运行产物根（工程 output/artifacts，executor 结果与图表写入）
OUTPUT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "output"))
ARTIFACTS_DIR = os.path.join(OUTPUT_DIR, "artifacts")
os.makedirs(ARTIFACTS_DIR, exist_ok=True)

# 教练 Agent 目录（编排逻辑）
AGENT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "agent"))

# 日志
LOG_LEVEL = os.getenv("LOG_LEVEL", "INFO")
