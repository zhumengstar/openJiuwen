"""
财报目录提取工具 - 配置
"""

import os

from dotenv import load_dotenv

# 加载 .env 文件（项目根目录）
BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
env_path = os.path.join(BASE_DIR, ".env")
if os.path.exists(env_path):
    load_dotenv(env_path)

# ---- 服务配置 ----
FLASK_PORT = int(os.environ.get("PORT", 5100))
FLASK_DEBUG = os.environ.get("FLASK_DEBUG", "false").lower() == "true"
MAX_CONTENT_LENGTH_MB = int(os.environ.get("MAX_CONTENT_LENGTH_MB", 50))

# ---- 模型配置 ----
# doc_indexer 模块直接读取这些环境变量
MODEL_API_KEY = os.environ.get("model_api_key", "")
MODEL_API_BASE = os.environ.get("model_api_base", "")
MODEL_NAME = os.environ.get("model_name", "")
