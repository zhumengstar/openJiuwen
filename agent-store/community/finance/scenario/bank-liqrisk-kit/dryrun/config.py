"""流动性风险计量 Web 演示环境配置（FastAPI 后端与 Streamlit 看板共用）"""

import os

from dotenv import load_dotenv

load_dotenv()

# FastAPI 后端服务
API_HOST = os.getenv("API_HOST", "127.0.0.1")
API_PORT = int(os.getenv("API_PORT", "5304"))

# Streamlit 看板
DASHBOARD_PORT = int(os.getenv("DASHBOARD_PORT", "8501"))

# 看板调用后端的地址（缺省按 API_HOST / API_PORT 推导）
# 本地教学演示默认走明文 http；对外部署请显式配置 API_BASE_URL（https 网关）
_API_SCHEME = os.getenv("API_SCHEME", "http")
API_BASE_URL = os.getenv("API_BASE_URL", f"{_API_SCHEME}://{API_HOST}:{API_PORT}")

# 输出目录（场景根目录的 output/）
OUTPUT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "output"))
os.makedirs(OUTPUT_DIR, exist_ok=True)

# 模拟数据默认参数
DEFAULT_N_ASSETS = int(os.getenv("DEFAULT_N_ASSETS", "150"))
DEFAULT_N_LIABS = int(os.getenv("DEFAULT_N_LIABS", "120"))
DEFAULT_N_OB = int(os.getenv("DEFAULT_N_OB", "30"))
DEFAULT_SEED = int(os.getenv("DEFAULT_SEED", "42"))
DEFAULT_ASSET_SCALE = float(os.getenv("DEFAULT_ASSET_SCALE", "5.0e10"))

# 日志
LOG_LEVEL = os.getenv("LOG_LEVEL", "INFO")
