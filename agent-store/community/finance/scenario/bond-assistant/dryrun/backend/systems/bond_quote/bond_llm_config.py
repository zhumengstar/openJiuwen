"""债券报价解析配置：Skill LLM（BOND_QUOTE_API_*）。"""

from __future__ import annotations

import logging
import os
from pathlib import Path

logger = logging.getLogger(__name__)

BOND_MODEL_PROVIDER_DEFAULT = "default"
BOND_MODEL_PROVIDER_MAAS = BOND_MODEL_PROVIDER_DEFAULT

_DOTENV_LOADED = False


def _load_dotenv_once():
    global _DOTENV_LOADED
    if _DOTENV_LOADED:
        return
    _DOTENV_LOADED = True
    try:
        from dotenv import load_dotenv
    except ImportError:
        return
    root = Path(__file__).resolve().parents[3]
    env_file = root / ".env"
    if env_file.is_file():
        load_dotenv(env_file, override=False)


_load_dotenv_once()


def _env(name, default=""):
    val = (os.environ.get(name) or "").strip()
    return val if val else default


def _setting(name, default=None):
    try:
        from backend.config import settings as st

        return getattr(st, name, default)
    except Exception as exc:
        logger.debug("backend.settings unavailable: %s", exc)
        try:
            from config import settings as st

            return getattr(st, name, default)
        except Exception as exc2:
            logger.debug("config.settings unavailable: %s", exc2)
            return default


def _llm_configured() -> bool:
    return bool(_env("BOND_QUOTE_API_URL") and _env("BOND_QUOTE_API_KEY") and _env("BOND_QUOTE_MODEL_ID"))


def bond_parse_verbose_log():
    return bool(_setting("BOND_QUOTE_PARSE_VERBOSE_LOG", True))


def bond_parse_ready():
    """已配置 BOND_QUOTE_API_* 时可走 LLM 解析。"""
    return _llm_configured()


# 兼容旧名
bond_use_remote_parse = bond_parse_ready


def bond_use_llm():
    raw = _env("BOND_QUOTE_USE_LLM")
    if raw:
        return raw.lower() not in ("0", "false", "no", "off")
    return _llm_configured()


def bond_quote_llm_timeout():
    raw = _env("BOND_QUOTE_LLM_TIMEOUT")
    if raw:
        try:
            return int(raw)
        except (TypeError, ValueError) as exc:
            logger.debug("invalid BOND_QUOTE_LLM_TIMEOUT %r: %s", raw, exc)
    return int(_setting("BOND_QUOTE_LLM_TIMEOUT", 600) or 600)


def bond_resolve_parse_model(model_id=None, provider=None):
    mid = _env("BOND_QUOTE_MODEL_ID") or (model_id or "").strip() or "default"
    return BOND_MODEL_PROVIDER_DEFAULT, mid


def bond_normalize_parse_model_id(model_id=None, provider=None):
    _, mid = bond_resolve_parse_model(model_id, provider)
    return mid


def bond_parse_model_choices():
    mid = _env("BOND_QUOTE_MODEL_ID") or "default"
    return [{"id": mid, "label": "报价解析", "default": True}]


BOND_PARSE_MODEL_IDS = ("default",)


def bond_parse_model_catalog():
    mid = _env("BOND_QUOTE_MODEL_ID") or "default"
    return {
        "providers": {
            BOND_MODEL_PROVIDER_DEFAULT: {
                "label": "报价解析",
                "models": [{"id": mid, "default": True}],
            },
        },
        "skills_default": {
            "provider": BOND_MODEL_PROVIDER_DEFAULT,
            "model_id": mid,
        },
    }


def bond_maas_status():
    configured = _llm_configured()
    return {
        "configured": configured,
        # 不回传真实 api_url / model_id，避免前端元数据接口暴露内网 LLM 接入信息
        "api_url_configured": bool(_env("BOND_QUOTE_API_URL")),
        "model_configured": bool(_env("BOND_QUOTE_MODEL_ID")),
        "provider": BOND_MODEL_PROVIDER_DEFAULT,
        "llm_timeout_sec": bond_quote_llm_timeout(),
        "use_llm": bond_use_llm(),
        "parse_ready": configured,
        "mode": "skill",
    }
