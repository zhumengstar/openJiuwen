"""Remote LLM client for synthesis (via openjiuwen-core bridge)."""

from __future__ import annotations

import logging
from typing import Any

from data_factory.core_bridge import chat_completions
from data_factory.envconfig import env_str, resolve_base_url

logger = logging.getLogger(__name__)

DEFAULT_MODEL = "__YOUR_MODEL_ID__"
DEFAULT_TIMEOUT = 60
DEFAULT_RESPONSE_LIMIT = 2048


class OpenAISynthesisClient:
    """Chat completion client for sample synthesis (openjiuwen-core preferred)."""

    def __init__(self, synthesis_llm: dict[str, Any] | None = None) -> None:
        cfg = synthesis_llm or {}
        self.api_key = str(cfg.get("api_key", "")).strip()
        self.base_url = resolve_base_url(cfg.get("base_url"), "DF_SYNTHESIS_BASE_URL")
        self.model = str(cfg.get("model") or env_str("DF_SYNTHESIS_MODEL", DEFAULT_MODEL))
        self.timeout = int(cfg.get("timeout", DEFAULT_TIMEOUT))
        self.max_tokens = int(cfg.get("max_tokens", DEFAULT_RESPONSE_LIMIT))
        self.temperature = float(cfg.get("temperature", 0.8))

    def complete(self, *, system: str, user: str, n: int) -> list[str]:
        logger.debug("synthesis LLM call: model=%s n=%d", self.model, n)
        return chat_completions(
            api_key=self.api_key,
            base_url=self.base_url,
            model=self.model,
            messages=[
                {"role": "system", "content": system},
                {"role": "user", "content": user},
            ],
            temperature=self.temperature,
            max_tokens=self.max_tokens,
            n=n,
            timeout=self.timeout,
        )
