# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""User-owned private LLM profile persistence."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import tempfile
import uuid
from pathlib import Path
from threading import RLock
from typing import Any, Awaitable, Callable

from utils.security.secrets import decrypt_secret, encrypt_secret

from config.ops_config import resolve_model_profile_max_count
from config.system_config import (
    _LLM_PROFILE_DEFAULTS,
    SystemConfigValidationError,
    _coerce_bool,
    _coerce_float,
    _coerce_int,
    _coerce_llm_provider,
    _coerce_string,
    _is_llm_configured,
    _normalize_profile_id,
    _public_llm_profile,
    test_llm_profile_connection,
)

_LOCK = RLock()
logger = logging.getLogger(__name__)


class UserModelProfileNotFoundError(SystemConfigValidationError):
    """The requested model profile does not exist."""


class UserModelProfileForbiddenError(SystemConfigValidationError):
    """The authenticated user does not own the requested profile."""


class UserModelProfileDisabledError(SystemConfigValidationError):
    """The requested model profile is not available for execution."""


def _store_path() -> Path:
    # Import at call time so test/runtime CONFIG_DIR overrides remain effective.
    from config import system_config

    return system_config.CONFIG_DIR / "user_llm_profiles.json"


def _read_document() -> dict[str, Any]:
    path = _store_path()
    if not path.exists():
        return {"profiles": []}
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise SystemConfigValidationError("用户模型配置存储不可读") from exc
    if not isinstance(value, dict) or not isinstance(value.get("profiles", []), list):
        raise SystemConfigValidationError("用户模型配置存储格式无效")
    return value


def _write_document(document: dict[str, Any]) -> None:
    path = _store_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            prefix=".user_llm_profiles.",
            suffix=".tmp",
            dir=path.parent,
            delete=False,
        ) as stream:
            temporary_path = Path(stream.name)
            json.dump(document, stream, ensure_ascii=False, indent=2)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary_path, path)
        temporary_path = None
    finally:
        if temporary_path is not None:
            try:
                temporary_path.unlink(missing_ok=True)
            except OSError as exc:
                logger.warning(
                    "Failed to delete temporary user model profile file path=%s",
                    temporary_path,
                    exc_info=exc,
                )


def _secret_context(owner_user_id: str, profile_id: str) -> str:
    return f"user_llm_profiles.{owner_user_id}.{profile_id}.api_key"


def _profile_id(value: Any) -> str:
    raw = str(value or "").strip()
    if raw.startswith("user:"):
        raw = raw.split(":", 1)[1]
    return _normalize_profile_id(raw, field_name="model_config_id", allow_colon=False)


def _decrypt_profile(raw_profile: dict[str, Any]) -> dict[str, Any]:
    profile = dict(raw_profile)
    owner = _coerce_string(profile.get("owner_user_id"))
    profile_id = _coerce_string(profile.get("id"))
    profile["api_key"] = decrypt_secret(
        _coerce_string(profile.get("api_key")),
        context=_secret_context(owner, profile_id),
    )
    return profile


def _encrypt_profile(profile: dict[str, Any]) -> dict[str, Any]:
    encrypted = dict(profile)
    encrypted["api_key"] = encrypt_secret(
        _coerce_string(profile.get("api_key")),
        context=_secret_context(profile["owner_user_id"], profile["id"]),
    )
    return encrypted


def _normalize_profile(
    payload: Any,
    *,
    owner_user_id: str,
    existing: dict[str, Any] | None = None,
) -> dict[str, Any]:
    if not isinstance(payload, dict):
        raise SystemConfigValidationError("模型配置必须是对象")
    profile = dict(_LLM_PROFILE_DEFAULTS)
    if existing:
        profile.update(existing)
    profile_id = _coerce_string((existing or {}).get("id"))
    if not profile_id:
        profile_id = f"user_model_{uuid.uuid4().hex}"
    profile["id"] = _profile_id(profile_id)
    profile["owner_user_id"] = owner_user_id
    profile["name"] = (
        _coerce_string(payload.get("name"))
        if "name" in payload
        else _coerce_string(profile.get("name"))
    ) or profile["id"]
    profile["provider"] = _coerce_llm_provider(
        payload.get("provider") if "provider" in payload else profile.get("provider")
    )
    for field_name in ("base_url", "model"):
        profile[field_name] = _coerce_string(
            payload.get(field_name) if field_name in payload else profile.get(field_name)
        )
    if "api_key" in payload:
        incoming = _coerce_string(payload.get("api_key"))
        if incoming:
            profile["api_key"] = incoming
    if payload.get("clear_api_key") is True:
        profile["api_key"] = ""
    for field_name in ("timeout", "max_tokens"):
        profile[field_name] = _coerce_int(
            payload.get(field_name) if field_name in payload else profile.get(field_name),
            field_name=field_name,
        )
    profile["temperature"] = _coerce_float(
        payload.get("temperature") if "temperature" in payload else profile.get("temperature"),
        field_name="temperature",
    )
    profile["enabled"] = _coerce_bool(
        payload.get("enabled") if "enabled" in payload else profile.get("enabled"),
        field_name="enabled",
    )
    if not profile["base_url"] or not profile["model"]:
        raise SystemConfigValidationError("模型配置需要填写 base_url 和 model")
    return profile


def _public_profile(profile: dict[str, Any]) -> dict[str, Any]:
    return {
        **_public_llm_profile(profile, include_connection=True),
        "id": "user:{}".format(profile["id"]),
        "profile_id": profile["id"],
        "scope": "user",
        "owner_user_id": profile["owner_user_id"],
    }


def list_user_llm_profiles(owner_user_id: str) -> list[dict[str, Any]]:
    with _LOCK:
        profiles = [
            _decrypt_profile(item)
            for item in _read_document().get("profiles", [])
            if isinstance(item, dict) and item.get("owner_user_id") == owner_user_id
        ]
    return [_public_profile(profile) for profile in profiles]


def get_user_llm_profile(
    model_config_id: str,
    *,
    owner_user_id: str,
    require_enabled: bool = False,
) -> dict[str, Any]:
    profile_id = _profile_id(model_config_id)
    with _LOCK:
        match = next(
            (
                item
                for item in _read_document().get("profiles", [])
                if isinstance(item, dict) and item.get("id") == profile_id
            ),
            None,
        )
    if match is None:
        raise UserModelProfileNotFoundError("模型配置不存在")
    if match.get("owner_user_id") != owner_user_id:
        raise UserModelProfileForbiddenError("无权访问指定模型配置")
    profile = _decrypt_profile(match)
    if require_enabled and (not profile.get("enabled") or not _is_llm_configured(profile)):
        raise UserModelProfileDisabledError("模型配置已停用或不可用")
    return profile


def get_public_user_llm_profile(model_config_id: str, *, owner_user_id: str) -> dict[str, Any]:
    return _public_profile(
        get_user_llm_profile(model_config_id, owner_user_id=owner_user_id)
    )


def create_user_llm_profile(owner_user_id: str, payload: dict[str, Any]) -> dict[str, Any]:
    with _LOCK:
        document = _read_document()
        owned = [
            item for item in document.get("profiles", [])
            if isinstance(item, dict) and item.get("owner_user_id") == owner_user_id
        ]
        if len(owned) >= resolve_model_profile_max_count():
            raise SystemConfigValidationError("用户模型配置数量已达上限")
        profile = _normalize_profile(payload, owner_user_id=owner_user_id)
        document.setdefault("profiles", []).append(_encrypt_profile(profile))
        _write_document(document)
    return _public_profile(profile)


def update_user_llm_profile(
    model_config_id: str,
    *,
    owner_user_id: str,
    payload: dict[str, Any],
) -> dict[str, Any]:
    profile_id = _profile_id(model_config_id)
    with _LOCK:
        document = _read_document()
        index = next(
            (
                index
                for index, item in enumerate(document.get("profiles", []))
                if isinstance(item, dict) and item.get("id") == profile_id
            ),
            None,
        )
        if index is None:
            raise UserModelProfileNotFoundError("模型配置不存在")
        stored = document["profiles"][index]
        if stored.get("owner_user_id") != owner_user_id:
            raise UserModelProfileForbiddenError("无权访问指定模型配置")
        profile = _normalize_profile(
            payload,
            owner_user_id=owner_user_id,
            existing=_decrypt_profile(stored),
        )
        document["profiles"][index] = _encrypt_profile(profile)
        _write_document(document)
    return _public_profile(profile)


def delete_user_llm_profile(model_config_id: str, *, owner_user_id: str) -> None:
    profile_id = _profile_id(model_config_id)
    with _LOCK:
        document = _read_document()
        index = next(
            (
                index
                for index, item in enumerate(document.get("profiles", []))
                if isinstance(item, dict) and item.get("id") == profile_id
            ),
            None,
        )
        if index is None:
            raise UserModelProfileNotFoundError("模型配置不存在")
        if document["profiles"][index].get("owner_user_id") != owner_user_id:
            raise UserModelProfileForbiddenError("无权访问指定模型配置")
        del document["profiles"][index]
        _write_document(document)


def _prepare_user_model_test(
    owner_user_id: str,
    payload: dict[str, Any],
) -> dict[str, Any]:
    model_config_id = _coerce_string(payload.get("model_config_id"))
    existing = None
    if model_config_id:
        existing = get_user_llm_profile(
            model_config_id,
            owner_user_id=owner_user_id,
        )
    profile = _normalize_profile(
        payload,
        owner_user_id=owner_user_id,
        existing=existing,
    )
    return {
        "profile_id": profile["id"],
        "profiles": [profile],
    }


async def test_user_llm_profile_connection(
    owner_user_id: str,
    payload: dict[str, Any],
    *,
    run_sync: Callable[..., Awaitable[Any]] = asyncio.to_thread,
) -> dict[str, Any]:
    data = await run_sync(_prepare_user_model_test, owner_user_id, payload)
    return await test_llm_profile_connection(
        data["profiles"][0],
        section_label="个人模型",
    )
