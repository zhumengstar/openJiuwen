"""
从项目根目录 ``.env`` 读取大模型配置。

  API_KEY / API_URL —— 两路调用共用；
  STANDARD_MODEL_ID —— 阶段一（model_type=standard，非流式优化建议 / 综合提示词）；
  REASONING_MODEL_ID —— 流式生成与四维评估（model_type=reasoning）。
"""

import os

from dotenv import load_dotenv

_AGENT_DIR = os.path.dirname(os.path.abspath(__file__))
_PROJECT_ROOT = os.path.dirname(_AGENT_DIR)

# 优先项目根 .env，其次 agent 目录 .env（兼容直接把配置放在 agent/ 内的情况）
for _env in (os.path.join(_PROJECT_ROOT, ".env"), os.path.join(_AGENT_DIR, ".env")):
    if os.path.isfile(_env):
        load_dotenv(_env)
        break


def project_root():
    return _PROJECT_ROOT


def agent_root():
    return _AGENT_DIR


def get_openai_config(model_type):
    """
    Args:
        model_type: ``standard``（非流式）或 ``reasoning``（流式推理）

    Returns:
        (api_key, api_url, model_name, model_desc)
    """
    api_key = os.getenv("API_KEY")
    api_url = os.getenv("API_URL")

    if model_type == "reasoning":
        model_name = os.getenv("REASONING_MODEL_ID")
        model_desc = "推理模型（流式）"
    else:
        model_name = os.getenv("STANDARD_MODEL_ID")
        model_desc = "标准模型（非流式）"

    return api_key, api_url, model_name, model_desc


def config_error_hint(model_type):
    if model_type == "reasoning":
        return "API_KEY、API_URL、REASONING_MODEL_ID"
    return "API_KEY、API_URL、STANDARD_MODEL_ID"