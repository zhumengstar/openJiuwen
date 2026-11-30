# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Shared validation and error classification for script process results.

The sandbox/local process runner is one implementation, but its *result* is
consumed by two entries (the agent tool and the direct/deterministic branch).
Keeping exit-code handling, output limits, and public-error extraction here
means both entries agree on what counts as a script failure.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from typing import Any, Mapping, Optional, Sequence

SCRIPT_EXECUTION_INTERNAL_ERROR = "Error: Script execution failed due to an internal error."

# Every classified failure carries one of these codes.  ``ScriptRunResult``
# stores the code, and ``is_error`` is derived from "a code is present", so no
# caller has to re-read the output text to decide whether a run failed.
SCRIPT_ERROR_CODE_FAILED = "EXECUTE_SCRIPT_FAILED"
SCRIPT_ERROR_CODE_ERROR = "EXECUTE_SCRIPT_ERROR"
SCRIPT_ERROR_CODE_INVALID_ARGUMENTS = "EXECUTE_SCRIPT_INVALID_ARGUMENTS"
SCRIPT_ERROR_CODE_MISSING_ARGUMENTS = "EXECUTE_SCRIPT_MISSING_ARGUMENTS"
SCRIPT_ERROR_CODE_SANDBOX_UNAVAILABLE = "EXECUTE_SCRIPT_SANDBOX_UNAVAILABLE"

PUBLIC_SCRIPT_ERROR_PREFIX = "ONTO_PUBLIC_ERROR:"
_PUBLIC_SCRIPT_ERROR_CODE_PATTERN = re.compile(r"^[A-Z][A-Z0-9_]{0,63}$")
_PUBLIC_SCRIPT_STDOUT_ERROR_CODE_PATTERN = re.compile(r"^[A-Za-z][A-Za-z0-9_]{0,63}$")
_PUBLIC_SCRIPT_STDOUT_ERROR_KEYS = frozenset({"error_code", "message", "details"})
PUBLIC_SCRIPT_ERROR_MESSAGE_MAX_LENGTH = 240
_PUBLIC_ARGPARSE_ERROR_PATTERN = re.compile(
    r"^argument\s+(?P<option>--[A-Za-z0-9][A-Za-z0-9_-]{0,63}):\s+"
    r"invalid\s+(?P<value_type>[A-Za-z][A-Za-z0-9_-]{0,31})\s+value:\s*",
    re.IGNORECASE,
)
_PUBLIC_PYTHON_EXCEPTION_TYPES = frozenset(
    {
        "AssertionError",
        "AttributeError",
        "ConnectionError",
        "FileNotFoundError",
        "ImportError",
        "KeyError",
        "LookupError",
        "MemoryError",
        "ModuleNotFoundError",
        "OSError",
        "PermissionError",
        "RecursionError",
        "RuntimeError",
        "TimeoutError",
        "TypeError",
        "ValueError",
        "ZeroDivisionError",
    }
)

# Error prefixes that are terminal for a deterministic request: the agent must
# not retry the same operation or invent a calculated conclusion.
EXECUTE_SCRIPT_TERMINAL_PREFIXES: Sequence[str] = (
    "Error: deterministic_operation_protected",
    "Error: deterministic_operation_protection_unavailable",
    "Error: Sandbox ",
    "Error: Script execution ",
    "Error: Script stdout ",
    "Error: Script stderr ",
    "Error: Script exited with code ",
)


@dataclass(frozen=True)
class ScriptOutputStatus:
    """Classification of a rendered script output string."""

    is_error: bool
    terminal: bool
    error_code: Optional[str] = None


def classify_script_output(
    content: Any,
    *,
    extra_terminal_prefixes: Sequence[str] = (),
) -> ScriptOutputStatus:
    """Classify a *rendered* script result without changing its payload.

    This is the single place that turns output text into an error verdict.  The
    process core applies it once to its own failure text; entries that only see
    a rendered message (for example a tool outcome) call it directly.  A
    classified error always carries a non-``None`` ``error_code``.
    """
    normalized = " ".join(str(content or "").split())
    if not normalized.lower().startswith("error:"):
        return ScriptOutputStatus(is_error=False, terminal=False, error_code=None)
    prefixes = tuple(EXECUTE_SCRIPT_TERMINAL_PREFIXES) + tuple(extra_terminal_prefixes)
    if normalized.startswith(prefixes):
        return ScriptOutputStatus(
            is_error=True,
            terminal=True,
            error_code=_terminal_error_code(normalized),
        )
    return ScriptOutputStatus(
        is_error=True,
        terminal=False,
        error_code=SCRIPT_ERROR_CODE_ERROR,
    )


def _terminal_error_code(normalized: str) -> str:
    """Map a terminal error message onto its public code."""
    if normalized.startswith("Error: Sandbox "):
        return SCRIPT_ERROR_CODE_SANDBOX_UNAVAILABLE
    return SCRIPT_ERROR_CODE_FAILED


def combine_process_output(*, stdout: str, stderr: str) -> str:
    if stdout and stderr:
        return "STDOUT:\n{}\n\nSTDERR:\n{}".format(stdout, stderr)
    if stdout:
        return stdout
    if stderr:
        return stderr
    return ""


def extract_public_script_error(stderr: str) -> Optional[str]:
    """Read the script's explicit, bounded public error contract."""
    for raw_line in str(stderr or "").splitlines():
        line = raw_line.strip()
        if not line.startswith(PUBLIC_SCRIPT_ERROR_PREFIX):
            continue
        serialized = line[len(PUBLIC_SCRIPT_ERROR_PREFIX) :].strip()
        try:
            payload = json.loads(serialized)
        except (TypeError, ValueError):
            continue
        if not isinstance(payload, Mapping):
            continue
        code = str(payload.get("code") or "").strip()
        message = payload.get("message")
        if not _PUBLIC_SCRIPT_ERROR_CODE_PATTERN.fullmatch(code):
            continue
        if not isinstance(message, str):
            continue
        normalized_message = " ".join(message.split())[:PUBLIC_SCRIPT_ERROR_MESSAGE_MAX_LENGTH].strip()
        return "[{}]{}".format(
            code,
            " {}".format(normalized_message) if normalized_message else "",
        )
    return None


def extract_public_script_stdout_error(stdout: str) -> Optional[str]:
    """Read the deterministic runtime's strict JSON error envelope.

    Arbitrary failed-process stdout remains private.  Only one complete document
    with the generated runtime's bounded JSON shape is accepted, and ``details``
    is deliberately ignored so exception diagnostics cannot become public output.
    """
    serialized = str(stdout or "").strip()
    if not serialized:
        return None
    try:
        payload = json.loads(serialized)
    except (TypeError, ValueError):
        return None
    if not isinstance(payload, Mapping):
        return None
    if not {"error_code", "message"}.issubset(payload):
        return None
    if not set(payload).issubset(_PUBLIC_SCRIPT_STDOUT_ERROR_KEYS):
        return None
    raw_code = payload.get("error_code")
    message = payload.get("message")
    if not isinstance(raw_code, str) or not isinstance(message, str):
        return None
    code = raw_code.strip()
    if not _PUBLIC_SCRIPT_STDOUT_ERROR_CODE_PATTERN.fullmatch(code):
        return None
    normalized_code = code.upper()
    if not _PUBLIC_SCRIPT_ERROR_CODE_PATTERN.fullmatch(normalized_code):
        return None
    normalized_message = " ".join(message.split())[:PUBLIC_SCRIPT_ERROR_MESSAGE_MAX_LENGTH].strip()
    return "[{}]{}".format(
        normalized_code,
        " {}".format(normalized_message) if normalized_message else "",
    )


def extract_public_argparse_error(stderr: str) -> Optional[str]:
    """Expose the safe, structural part of an argparse conversion error.

    Argparse includes the supplied value in its diagnostic.  That value can be
    sensitive, so only the option name and expected type are returned.
    """
    for raw_line in str(stderr or "").splitlines():
        line = raw_line.strip()
        if ": error: " in line:
            line = line.split(": error: ", 1)[1].strip()
        match = _PUBLIC_ARGPARSE_ERROR_PATTERN.match(line)
        if match is None:
            continue
        option = match.group("option")
        value_type = match.group("value_type").lower()
        return "[SCRIPT_ARGUMENT_ERROR] argument {}: invalid {} value.".format(option, value_type)
    return None


def extract_public_python_exception_type(stderr: str) -> Optional[str]:
    """Expose only a safe exception class from a standard Python traceback."""
    lines = [line.strip() for line in str(stderr or "").splitlines() if line.strip()]
    if not lines or not any(line.startswith("Traceback (") for line in lines):
        return None
    match = re.match(
        r"^(?:[A-Za-z_][A-Za-z0-9_]*\.)*(?P<name>[A-Za-z_][A-Za-z0-9_]*)(?::|$)",
        lines[-1],
    )
    if match is None:
        return None
    exception_name = match.group("name")
    if exception_name not in _PUBLIC_PYTHON_EXCEPTION_TYPES:
        return None
    return "[SCRIPT_RUNTIME_ERROR] Python {}.".format(exception_name)
