"""Shared helpers for opt-in remote LLM / embedding tests.

Providers are OpenAI-compatible; endpoints and keys come only from environment
(or ``remote.env``), never from hardcoded public hosts in this module:

  - Synthesis:  ``DF_SYNTHESIS_API_KEY`` / ``DF_SYNTHESIS_BASE_URL`` / model
  - Inspection: ``DF_INSPECTION_API_KEY`` / ``DF_INSPECTION_BASE_URL`` / model
  - Embedding:  ``DF_EMBEDDING_API_KEY`` / ``DF_EMBEDDING_BASE_URL`` / model
    （与合成 key **分开**，互不回落）

Config file (preferred)::

    tests/data_factory/remote.env          # 本地填写，已 gitignore
    tests/data_factory/remote.env.example  # 模板

Or set the same variables in the process environment (env wins over file).
"""

from __future__ import annotations

import os
from datetime import UTC, datetime
from pathlib import Path

from openpyxl import Workbook

from data_factory.synthesis.catalog import load_intent_catalog

DEFAULT_SYNTHESIS_MODEL = "qwen3.7-max"
DEFAULT_INSPECTION_MODEL = "glm-5.1"
DEFAULT_EMBEDDING_MODEL = "text-embedding-v4"

USER_STYLE_NAME = "信息量_高_语气_低_情感_正向"
USER_STYLE_DESCRIPTION = "请更深层次的进行讨论。使用条件句来陈述观点，以表达一种假设或者可能性。"

REMOTE_MAX_QUERY_CHARS = 40

_TEST_DIR = Path(__file__).resolve().parent
REMOTE_ENV_PATH = _TEST_DIR / "remote.env"
REMOTE_ENV_EXAMPLE = _TEST_DIR / "remote.env.example"
FIXTURE_CATALOG = _TEST_DIR / "fixtures" / "my_intent_catalog.csv"

_ENV_LOADED = False


def _apply_env_file(env_path: Path, *, override: bool) -> None:
    for raw in env_path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        is_blank = not line
        is_comment = line.startswith("#")
        has_assignment = "=" in line
        if any((is_blank, is_comment, not has_assignment)):
            continue
        key, _, value = line.partition("=")
        key = key.strip()
        value = value.strip().strip('"').strip("'")
        if not key:
            continue
        is_missing_key = key not in os.environ
        has_blank_existing_value = os.environ.get(key, "") == ""
        should_replace = any((override, is_missing_key, has_blank_existing_value))
        if should_replace:
            os.environ[key] = value


def load_remote_env(path: Path | None = None, *, override: bool = False) -> Path | None:
    """Load KEY=VALUE from remote.env into os.environ.

    When ``path`` is omitted, load ``tests/data_factory/remote.env``.

    Shell / process env still wins unless ``override=True``.
    """
    global _ENV_LOADED
    if path is not None:
        if path.is_file():
            _apply_env_file(path, override=override)
            _ENV_LOADED = True
            return path
        _ENV_LOADED = True
        return None

    loaded: Path | None = None
    if REMOTE_ENV_PATH.is_file():
        _apply_env_file(REMOTE_ENV_PATH, override=override)
        loaded = REMOTE_ENV_PATH
    else:
        for parent in _TEST_DIR.resolve().parents:
            alt = parent / "tests" / "data_factory" / "remote.env"
            if alt.is_file():
                _apply_env_file(alt, override=override)
                loaded = alt
                break
    _ENV_LOADED = True
    return loaded or (REMOTE_ENV_PATH if REMOTE_ENV_PATH.is_file() else None)


def _ensure_env_loaded() -> None:
    if not _ENV_LOADED:
        load_remote_env()


def remote_enabled() -> bool:
    _ensure_env_loaded()
    return os.environ.get("DF_REMOTE_LLM", "").strip().lower() in {
        "1",
        "true",
        "yes",
        "on",
    }


def env(name: str, default: str = "") -> str:
    _ensure_env_loaded()
    return (os.environ.get(name) or default).strip()


def catalog_path() -> Path:
    override = env("DF_INTENT_CATALOG")
    if override:
        return Path(override)
    if FIXTURE_CATALOG.is_file():
        return FIXTURE_CATALOG
    raise FileNotFoundError(
        f"my_intent_catalog.csv not found; set DF_INTENT_CATALOG or place file at {FIXTURE_CATALOG}"
    )


def write_catalog_subset(dest: Path, *, max_intents: int | None = None) -> Path:
    """Write intent catalog subset. ``max_intents=None`` → all intents."""
    intents = load_intent_catalog(catalog_path())
    if max_intents is not None:
        intents = intents[: max(1, int(max_intents))]
    dest.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.append(["intent_name", "intent_description"])
    for row in intents:
        ws.append([row["intent_name"], row["intent_description"]])
    wb.save(dest)
    return dest


def write_samples_xlsx(dest: Path, rows: list[tuple[str, str, list[str]]]) -> Path:
    """rows: (query, context, intentlist)."""
    import json

    dest.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.append(["query", "context", "intentlist"])
    for query, context, intents in rows:
        ws.append([query, context, json.dumps(list(intents), ensure_ascii=False)])
    wb.save(dest)
    return dest


def catalog_intent_names(*, max_intents: int | None = None) -> list[str]:
    intents = load_intent_catalog(catalog_path())
    if max_intents is not None:
        intents = intents[: max(1, int(max_intents))]
    return [i["intent_name"] for i in intents]


def _require_env(name: str, *, hint: str) -> str:
    value = env(name)
    if not value:
        raise RuntimeError(f"{name} required ({hint}; 见 tests/data_factory/remote.env)")
    return value


def synthesis_llm_cfg() -> dict:
    return {
        "api_key": _require_env(
            "DF_SYNTHESIS_API_KEY",
            hint="百炼合成独立 key",
        ),
        "base_url": _require_env(
            "DF_SYNTHESIS_BASE_URL",
            hint="OpenAI 兼容合成 endpoint，勿在代码中硬编码",
        ),
        "model": env("DF_SYNTHESIS_MODEL", DEFAULT_SYNTHESIS_MODEL),
        "timeout": int(env("DF_SYNTHESIS_TIMEOUT", "120") or "120"),
        "temperature": float(env("DF_SYNTHESIS_TEMPERATURE", "0.7") or "0.7"),
        "max_tokens": int(env("DF_SYNTHESIS_MAX_TOKENS", "1024") or "1024"),
    }


def inspection_llm_cfg() -> dict:
    return {
        "api_key": _require_env(
            "DF_INSPECTION_API_KEY",
            hint="智谱质检",
        ),
        "base_url": _require_env(
            "DF_INSPECTION_BASE_URL",
            hint="OpenAI 兼容质检 endpoint，勿在代码中硬编码",
        ),
        "model": env("DF_INSPECTION_MODEL", DEFAULT_INSPECTION_MODEL),
        "timeout": int(env("DF_INSPECTION_TIMEOUT", "180") or "180"),
        "temperature": 0.0,
        # glm-5.1 spends many tokens on reasoning; keep headroom for JSON answer.
        "max_tokens": int(env("DF_INSPECTION_MAX_TOKENS", "2048") or "2048"),
    }


def embedding_cfg() -> dict:
    return {
        "api_key": _require_env(
            "DF_EMBEDDING_API_KEY",
            hint="百炼 embedding 独立 key，与合成 key 不同",
        ),
        "base_url": _require_env(
            "DF_EMBEDDING_BASE_URL",
            hint="OpenAI 兼容 embedding endpoint，勿在代码中硬编码",
        ),
        "model": env("DF_EMBEDDING_MODEL", DEFAULT_EMBEDDING_MODEL),
        "timeout": int(env("DF_EMBEDDING_TIMEOUT", "60") or "60"),
        "batch_size": 8,
    }


def remote_limits() -> tuple[int, int]:
    max_intents = int(env("DF_REMOTE_MAX_INTENTS", "1") or "1")
    target = int(env("DF_REMOTE_TARGET_COUNT", "2") or "2")
    return max(1, max_intents), max(1, target)


def full_catalog_limits() -> tuple[int, int]:
    """Limits for complete coverage: all catalog intents × configured target."""
    n = len(load_intent_catalog(catalog_path()))
    target = int(env("DF_REMOTE_TARGET_COUNT", "2") or "2")
    return max(1, n), max(1, target)


def user_style_config(*, target_count: int) -> dict:
    return {
        "generator": "llm",
        "default_target_count": target_count,
        "max_query_chars": REMOTE_MAX_QUERY_CHARS,
        "style": {
            "name": USER_STYLE_NAME,
            "description": USER_STYLE_DESCRIPTION,
        },
    }


def remote_environment(work_dir: Path) -> dict:
    sync_timeout = float(env("DF_REMOTE_SYNC_TIMEOUT", "900") or "900")
    return {
        "work_dir": str(work_dir),
        "sync_timeout_sec": sync_timeout,
        "workflow_timeout_sec": float(env("DF_WORKFLOW_TIMEOUT", str(sync_timeout)) or str(sync_timeout)),
        "synthesis_llm": synthesis_llm_cfg(),
        "inspection_llm": inspection_llm_cfg(),
    }


# Persist remote artifacts under package remote_runs/ (gitignored; not cleaned by pytest).
REMOTE_RUNS_ROOT = _TEST_DIR.resolve().parents[1] / "remote_runs"
LATEST_RUN_POINTER = REMOTE_RUNS_ROOT / "LATEST.txt"


def make_remote_run_dir(test_name: str) -> Path:
    """Create a durable run directory: remote_runs/<timestamp>__<test>/."""
    safe = "".join(c if c.isalnum() or c in "-_" else "_" for c in test_name)
    stamp = datetime.now(UTC).strftime("%Y%m%d_%H%M%S")
    run_dir = REMOTE_RUNS_ROOT / f"{stamp}__{safe}"
    run_dir.mkdir(parents=True, exist_ok=True)
    (REMOTE_RUNS_ROOT / "README.txt").write_text(
        "Data Factory remote test outputs (local only; do not commit).\n"
        "Each subdir is one pytest case. See LATEST.txt for the last run path.\n",
        encoding="utf-8",
    )
    LATEST_RUN_POINTER.write_text(str(run_dir.resolve()) + "\n", encoding="utf-8")
    return run_dir


def note_remote_artifacts(run_dir: Path, result: dict | None = None) -> Path:
    """Write a short INDEX.txt pointing at key artifact paths."""
    lines = [
        f"run_dir={run_dir.resolve()}",
        "",
    ]
    if result:
        lines.append(f"task_id={result.get('task_id')}")
        lines.append(f"task_result={result.get('task_result')}")
        arts = result.get("artifacts") or {}
        if arts:
            lines.append("artifacts:")
            for k, v in sorted(arts.items()):
                lines.append(f"  {k}={v}")
        delivery = result.get("delivery") or {}
        paths = delivery.get("paths") or {}
        if paths:
            lines.append("delivery.paths:")
            for k, v in sorted(paths.items()):
                lines.append(f"  {k}={v}")
    index = run_dir / "INDEX.txt"
    index.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return index
