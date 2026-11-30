"""Hard dependency bridge to openjiuwen (openjiuwen-core / agent-core).

Production target: openjiuwen **must** be installed. There is no silent HTTP
fallback for LLM calls. PyPI package name is ``openjiuwen``.
"""

from __future__ import annotations

import asyncio
import logging
import os
from concurrent.futures import ThreadPoolExecutor
from typing import Any

logger = logging.getLogger(__name__)

ENV_LLM_PROVIDER = "DF_LLM_PROVIDER"

_openjiuwen_import_error: BaseException | None = None
try:
    import openjiuwen as _openjiuwen  # noqa: F401

    OPENJIUWEN_AVAILABLE = True
except ImportError as e:  # pragma: no cover - depends on environment
    _openjiuwen = None  # type: ignore[assignment]
    OPENJIUWEN_AVAILABLE = False
    _openjiuwen_import_error = e


def openjiuwen_status() -> dict[str, Any]:
    if OPENJIUWEN_AVAILABLE:
        ver = getattr(_openjiuwen, "__version__", None)
        return {"available": True, "package": "openjiuwen", "version": ver}
    return {
        "available": False,
        "package": "openjiuwen",
        "error": str(_openjiuwen_import_error or "ImportError"),
        "hint": ("Production requires: pip install 'openjiuwen>=0.1.13' on Python >=3.11,<3.14"),
    }


def require_openjiuwen() -> Any:
    """Return the openjiuwen module or raise (hard dependency)."""
    if not OPENJIUWEN_AVAILABLE:
        status = openjiuwen_status()
        raise RuntimeError(
            "openjiuwen-core is a hard production dependency "
            f"(PyPI package 'openjiuwen'). detail={status.get('error')}; "
            f"{status.get('hint')}"
        )
    return _openjiuwen


def chat_completions(
    *,
    api_key: str,
    base_url: str,
    model: str,
    messages: list[dict[str, str]],
    temperature: float,
    max_tokens: int,
    n: int,
    timeout: int,
) -> list[str]:
    """Chat completion **only** via openjiuwen-core. No HTTP fallback."""
    require_openjiuwen()
    text = _openjiuwen_chat(
        api_key=api_key,
        base_url=base_url,
        model=model,
        messages=messages,
        temperature=temperature,
        max_tokens=max_tokens,
        n=n,
        timeout=timeout,
    )
    if text is None:
        raise RuntimeError(
            "openjiuwen is installed but no usable chat/LLM client API was found. "
            "Align openjiuwen version with Data Factory (see L2 / requirements)."
        )
    return text


def _run_async(coro: Any) -> Any:
    """Run a coroutine from sync code (safe if a loop is already running)."""
    try:
        asyncio.get_running_loop()
    except RuntimeError:
        return asyncio.run(coro)
    # Already inside an event loop (e.g. Workflow stage); run in a worker thread.
    with ThreadPoolExecutor(max_workers=1) as pool:
        return pool.submit(asyncio.run, coro).result()


def _model_client_ssl_kwargs() -> dict[str, Any]:
    """TLS verify for openjiuwen OpenAIModelClient.

    Default is verify on. Set ``DF_VERIFY_SSL=0`` (or false/no/off) to disable,
    which Windows live tests need because openjiuwen's cert loader uses
    ``os.O_NOFOLLOW``.
    """
    flag = (os.environ.get("DF_VERIFY_SSL") or "1").strip().lower()
    if flag in {"0", "false", "no", "off"}:
        return {"verify_ssl": False}
    return {"verify_ssl": True}


def _openjiuwen_chat(
    *,
    api_key: str,
    base_url: str,
    model: str,
    messages: list[dict[str, str]],
    temperature: float,
    max_tokens: int,
    n: int,
    timeout: int,
) -> list[str] | None:
    """Invoke openjiuwen OpenAIModelClient; return None if API unavailable."""
    try:
        from openjiuwen.core.foundation.llm import OpenAIModelClient
        from openjiuwen.core.foundation.llm.schema.config import (
            ModelClientConfig,
            ModelRequestConfig,
        )
    except ImportError as exc:
        logger.error("openjiuwen LLM import failed: %s", exc)
        return None

    model_config = ModelRequestConfig(
        model_name=model,
        temperature=float(temperature),
        max_tokens=int(max_tokens) if max_tokens else None,
    )
    ssl_kwargs = _model_client_ssl_kwargs()
    provider = os.environ.get(ENV_LLM_PROVIDER, "").strip()
    if not provider:
        raise ValueError(f"required model provider is not set: {ENV_LLM_PROVIDER}")
    client_config = ModelClientConfig(
        client_id="data-factory-llm",
        client_provider=provider,
        api_key=api_key,
        api_base=base_url.rstrip("/"),
        timeout=float(timeout),
        **ssl_kwargs,
    )
    client = OpenAIModelClient(model_config, client_config)

    async def _invoke_once() -> str:
        msg = await client.invoke(
            messages=messages,
            temperature=float(temperature),
            max_tokens=int(max_tokens) if max_tokens else None,
            model=model,
            timeout=float(timeout),
        )
        content = getattr(msg, "content", None)
        if isinstance(content, list):
            content = "".join(str(x) for x in content)
        text = str(content or "").strip()
        # Reasoning models (e.g. glm-5.1 / qwen) may put draft in reasoning_content
        # and leave content empty when max_tokens is tight.
        if not text:
            reasoning = getattr(msg, "reasoning_content", None)
            if reasoning:
                text = str(reasoning).strip()
        return text

    async def _invoke_n() -> list[str]:
        # OpenAIModelClient.invoke returns one AssistantMessage; loop for n>1.
        count = max(1, int(n))
        out: list[str] = []
        for _ in range(count):
            text = await _invoke_once()
            if text:
                out.append(text)
        return out

    try:
        return _run_async(_invoke_n())
    except Exception as exc:  # noqa: BLE001
        logger.error("openjiuwen OpenAIModelClient.invoke failed: %s", exc)
        raise RuntimeError(f"openjiuwen LLM invoke failed: {type(exc).__name__}: {exc}") from exc
