# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Process-wide local observability configuration.

A single object holds every observability setting. The configuration center
edits only the UI fields, which are persisted in one process-level file;
environment variables provide the initial values and the internal fields,
which are never shown in the UI. The read window always equals
``retention_days`` and metrics follow ``enabled``, so neither has a setting
of its own.
"""

from __future__ import annotations

import json
import os
from dataclasses import asdict, dataclass, replace
from pathlib import Path
import threading
import time
from typing import Any, Callable, Mapping, Optional
import uuid

from utils.logging import get_logger

logger = get_logger("observability.config")

GIB = 1024 ** 3

UI_FIELDS = ("enabled", "retention_days", "max_storage_bytes")
INTERNAL_FIELDS = ("queue_max_events", "metrics_snapshot_interval_s")
ENV_VARS = {
    "enabled": "OBSERVABILITY_ENABLED",
    "retention_days": "OBSERVABILITY_RETENTION_DAYS",
    "max_storage_bytes": "OBSERVABILITY_MAX_STORAGE_BYTES",
    "queue_max_events": "OBSERVABILITY_QUEUE_MAX_EVENTS",
    "metrics_snapshot_interval_s": "OBSERVABILITY_METRICS_SNAPSHOT_INTERVAL_S",
}
_INT_LIMITS = {
    "retention_days": (1, 3650),
    "max_storage_bytes": (1, None),
    "queue_max_events": (1, None),
    "metrics_snapshot_interval_s": (1, 86400),
}


class ObservabilityConfigError(ValueError):
    """Raised when a configuration value is unknown or out of range."""


@dataclass(frozen=True)
class ObservabilityConfig:
    enabled: bool = True
    retention_days: int = 30
    max_storage_bytes: int = 2 * GIB
    queue_max_events: int = 10000
    metrics_snapshot_interval_s: int = 60

    def ui_values(self) -> dict[str, Any]:
        values = asdict(self)
        return {key: values[key] for key in UI_FIELDS}


DEFAULT_CONFIG = ObservabilityConfig()


def _coerce_bool(value: Any, field_name: str) -> bool:
    if isinstance(value, bool):
        return value
    normalized = str(value or "").strip().lower()
    if normalized in {"true", "1", "yes", "on"}:
        return True
    if normalized in {"false", "0", "no", "off"}:
        return False
    raise ObservabilityConfigError(f"{field_name} must be a boolean")


def _coerce_int(value: Any, field_name: str) -> int:
    if isinstance(value, bool):
        raise ObservabilityConfigError(f"{field_name} must be an integer")
    try:
        number = int(str(value).strip()) if isinstance(value, str) else int(value)
    except (TypeError, ValueError, OverflowError) as exc:
        raise ObservabilityConfigError(f"{field_name} must be an integer") from exc
    if isinstance(value, float) and value != number:
        raise ObservabilityConfigError(f"{field_name} must be an integer")
    minimum, maximum = _INT_LIMITS[field_name]
    if number < minimum or (maximum is not None and number > maximum):
        raise ObservabilityConfigError(f"{field_name} is out of range")
    return number


def merge_config(
    values: Mapping[str, Any],
    *,
    base: ObservabilityConfig = DEFAULT_CONFIG,
    allowed_fields: tuple[str, ...] = UI_FIELDS + INTERNAL_FIELDS,
) -> ObservabilityConfig:
    """Return ``base`` updated with validated ``values``.

    Unknown fields are rejected rather than ignored so a typo in an update
    request cannot silently leave the old value in place.
    """
    unknown = sorted(set(values) - set(allowed_fields))
    if unknown:
        raise ObservabilityConfigError("unknown fields: " + ", ".join(unknown))
    changes: dict[str, Any] = {}
    for key, value in values.items():
        changes[key] = _coerce_bool(value, key) if key == "enabled" else _coerce_int(value, key)
    return replace(base, **changes)


def config_from_env(environ: Optional[Mapping[str, str]] = None) -> ObservabilityConfig:
    """Build the initial configuration from environment variables.

    An invalid value falls back to its default with a warning: a typo in one
    variable must not take observability, or its pages, down.
    """
    source = os.environ if environ is None else environ
    config = DEFAULT_CONFIG
    for key, name in ENV_VARS.items():
        value = str(source.get(name) or "").strip()
        if not value:
            continue
        try:
            config = merge_config({key: value}, base=config)
        except ObservabilityConfigError:
            logger.warning("Ignoring invalid %s; using the default %s", name, getattr(DEFAULT_CONFIG, key))
    return config


_store_lock = threading.Lock()
_current: Optional[ObservabilityConfig] = None
# (mtime_ns, size) of the saved file the cached configuration was read from.
_signature: Optional[tuple[int, int, int]] = None
_listeners: list[Callable[[ObservabilityConfig], None]] = []
# Resolving the config path reads the system configuration, which records
# cache metrics, which read this configuration again. A nested read on the
# loading thread gets the environment values instead of recursing.
_loading = threading.local()


def _config_file() -> Path:
    from integration.observability.paths import config_path

    return config_path()


class _UnreadableConfigFile(Exception):
    """The saved file exists but cannot be read now (I/O error, half-written, not an object)."""


def _read_saved_values(path: Path) -> dict[str, Any]:
    """The saved UI fields; a missing file has none, an unreadable one raises."""
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {}
    except (OSError, ValueError) as exc:
        raise _UnreadableConfigFile(str(path)) from exc
    if not isinstance(raw, dict):
        raise _UnreadableConfigFile(str(path))
    return {key: raw[key] for key in UI_FIELDS if key in raw}


def _file_signature(path: Path) -> Optional[tuple[int, int, int]]:
    try:
        stat = path.stat()
    except OSError:
        return None
    # Saves replace the file, so the inode changes even when a same-sized
    # rewrite lands within the file system's timestamp granularity.
    return stat.st_ino, stat.st_mtime_ns, stat.st_size


def load_config(path: Optional[Path] = None) -> ObservabilityConfig:
    """Environment initial values, overridden by the saved UI fields.

    An invalid saved field keeps its environment value; the other saved
    fields still apply (a typo must not shorten the retention of all data).
    """
    base = config_from_env()
    saved = _read_saved_values(path or _config_file())
    merged = base
    for key, value in saved.items():
        try:
            merged = merge_config({key: value}, base=merged, allowed_fields=UI_FIELDS)
        except ObservabilityConfigError:
            logger.warning("Observability config file has an invalid %s; using its environment value", key)
    _warn_overridden_environment(saved, base, merged)
    return merged


# Environment variables already reported as overridden, so a reload does not repeat it.
_overridden_reported: set[str] = set()


def _warn_overridden_environment(
    saved: Mapping[str, Any], base: ObservabilityConfig, merged: ObservabilityConfig
) -> None:
    """A field saved in the configuration center wins over its environment variable: say so once."""
    for key in saved:
        name = ENV_VARS.get(key)
        if not name or name in _overridden_reported or not str(os.environ.get(name) or "").strip():
            continue
        if getattr(base, key) != getattr(merged, key):
            _overridden_reported.add(name)
            logger.warning(
                "%s is ignored: the value saved in the configuration center (%s) applies", name, getattr(merged, key)
            )


_UNREADABLE_WARNING_INTERVAL_S = 60.0
_unreadable_warned_at = float("-inf")


def _load_guarded() -> tuple[Optional[ObservabilityConfig], Optional[tuple[int, int, int]]]:
    """Load without raising; ``(None, None)`` when the saved file cannot be read now."""
    global _unreadable_warned_at
    _loading.active = True
    try:
        path = _config_file()
        signature = _file_signature(path)
        return load_config(path), signature
    except Exception:
        # Retried on every refresh until it reads again: warn once a minute.
        now = time.monotonic()
        if now - _unreadable_warned_at >= _UNREADABLE_WARNING_INTERVAL_S:
            _unreadable_warned_at = now
            logger.warning("Observability config file could not be read", exc_info=True)
        return None, None
    finally:
        _loading.active = False


def current_config() -> ObservabilityConfig:
    """The cached configuration; never raises."""
    global _current, _signature
    cached = _current
    if cached is not None:
        return cached
    if getattr(_loading, "active", False):
        return config_from_env()
    loaded, signature = _load_guarded()
    with _store_lock:
        if _current is None:
            # Unreadable at startup: run on the environment values and leave
            # the signature unset so the next refresh retries the file.
            _current, _signature = loaded or config_from_env(), signature
        return _current


def _notify(config: ObservabilityConfig) -> None:
    with _store_lock:
        listeners = list(_listeners)
    for listener in listeners:
        try:
            listener(config)
        except Exception:
            logger.warning("Observability config listener failed", exc_info=True)


def save_config(values: Mapping[str, Any]) -> ObservabilityConfig:
    """Validate UI field changes, persist them and notify listeners (hot refresh)."""
    global _current, _signature
    base = current_config()
    path = _config_file()
    with _store_lock:
        # The file as it is now is the base: another process or a hand edit may
        # have changed it since this process last reloaded.
        try:
            fresh = load_config(path)
            saved_fields = set(_read_saved_values(path))
        except Exception:
            # Which fields were saved is unknown: keep every UI field at its
            # effective value rather than drop a saved one back to its default.
            fresh, saved_fields = _current or base, set(UI_FIELDS)
        updated = merge_config(values, base=fresh, allowed_fields=UI_FIELDS)
        # Only fields ever saved are persisted; the others keep following
        # their environment variables.
        # Effective values are written, so a hand-edited invalid value in the
        # file is not carried along and does not void this save on reload.
        persisted = {key: getattr(updated, key) for key in {*saved_fields, *values}}
        _write_json_atomic(path, persisted)
        _current, _signature = updated, _file_signature(path)
    _notify(updated)
    return updated


def reload_if_changed() -> bool:
    """Pick up a configuration saved by another process or edited on disk.

    Called periodically by the lifecycle; costs one ``stat`` when unchanged.
    """
    global _current, _signature
    try:
        signature = _file_signature(_config_file())
    except Exception:
        return False
    with _store_lock:
        if _current is not None and signature == _signature:
            return False
        seen = _signature
    loaded, signature = _load_guarded()
    with _store_lock:
        # A save that landed meanwhile installed newer values than this read.
        if _signature != seen:
            return False
        # A file that exists but cannot be read now (half-written, I/O error)
        # keeps the current values: falling back to the environment could
        # shorten the retention and delete data. The next refresh retries.
        if loaded is None:
            return False
        changed = loaded != _current
        _current, _signature = loaded, signature
    if changed:
        _notify(loaded)
    return changed


def add_config_listener(listener: Callable[[ObservabilityConfig], None]) -> None:
    with _store_lock:
        if listener not in _listeners:
            _listeners.append(listener)


def reset_config_cache() -> None:
    """Forget the cached configuration so the next read reloads it."""
    global _current, _signature
    with _store_lock:
        _current, _signature = None, None


def _write_json_atomic(path: Path, payload: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name("{}.{}.tmp".format(path.name, uuid.uuid4().hex))
    try:
        with open(temporary, "w", encoding="utf-8") as stream:
            stream.write(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        if temporary.exists():
            temporary.unlink()
