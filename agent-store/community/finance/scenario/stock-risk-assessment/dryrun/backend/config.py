"""
应用配置模块
从环境变量加载配置，提供默认值。
"""

import os
from pathlib import Path

from dotenv import load_dotenv

# 加载 .env 文件
_env_path = Path(__file__).parent.parent / ".env"
if _env_path.exists():
    load_dotenv(_env_path)
else:
    load_dotenv()  # 尝试从工作目录加载

# ---------- 服务配置 ----------
FLASK_PORT = int(os.getenv("FLASK_PORT", "5200"))
FLASK_DEBUG = os.getenv("FLASK_DEBUG", "false").lower() == "true"
FLASK_HOST = os.getenv("FLASK_HOST", "127.0.0.1")

# ---------- 缓存配置 ----------
CACHE_DIR = Path(__file__).parent.parent / "cache"
CACHE_DIR.mkdir(exist_ok=True)
ENABLE_CACHE = os.getenv("ENABLE_CACHE", "true").lower() == "true"
CACHE_TTL_HOURS = int(os.getenv("CACHE_TTL_HOURS", "24"))

# ---------- 数据源配置 ----------
DEFAULT_DATA_SOURCE = os.getenv("DEFAULT_DATA_SOURCE", "akshare")
DEFAULT_BENCHMARK = os.getenv("DEFAULT_BENCHMARK", "DEMO000.SH")

# ---------- CAPM 参数 ----------
DEFAULT_WINDOW = int(os.getenv("DEFAULT_WINDOW", "60"))
USE_ROBUST_REGRESSION = os.getenv("USE_ROBUST_REGRESSION", "true").lower() == "true"

# ---------- 报告配置 ----------
EXCEL_EXPORT_ENABLED = os.getenv("EXCEL_EXPORT_ENABLED", "true").lower() == "true"

# ---------- 大模型智能分析（OpenAI 兼容接口） ----------
# 优先读取 MAAS_*，LLM_* 作为兜底
LLM_ENABLED = os.getenv("LLM_ENABLED", "true").lower() != "false"
LLM_PROVIDER = os.getenv("MAAS_PROVIDER", "OpenAI")
LLM_API_BASE = os.getenv("MAAS_BASE_URL", os.getenv("LLM_API_BASE", "__YOUR_BASE_URL__"))
LLM_API_KEY = os.getenv("MAAS_API_KEY", os.getenv("LLM_API_KEY", "__YOUR_API_KEY__"))
LLM_MODEL = os.getenv("MAAS_MODEL", os.getenv("LLM_MODEL", "__YOUR_MODEL_DEPLOYMENT_ID__"))
LLM_TEMPERATURE = float(os.getenv("LLM_TEMPERATURE", "0.3"))
LLM_TIMEOUT = int(os.getenv("LLM_TIMEOUT", "120"))
LLM_MAX_COMPLETION_LENGTH = int(os.getenv("LLM_MAX_COMPLETION_LENGTH", "3072"))

# ---------- 日志 ----------
LOG_LEVEL = os.getenv("LOG_LEVEL", "INFO")
