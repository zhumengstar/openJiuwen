"""
报表批量解析 Skill - 企业财务分析概述生成

把 references/prompt.md 作为提示词，运行时把四板块分析内容+财报数据作为 input_text
拼入，调用文本 LLM 生成 300-400 字财务分析概述。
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
    """未传 llm_config 时用服务端 vl_config（合并环境变量优先级）"""
    if llm_config is not None:
        return llm_config
    resolved = get_config_loader().resolve_vl_config()
    if resolved is None:
        return {}
    if isinstance(resolved, VLConfig):
        return resolved.model_dump()
    return dict(resolved)


@skill(
    name="audit-credit-smart-credit-report-batch-parsing",
    description=("企业财务分析概述生成 - 输入四板块分析内容及财报数据，撰写 300-400 字专业财务分析概述"),
)
def run(
    input_text: str,
    llm_config: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """
    生成 300-400 字企业财务分析概述。

    Args:
        input_text: 四板块（盈利/偿债/运营/发展）分析内容 + 企业财报数据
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
    logging.info("audit-credit-smart-credit-report-batch-parsing skill 已就绪")
