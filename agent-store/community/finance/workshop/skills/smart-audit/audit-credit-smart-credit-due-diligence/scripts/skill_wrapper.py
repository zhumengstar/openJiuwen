"""
尽调报告 Skill

输入客户/授信资料，按尽调报告模板（~50节）生成报告。模板较大，max_tokens 需调大。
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
    name="audit-credit-smart-credit-due-diligence",
    description=("尽调报告生成 - 输入客户/授信资料，按~45段模板分节并行生成并合并为尽调报告(段较多，耗时较长)"),
)
def run(
    input_text: str,
    llm_config: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """
    多段提示词并行调用，合并生成完整尽调报告。

    尽调模板含 ~45 段(股东支持/财务风险/行业风险/抵质押物/授信情况等)，
    每段单独调一次 LLM 生成对应章节，合并为完整尽调报告。

    Args:
        input_text: 客户/授信资料文本
        llm_config: 文本 LLM 配置（可选）
    """
    cfg = _resolve_llm_config(llm_config)
    if not cfg.get("api_key"):
        return {"error": "未配置模型 api_key（请在 llm_config 或服务端 vl_config 中提供）"}

    if not cfg.get("max_tokens"):
        cfg["max_tokens"] = 8192

    prompt_md = PROMPT_PATH.read_text(encoding="utf-8")
    # 段较多，并发降到 5 防 MiniMax 限流
    results = call_multi_prompt(prompt_md, input_text, cfg, max_workers=5)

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
    logging.info("audit-credit-smart-credit-due-diligence skill 已就绪")
