"""Remote LLM client for inspection (OpenAI-compatible API)."""

from __future__ import annotations

import json
import logging
from typing import Any

from data_factory.core_bridge import chat_completions
from data_factory.envconfig import env_str, resolve_base_url

logger = logging.getLogger(__name__)

DEFAULT_MODEL = "__YOUR_MODEL_ID__"
DEFAULT_TIMEOUT = 60
DEFAULT_RESPONSE_LIMIT = 1024


class LlmInspectionClient:
    """OpenAI-compatible client that checks query/intentlist match and completeness."""

    def __init__(self, inspection_llm: dict[str, Any] | None = None) -> None:
        cfg = inspection_llm or {}
        self.api_key = str(cfg.get("api_key", "")).strip()
        self.base_url = resolve_base_url(cfg.get("base_url"), "DF_INSPECTION_BASE_URL")
        self.model = str(cfg.get("model") or env_str("DF_INSPECTION_MODEL", DEFAULT_MODEL))
        self.timeout = int(cfg.get("timeout", DEFAULT_TIMEOUT))
        self.max_tokens = int(cfg.get("max_tokens", DEFAULT_RESPONSE_LIMIT))
        self.temperature = float(cfg.get("temperature", 0.0))

    def inspect(
        self,
        *,
        query: str,
        intentlist: list[str],
        catalog: list[dict[str, str]],
        completeness_description: str,
        prompt: str | None,
        llm: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Return {'passed': bool, 'reason': str | None}."""
        system = prompt or _build_default_inspection_prompt(
            catalog=catalog,
            completeness_description=completeness_description,
        )
        user = f"query: {query}\nintentlist: {json.dumps(intentlist, ensure_ascii=False)}\n请判定该 query 是否合格。"
        logger.debug("inspection LLM call: model=%s query=%s", self.model, query[:50])
        texts = chat_completions(
            api_key=self.api_key,
            base_url=self.base_url,
            model=self.model,
            messages=[
                {"role": "system", "content": system},
                {"role": "user", "content": user},
            ],
            temperature=self.temperature,
            max_tokens=self.max_tokens,
            n=1,
            timeout=self.timeout,
        )
        content = texts[0] if texts else ""
        return _parse_inspection_response(content)


def _build_default_inspection_prompt(
    *,
    catalog: list[dict[str, str]],
    completeness_description: str,
) -> str:
    catalog_text = "\n".join(f"- {i['intent_name']}: {i['intent_description']}" for i in catalog)
    return (
        "你是数据质检助手。请判定一条用户 query 是否合格。\n\n"
        f"可用意图清单：\n{catalog_text}\n\n"
        f"完整性判定说明：{completeness_description}\n\n"
        "判定维度：\n"
        "1. query 与 intentlist 中的意图是否匹配；\n"
        "2. query 表达是否完整。\n\n"
        '请以 JSON 输出：{"passed": true/false, "reason": "原因类别"}。\n'
        "reason 取值：合格时为空字符串；不合格时为 "
        "model_intent_mismatch（意图不匹配）或 model_incomplete（表达不完整）。\n"
    )


def _parse_inspection_response(content: str) -> dict[str, Any]:
    text = content.strip()
    # try direct JSON parse
    try:
        obj = json.loads(text)
        if isinstance(obj, dict):
            passed = bool(obj.get("passed"))
            reason = obj.get("reason") or ""
            return {"passed": passed, "reason": None if passed else str(reason)}
    except json.JSONDecodeError:
        pass
    # try extracting JSON from text
    start = text.find("{")
    end = text.rfind("}")
    has_opening_brace = start != -1
    has_closing_brace = end != -1
    has_ordered_braces = end > start
    if all((has_opening_brace, has_closing_brace, has_ordered_braces)):
        try:
            obj = json.loads(text[start: end + 1])
            if isinstance(obj, dict):
                passed = bool(obj.get("passed"))
                reason = obj.get("reason") or ""
                return {"passed": passed, "reason": None if passed else str(reason)}
        except json.JSONDecodeError:
            pass
    # fallback: treat as mismatch
    return {"passed": False, "reason": "model_intent_mismatch"}
