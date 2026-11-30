"""操作风险计量 Web 演示环境配置"""

import os

from dotenv import load_dotenv

load_dotenv()

# 服务（端口默认 5303，与 bank-ftp 的 5302 错开）
FLASK_PORT = int(os.getenv("FLASK_PORT", "5303"))
FLASK_DEBUG = os.getenv("FLASK_DEBUG", "false").lower() == "true"
FLASK_HOST = os.getenv("FLASK_HOST", "127.0.0.1")

# 输出（场景根目录的 output/）
OUTPUT_DIR = os.path.join(os.path.dirname(__file__), "..", "..", "output")
os.makedirs(OUTPUT_DIR, exist_ok=True)

# 模拟数据默认参数
DEFAULT_N_EVENTS = int(os.getenv("DEFAULT_N_EVENTS", "500"))
DEFAULT_N_UNITS = int(os.getenv("DEFAULT_N_UNITS", "12"))
DEFAULT_N_KRIS = int(os.getenv("DEFAULT_N_KRIS", "30"))
DEFAULT_N_SCENARIOS = int(os.getenv("DEFAULT_N_SCENARIOS", "20"))
DEFAULT_SEED = int(os.getenv("DEFAULT_SEED", "42"))

# 情景分析默认参数
DEFAULT_CONFIDENCE_LEVEL = float(os.getenv("DEFAULT_CONFIDENCE_LEVEL", "0.999"))
DEFAULT_N_SIMULATIONS = int(os.getenv("DEFAULT_N_SIMULATIONS", "100000"))

# 大模型智能分析（OpenAI 兼容；MAAS_* 优先，LLM_* 兜底）
MAAS_PROVIDER = os.getenv("MAAS_PROVIDER", "OpenAI")
MAAS_BASE_URL = os.getenv("MAAS_BASE_URL", os.getenv("LLM_API_BASE", "__YOUR_BASE_URL__"))
MAAS_API_KEY = os.getenv("MAAS_API_KEY", os.getenv("LLM_API_KEY", "__YOUR_API_KEY__"))
MAAS_MODEL = os.getenv("MAAS_MODEL", os.getenv("LLM_MODEL", "__YOUR_MODEL_DEPLOYMENT_ID__"))
LLM_ENABLED = os.getenv("LLM_ENABLED", "true").lower() != "false"
LLM_TEMPERATURE = float(os.getenv("LLM_TEMPERATURE", "0.3"))
LLM_TIMEOUT = int(os.getenv("LLM_TIMEOUT", "120"))
LLM_MAX_COMPLETION_LENGTH = int(os.getenv("LLM_MAX_COMPLETION_LENGTH", "3072"))

# 日志
LOG_LEVEL = os.getenv("LOG_LEVEL", "INFO")
