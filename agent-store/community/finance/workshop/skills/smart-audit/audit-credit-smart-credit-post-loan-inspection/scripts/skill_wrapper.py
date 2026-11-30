"""
贷后检查报告_流动资金贷款 Skill

输入贷后检查报告文本，提取多维度结构化字段。
"""

import logging
from pathlib import Path
from typing import Any

from skills_mcp_server.common.skill_utils import setup_skill_path
from skills_mcp_server.common.text_llm_client import (
    call_multi_prompt,
    merge_json_outputs,
)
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
    name="audit-credit-smart-credit-post-loan-inspection",
    description=("贷后检查报告-流动资金贷款 - 输入报告文本，按14段子提示词分别提取并合并为结构化JSON(attr0~attr102)"),
)
def run(
    input_text: str,
    llm_config: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """
    多段提示词并行调用，合并贷后检查报告结构化字段。

    把贷后检查报告原文喂给14段子提示词(期次/水费电费/风险预警/
    融资情况/工商变更/检查结论/担保/生产经营变化等)，各段单独调一次 LLM，
    合并所有 attr 字段为一个 JSON 返回。

    Args:
        input_text: 贷后检查报告原文（非结构化文本）
        llm_config: 文本 LLM 配置（可选）
    """
    cfg = _resolve_llm_config(llm_config)
    if not cfg.get("api_key"):
        return {"error": "未配置模型 api_key（请在 llm_config 或服务端 vl_config 中提供）"}

    prompt_md = PROMPT_PATH.read_text(encoding="utf-8")
    results = call_multi_prompt(prompt_md, input_text, cfg, max_workers=6)

    merged = merge_json_outputs(results)
    failed_sections = [r["section"] for r in results if not r.get("ok")]
    return {
        "success": True,
        "result": merged,
        "sections_total": len(results),
        "sections_ok": sum(1 for r in results if r.get("ok")),
        "sections_failed": failed_sections,
    }


if __name__ == "__main__":
    logging.info("audit-credit-smart-credit-post-loan-inspection skill 已就绪")
