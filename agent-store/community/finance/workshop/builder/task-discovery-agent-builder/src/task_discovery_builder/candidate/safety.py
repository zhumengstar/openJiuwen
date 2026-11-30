"""Candidate path and public-data safety gates."""

from __future__ import annotations

import re
from pathlib import PurePosixPath, PureWindowsPath
from typing import Any

from finance_builder_base.contracts import sanitize_public_text
from pydantic import BaseModel


_FORBIDDEN_KEY = re.compile(
    r"(?i)(?:^|[_-])(secret|password|token|api[_-]?key|private[_-]?key|"
    r"certificate|endpoint|url|host[_-]?path|env[_-]?value)(?:$|[_-])"
)
_CREDENTIAL_ASSIGNMENT = re.compile(
    r"(?i)(authorization|api[_-]?key|access[_-]?token|password|secret)\s*[:=]"
)
_NETWORK_LOCATION = re.compile(r"(?i)(?:https?|wss?|ftp)://|\blocalhost\b|\b127\.0\.0\.1\b|\b0\.0\.0\.0\b")
_WINDOWS_PATH = re.compile(r"^[A-Za-z]:[\\/]")


class CandidateSafetyError(ValueError):
    def __init__(self, code: str, message: str) -> None:
        self.code = code
        self.public_message = sanitize_public_text(message)
        super().__init__(self.public_message)


def safe_relative_path(value: str) -> str:
    normalized = value.replace("\\", "/").strip()
    path = PurePosixPath(normalized)
    if not normalized or normalized.startswith("/") or PureWindowsPath(value).is_absolute():
        raise CandidateSafetyError("candidate.path_unsafe", "unsafe package path")
    if ".." in path.parts or "." in path.parts or any(not part for part in path.parts):
        raise CandidateSafetyError("candidate.path_unsafe", "unsafe package path")
    return path.as_posix()


def _walk(value: Any, path: str = "$") -> None:
    if isinstance(value, BaseModel):
        _walk(value.model_dump(mode="json", exclude_none=False), path)
        return
    if isinstance(value, dict):
        for key, item in value.items():
            key_text = str(key)
            if _FORBIDDEN_KEY.search(key_text):
                raise CandidateSafetyError(
                    "candidate.forbidden_field", f"forbidden Candidate field at {path}"
                )
            _walk(item, f"{path}.{key_text}")
        return
    if isinstance(value, (list, tuple)):
        for index, item in enumerate(value):
            _walk(item, f"{path}[{index}]")
        return
    if isinstance(value, str):
        if _CREDENTIAL_ASSIGNMENT.search(value):
            raise CandidateSafetyError(
                "candidate.credential_material", f"credential material at {path}"
            )
        if _NETWORK_LOCATION.search(value):
            raise CandidateSafetyError(
                "candidate.physical_endpoint", f"physical endpoint at {path}"
            )
        parts = PurePosixPath(value).parts
        host_directory = len(parts) >= 2 and parts[0] == "/" and parts[1] in {"home", "Users", "tmp", "var"}
        if _WINDOWS_PATH.match(value) or host_directory or value.startswith("\\\\"):
            raise CandidateSafetyError(
                "candidate.host_path", f"host path at {path}"
            )


def validate_public_safe(value: Any) -> None:
    _walk(value)
