"""
因子挖掘编排：Skill 系统提示 + 大模型生成 JSON → 本地校验/回测 → 报告。

不依赖 MCP 或远端解析服务。
"""

from __future__ import annotations

import json
import logging
from collections.abc import AsyncGenerator
from typing import Any

from quant_factor_mining.config import get_settings, quant_factor_root
from quant_factor_mining.factor_core.pipeline import (
    DEMO_EXPLANATION,
    DEMO_FACTOR_CODE,
    DEMO_RISK,
    parse_llm_json,
    run_local_pipeline,
)
from quant_factor_mining.factor_core.validate import validate_factor_code
from quant_factor_mining.llm_client import chat_once
from quant_factor_mining.workshop_paths import workshop_skill_dir

logger = logging.getLogger(__name__)

_FALLBACK_SYSTEM = """你是量化因子挖掘工程师。仅基于 OHLCV 设计因子。
输出严格 JSON：{"factor_code":"...","factor_explanation":"...","risk_reminder":"..."}
因子代码必须包含 df['factor'] = ...，仅使用 close/open/high/low/volume。"""


def _load_system_prompt() -> str:
    skill = workshop_skill_dir(quant_factor_root())
    if skill is not None:
        ref = skill / "references" / "system_prompt.txt"
        if ref.is_file():
            text = ref.read_text(encoding="utf-8").strip()
            if text:
                return text
        skill_md = skill / "SKILL.md"
        if skill_md.is_file():
            return skill_md.read_text(encoding="utf-8")
    return _FALLBACK_SYSTEM


def _format_report(data: dict[str, Any]) -> str:
    m = data.get("metrics") or {}
    lines = [
        "## 因子挖掘结果",
        "",
        "### 因子代码",
        "```python",
        (data.get("factor_code") or "").strip(),
        "```",
        "",
        "### 因子解释",
        (data.get("factor_explanation") or "").strip() or "（无）",
        "",
        "### 风险提示",
        (data.get("risk_reminder") or "").strip() or "（无）",
        "",
        "### 回测摘要（本地合成面板 · 截面多空）",
        "- 总收益: %.4f" % float(m.get("total_return") or 0),
        "- 夏普: %.4f" % float(m.get("sharpe") or 0),
        "- 最大回撤: %.4f" % float(m.get("max_drawdown") or 0),
        "",
        "> 以上回测基于本地合成数据，不构成投资建议。",
    ]
    return "\n".join(lines)


async def run_pipeline(
    query: str,
    conv_id: str,
    *,
    demo: bool = False,
    context: dict | None = None,
) -> AsyncGenerator[dict[str, Any], None]:
    """yield SSE 友好事件：step / final_answer_chunk / error / conversation_*。"""
    del conv_id  # 预留会话 id
    ctx = context or {}
    use_demo = bool(demo or ctx.get("demo"))
    settings = get_settings()
    if use_demo is False and settings.demo_mode:
        use_demo = True

    yield {"type": "conversation_start", "content": ""}
    yield {"type": "step", "content": "加载 Skill 系统提示"}

    system_prompt = _load_system_prompt()
    user_msg = (
        "用户需求：%s\n请严格按照 JSON 格式输出，且 factor_code 必须给 df 赋值 df['factor']。" % (query or "").strip()
    )

    if use_demo and not (settings.llm_api_base and settings.llm_model_name):
        yield {"type": "step", "content": "演示模式：使用内置动量因子（无 LLM）"}
        factor_code = DEMO_FACTOR_CODE
        explanation = DEMO_EXPLANATION
        risk = DEMO_RISK
    else:
        if not settings.llm_api_base or not settings.llm_model_name:
            yield {
                "type": "error",
                "content": "LLM 未配置，请设置 FACTOR_AGENT_API_URL / FACTOR_AGENT_MODEL_ID；"
                "或请求 demo=true 走本地演示因子",
            }
            yield {"type": "conversation_end", "content": ""}
            return

        yield {"type": "step", "content": "调用大模型生成因子 JSON"}
        raw, err = chat_once(
            [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_msg},
            ],
            temperature=0.2,
        )
        if err:
            yield {"type": "error", "content": "大模型调用失败：%s" % err}
            yield {"type": "conversation_end", "content": ""}
            return

        parsed = parse_llm_json(raw or "")
        if not parsed:
            yield {"type": "error", "content": "无法解析大模型返回的 JSON，请简化需求后重试"}
            yield {"type": "conversation_end", "content": ""}
            return

        factor_code = (parsed.get("factor_code") or "").strip()
        explanation = (parsed.get("factor_explanation") or "").strip()
        risk = (parsed.get("risk_reminder") or "").strip()

    yield {"type": "step", "content": "本地校验因子代码"}
    v_err = validate_factor_code(factor_code)
    if v_err:
        yield {"type": "error", "content": v_err}
        yield {"type": "conversation_end", "content": ""}
        return

    yield {"type": "step", "content": "本地合成面板回测"}
    result = run_local_pipeline(
        factor_code=factor_code,
        factor_explanation=explanation,
        risk_reminder=risk,
        prompt=query,
    )
    if result.get("code") != 200:
        yield {"type": "error", "content": result.get("message") or "回测失败"}
        yield {"type": "conversation_end", "content": ""}
        return

    report = _format_report(result.get("data") or {})
    yield {"type": "final_answer_chunk", "content": report}
    yield {"type": "final_answer_end", "content": report}
    yield {
        "type": "pipeline_result",
        "content": json.dumps(result.get("data") or {}, ensure_ascii=False),
    }
    yield {"type": "conversation_end", "content": ""}
