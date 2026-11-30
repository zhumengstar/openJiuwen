"""演示后端配置。"""

import os

from dotenv import load_dotenv

BACKEND_DIR = os.path.dirname(os.path.abspath(__file__))
DRYRUN_DIR = os.path.dirname(BACKEND_DIR)
# 工程根 = dryrun 的上一级（corporate-credit-demo/）
PROJECT_ROOT = os.path.dirname(DRYRUN_DIR)

# 优先 dryrun/.env，其次工程根 .env（用于覆盖 FLASK_* 等运行参数；
# 大模型配置由 agent/llm_env.py 从工程根 .env 读取）
for _env in (os.path.join(DRYRUN_DIR, ".env"), os.path.join(PROJECT_ROOT, ".env")):
    if os.path.isfile(_env):
        load_dotenv(_env)
        break

FLASK_HOST = os.environ.get("FLASK_HOST", "127.0.0.1")
FLASK_PORT = int(os.environ.get("FLASK_PORT", "5310"))
FLASK_DEBUG = os.environ.get("FLASK_DEBUG", "false").lower() in ("1", "true", "yes")
LOG_LEVEL = os.environ.get("LOG_LEVEL", "INFO")
