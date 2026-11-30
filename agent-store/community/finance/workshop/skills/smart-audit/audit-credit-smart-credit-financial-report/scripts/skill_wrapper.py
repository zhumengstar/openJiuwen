"""
财报审核-财报数据单表审核 Skill

输入资产负债表数据(JSON)，按四维度校验并输出结构化审核报告。
"""

import logging
from pathlib import Path
from typing import Any

from skills_mcp_server.common.skill_utils import setup_skill_path
from skills_mcp_server.common.text_llm_client import build_prompt, call_text_llm
from skills_mcp_server.core.config import VLConfig, get_config_loader
from skills_mcp_server.core.decorator import skill

SKILL_DIR = Path(__file__).parent.parent
setup_skill_path(SKILL_DIR)
PROMPT_PATH = SKILL_DIR / "references" / "prompt.md"


def _resolve_llm_config(llm_config: dict | None = None) -> dict:
    if llm_config is not None:
        return llm_config
    resolved = get_config_loader().resolve_vl_config()
    if resolved is None:
        return {}
    if isinstance(resolved, VLConfig):
        return resolved.model_dump()
    return dict(resolved)


@skill(
    name="audit-credit-smart-credit-financial-report",
    description=("财报数据单表审核 - 输入资产负债表数据(JSON)，按四维度校验并输出结构化审核报告"),
)
def run(
    input_text: str,
    llm_config: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """
    执行财报数据单表审核，返回结构化审核报告。

    Args:
        input_text: 资产负债表数据（JSON 文本）
        llm_config: 文本 LLM 配置（可选）
    """
    cfg = _resolve_llm_config(llm_config)
    if not cfg.get("api_key"):
        return {"error": "未配置模型 api_key（请在 llm_config 或服务端 vl_config 中提供）"}

    prompt_md = PROMPT_PATH.read_text(encoding="utf-8")
    final_prompt = build_prompt(prompt_md, input_text)

    try:
        result = call_text_llm(final_prompt, cfg)
        return {"success": True, "result": result}
    except Exception as e:
        return {"success": False, "error": str(e)}


if __name__ == "__main__":
    logging.info("audit-credit-smart-credit-financial-report skill 已就绪")
