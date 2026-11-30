"""Synthesis configuration resolution (FEAT-002)."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

DEFAULT_TARGET_COUNT = 5
DEFAULT_STYLE_NAME = "plain"
DEFAULT_STYLE_DESCRIPTION = "使用简洁、直接的口语句式，不含敬语堆叠"
DEFAULT_MAX_QUERY_CHARS = 20


def build_default_synthesis_system_prompt(
    *,
    style_name: str,
    style_description: str,
    max_query_chars: int = DEFAULT_MAX_QUERY_CHARS,
) -> str:
    """Default Chinese system prompt when synthesis_config.prompt is omitted."""
    return (
        "你是手机银行 App 场景下的用户话术生成助手。"
        "请模拟用户在手机银行里向智能客服/搜索框说出的真实请求（query）。\n\n"
        "场景范围（须贴近手机银行业务，勿写成柜面/电话银行，也勿写成"
        "通用电商/外卖等）："
        "账户查询、转账汇款、银行卡/信用卡、理财存款、贷款还款、"
        "生活缴费、密码/登录安全、账单明细、网点预约等 App 内常见功能。\n\n"
        f"句式要求：名称「{style_name}」。描述：{style_description or '无额外描述'}。\n\n"
        "生成约束：\n"
        f"1. 每条 query 的中文字符数（按 Unicode 字符计）必须 ≤ {max_query_chars} 字，宁可短句，禁止超长；\n"
        "2. 每条只输出一句用户侧口语，符合中文表达习惯；\n"
        "3. 语义必须紧扣给定意图名称与意图描述，不要跑题或混入其他意图；\n"
        "4. 不要输出编号、引号、解释、标签或 JSON，只输出 query 文本本身；\n"
        "5. 各条之间表达尽量有差异，避免简单改词重复；\n"
        "6. 不要生成业务办理结果、系统提示或客服回复，只生成用户原话；\n"
        "7. 可自然使用手机银行口语（如余额、转账、卡号尾号、还款、缴费等），勿编造具体真实证件号/完整卡号。\n"
    )


@dataclass
class ResolvedSynthesisConfig:
    default_target_count: int = DEFAULT_TARGET_COUNT
    per_intent_targets: dict[str, int] = field(default_factory=dict)
    style_name: str = DEFAULT_STYLE_NAME
    style_description: str = DEFAULT_STYLE_DESCRIPTION
    prompt: str | None = None
    generator_kind: str = "llm"  # llm | mock | shortfall
    max_query_chars: int = DEFAULT_MAX_QUERY_CHARS

    def target_for(self, intent_name: str) -> int:
        return int(self.per_intent_targets.get(intent_name, self.default_target_count))


def resolve_synthesis_config(raw: dict[str, Any] | None) -> ResolvedSynthesisConfig:
    raw = raw or {}
    default_target = int(raw.get("default_target_count", raw.get("target_count", DEFAULT_TARGET_COUNT)))
    per_intent: dict[str, int] = {}
    overrides = raw.get("per_intent_targets") or raw.get("intent_targets") or {}
    if isinstance(overrides, dict):
        for name, value in overrides.items():
            per_intent[str(name)] = int(value)

    style = raw.get("style") or {}
    if isinstance(style, str):
        style_name = style
        style_description = DEFAULT_STYLE_DESCRIPTION if style_name == DEFAULT_STYLE_NAME else ""
    else:
        style_name = str(style.get("name", DEFAULT_STYLE_NAME))
        style_description = str(
            style.get("description", DEFAULT_STYLE_DESCRIPTION)
            if style_name == DEFAULT_STYLE_NAME
            else style.get("description", "")
        )
        if style_name == DEFAULT_STYLE_NAME and not style.get("description"):
            style_description = DEFAULT_STYLE_DESCRIPTION

    generator_kind = str(raw.get("generator", "llm")).lower()
    if generator_kind not in {"llm", "mock", "shortfall"}:
        generator_kind = "llm"

    prompt = raw.get("prompt")
    if prompt is not None:
        prompt = str(prompt)

    max_query_chars = int(raw.get("max_query_chars", raw.get("max_query_length", DEFAULT_MAX_QUERY_CHARS)))
    if max_query_chars < 1:
        max_query_chars = DEFAULT_MAX_QUERY_CHARS

    return ResolvedSynthesisConfig(
        default_target_count=default_target,
        per_intent_targets=per_intent,
        style_name=style_name,
        style_description=style_description,
        prompt=prompt,
        generator_kind=generator_kind,
        max_query_chars=max_query_chars,
    )
