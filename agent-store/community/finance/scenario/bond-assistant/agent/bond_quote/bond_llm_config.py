"""债券报价 LLM：OpenAI 兼容 chat/completions；提示词读自 workshop Skill references/。"""

import logging
import os
from pathlib import Path

logger = logging.getLogger(__name__)

_PKG_DIR = Path(__file__).resolve().parent
_CODE_ASSET_DIR = os.path.join(str(_PKG_DIR), "assets")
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
    candidates = [
        Path.cwd() / ".env",
        _PKG_DIR.parents[1] / ".env",  # agent/.env
        _PKG_DIR.parents[2] / ".env",  # bond-assistant/.env
        _PKG_DIR.parents[2] / "dryrun" / ".env",
    ]
    for path in candidates:
        if path.is_file():
            load_dotenv(path, override=False)


_load_dotenv_once()


def _skill_references_dir():
    # bond_quote -> agent -> bond-assistant -> scenario -> finance
    finance = _PKG_DIR.parents[3]
    refs = finance / "workshop" / "skills" / "bond-quote-parse" / "references"
    return refs if refs.is_dir() else None


def bond_prompts_dir():
    """提示词所在目录：Skill references/；缺失时回退到代码旁路 assets。"""
    d = _skill_references_dir()
    if d is not None:
        return str(d)
    return _CODE_ASSET_DIR


def bond_assets_dir():
    """few_shot_retriever 等代码旁路资源。"""
    return _CODE_ASSET_DIR


def bond_system_prompt_path():
    return os.path.join(bond_prompts_dir(), "system_prompt_v5.txt")


def bond_advertisement_prompt_path():
    return os.path.join(bond_prompts_dir(), "advertisement_prompt_v1.txt")


def bond_examples_path():
    return os.path.join(bond_prompts_dir(), "bond_examples.data")


def _local(name, default):
    try:
        from backend.config import local_settings as ls

        return getattr(ls, name, default)
    except Exception as exc:
        logger.debug("local_settings unavailable: %s", exc)
        try:
            from config import local_settings as ls

            return getattr(ls, name, default)
        except Exception as exc2:
            logger.debug("config.local_settings unavailable: %s", exc2)
            return default


def _setting(name, default):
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


def _env(name, default=""):
    val = (os.environ.get(name) or "").strip()
    return val if val else default


def bond_use_llm():
    raw = _env("BOND_QUOTE_USE_LLM")
    if raw:
        return raw.lower() not in ("0", "false", "no", "off")
    return bool(_setting("BOND_QUOTE_USE_LLM", True))


def bond_quote_llm_timeout():
    raw = _env("BOND_QUOTE_LLM_TIMEOUT")
    if raw:
        try:
            return int(raw)
        except (TypeError, ValueError) as exc:
            logger.debug("invalid BOND_QUOTE_LLM_TIMEOUT %r: %s", raw, exc)
    return int(_setting("BOND_QUOTE_LLM_TIMEOUT", 300))


def bond_parse_verbose_log():
    return bool(_setting("BOND_QUOTE_PARSE_VERBOSE_LOG", True))


def bond_ad_llm_timeout():
    raw = _env("BOND_QUOTE_AD_LLM_TIMEOUT")
    if raw:
        try:
            return int(raw)
        except (TypeError, ValueError) as exc:
            logger.debug("invalid BOND_QUOTE_AD_LLM_TIMEOUT %r: %s", raw, exc)
    return int(_setting("BOND_QUOTE_AD_LLM_TIMEOUT", 300))


def bond_llm_temperature():
    raw = _env("BOND_QUOTE_LLM_TEMPERATURE")
    if raw:
        try:
            return float(raw)
        except (TypeError, ValueError) as exc:
            logger.debug("invalid BOND_QUOTE_LLM_TEMPERATURE %r: %s", raw, exc)
    try:
        return float(_setting("BOND_QUOTE_LLM_TEMPERATURE", 0.1))
    except (TypeError, ValueError) as exc:
        logger.debug("invalid settings BOND_QUOTE_LLM_TEMPERATURE: %s", exc)
        return 0.1


BOND_PARSE_MODEL_IDS = (
    "qwen3-235b-a22b",
    "deepseek-v4-pro",
    "deepseek-v3.2",
    "glm-5.1",
)
BOND_PARSE_MODEL_DEFAULT = BOND_PARSE_MODEL_IDS[0]


def bond_quote_llm_chat_url(api_url):
    """OpenAI 兼容 chat/completions URL：.env 已配完整路径则原样使用，否则补 /v1/chat/completions。"""
    url = str(api_url or "").strip().rstrip("/")
    if not url:
        return ""
    if "chat/completions" in url:
        return url
    return "%s/v1/chat/completions" % url


def bond_resolve_parse_model_id():
    """解析所用模型：仅读取 .env 中 BOND_QUOTE_MODEL_ID。"""
    model_id = _env("BOND_QUOTE_MODEL_ID")
    if not model_id:
        raise OSError("BOND_QUOTE_MODEL_ID 未配置：请在 .env 中设置解析所用大模型 ID")
    return model_id


def bond_normalize_parse_model_id(model_id=None):
    """解析流程忽略 BCCP parse_options.model_id，仅使用 .env BOND_QUOTE_MODEL_ID。"""
    return bond_resolve_parse_model_id()


def bond_parse_model_choices():
    return [{"id": m, "label": m, "default": m == BOND_PARSE_MODEL_DEFAULT} for m in BOND_PARSE_MODEL_IDS]


def bond_quote_llm_config(model_id=None):
    """债券报价 LLM 连接配置（.env / settings）。"""
    api_url = (
        _env("BOND_QUOTE_API_URL") or _local("BOND_QUOTE_API_URL", None) or _setting("BOND_QUOTE_API_URL", None) or ""
    )
    api_url = str(api_url).strip()

    api_key = (
        _env("BOND_QUOTE_API_KEY") or _local("BOND_QUOTE_API_KEY", None) or _setting("BOND_QUOTE_API_KEY", None) or ""
    )
    api_key = str(api_key).strip()

    resolved_model = bond_resolve_parse_model_id()

    return {
        "api_url": bond_quote_llm_chat_url(api_url),
        "api_key": api_key,
        "model_id": resolved_model,
    }


def bond_quote_llm_status():
    """供健康检查：不返回 api_key。"""
    try:
        cfg = bond_quote_llm_config()
    except OSError as e:
        return {
            "configured": False,
            "api_url": "",
            "model_id": "",
            "llm_timeout_sec": bond_quote_llm_timeout(),
            "use_llm": bond_use_llm(),
            "error": str(e),
        }
    return {
        "configured": bool(cfg.get("api_url") and cfg.get("api_key") and cfg.get("model_id")),
        "api_url": (cfg.get("api_url") or "").strip(),
        "model_id": (cfg.get("model_id") or "").strip(),
        "llm_timeout_sec": bond_quote_llm_timeout(),
        "use_llm": bond_use_llm(),
    }
