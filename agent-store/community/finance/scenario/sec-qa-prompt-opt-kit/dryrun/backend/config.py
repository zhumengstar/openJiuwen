"""证券 QA 提示词优化 Web 演示环境配置"""

import os

from dotenv import load_dotenv

load_dotenv()

# 服务（端口默认 5304，与 bank-ftp 5302 / bank-oprisk 5303 错开）
FLASK_PORT = int(os.getenv("FLASK_PORT", "5304"))
FLASK_DEBUG = os.getenv("FLASK_DEBUG", "false").lower() == "true"
FLASK_HOST = os.getenv("FLASK_HOST", "127.0.0.1")
LOG_LEVEL = os.getenv("LOG_LEVEL", "INFO")

# 目录（工程根 / agent / dataset / output）
BACKEND_DIR = os.path.dirname(os.path.abspath(__file__))
DRYRUN_DIR = os.path.dirname(BACKEND_DIR)
PROJECT_ROOT = os.path.dirname(DRYRUN_DIR)
AGENT_DIR = os.path.join(PROJECT_ROOT, "agent")
DATASET_DIR = os.path.join(PROJECT_ROOT, "dataset")
EVAL_DIR = os.path.join(DATASET_DIR, "evulations")
OUTPUT_DIR = os.path.join(PROJECT_ROOT, "outputs")

DEFAULT_DATASET = os.path.join(DATASET_DIR, "bad_cases.csv")

os.makedirs(OUTPUT_DIR, exist_ok=True)

# 大模型并发（过大会触发限流）
BAD_CASE_COUNT = int(os.getenv("BAD_CASE_COUNT", "1"))