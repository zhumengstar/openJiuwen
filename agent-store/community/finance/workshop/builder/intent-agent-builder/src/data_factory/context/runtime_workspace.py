"""Builder Workspace Context consumer (Runtime FEAT-002 / finance base).

Aligned with ``agent-store-builder-dev-wo-fork/finance``:

- Public ``WorkspaceContext`` exchanges a **relative** locator only
  (``finance_builder_base.core.WorkspaceContext`` shape).
- Host absolute ``workspace_root`` stays in-process
  (``TrustedBuilderContext``); it must come from a trusted caller
  (WebUI backend / Orchestrator), never from Agent Message Data Part.
- A2A binding is primarily ``contextId = builder_session_id``. Cross-process
  agents resolve files as ``{deployment.workspace.root}/{session_id}/...``
  on the shared local filesystem. Absolute roots are not required in A2A
  metadata.
"""

from __future__ import annotations

import logging
from dataclasses import dataclass
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Any

from finance_builder_base.contracts import ResourceRef
from finance_builder_base.core import WorkspaceContext
from finance_builder_base.runtime import UnsafeWorkspacePath, resolve_directory

logger = logging.getLogger(__name__)

TRUSTED_SOURCE_WEBUI_BACKEND = "webui-backend"
TRUSTED_SOURCE_ORCHESTRATOR = "orchestrator"
TRUSTED_SOURCES: frozenset[str] = frozenset({TRUSTED_SOURCE_WEBUI_BACKEND, TRUSTED_SOURCE_ORCHESTRATOR})

_SOURCE_KEYS = ("source", "builder_context_source", "context_source")
_ROOT_KEYS = ("workspace_root", "workspaceRoot")


class TrustedContextError(ValueError):
    """Trusted Builder Context rejected; message must stay public-safe."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass(frozen=True)
class PublicWorkspaceContext:
    """Public Workspace Context (relative locator only; no host absolute path)."""

    session_id: str
    workspace_locator: str = "."
    default_subdirectory: str | None = "testsets"

    def to_dict(self) -> dict[str, Any]:
        return {
            "session_id": self.session_id,
            "workspace": {
                "kind": "workspace-path",
                "locator": self.workspace_locator,
            },
            "default_subdirectory": self.default_subdirectory,
        }


@dataclass(frozen=True)
class TrustedBuilderContext:
    """In-process trusted inject from WebUI / Orchestrator (Runtime FEAT-002).

    ``workspace_root`` is the host-side session workspace (W1), already created
    by WebUI. It must never appear in public messages, logs, or reports.
    """

    session_id: str
    workspace_root: str
    source: str

    def public_workspace_context(self) -> PublicWorkspaceContext:
        return PublicWorkspaceContext(
            session_id=self.session_id,
            workspace_locator=".",
            default_subdirectory="testsets",
        )

    def workspace_root_path(self) -> Path:
        return Path(self.workspace_root)


def _is_absolute(path: str) -> bool:
    return PurePosixPath(path).is_absolute() or PureWindowsPath(path).is_absolute()


def receive_builder_context(
    *,
    session_id: str,
    workspace_root: str,
    source: str,
) -> TrustedBuilderContext:
    """Validate trusted Builder Context (mirror of Runtime FEAT-002 adapter)."""
    sid = str(session_id or "").strip()
    is_empty_session = not sid
    contains_posix_separator = "/" in sid
    contains_windows_separator = "\\" in sid
    if any((is_empty_session, contains_posix_separator, contains_windows_separator)):
        raise TrustedContextError(
            "context.invalid_session_id",
            "session_id must be a non-empty token without path separators",
        )
    if source not in TRUSTED_SOURCES:
        raise TrustedContextError(
            "context.untrusted_source",
            "builder context source is not a trusted caller",
        )
    root = str(workspace_root or "").strip()
    if not root or not _is_absolute(root):
        raise TrustedContextError(
            "context.workspace_not_absolute",
            "workspace root from the trusted caller must be an absolute path",
        )
    try:
        root_path = resolve_directory(root)
    except UnsafeWorkspacePath as exc:
        raise TrustedContextError(
            "context.workspace_unusable",
            "workspace root does not exist or is not a directory",
        ) from exc
    return TrustedBuilderContext(
        session_id=sid,
        workspace_root=str(root_path),
        source=source,
    )


def finance_builder_workspace_context(session_id: str) -> WorkspaceContext:
    """Build the required finance Builder workspace contract."""

    return WorkspaceContext(
        session_id=session_id,
        workspace=ResourceRef.model_validate({"kind": "workspace-path", "locator": "."}),
        default_subdirectory="testsets",
    )


def read_openjiuwen_workspace() -> str | None:
    """Same-process Runtime CWD workspace (``init_cwd`` / ``get_workspace``)."""
    try:
        from openjiuwen.core.sys_operation.cwd import get_team_workspace, get_workspace
    except ImportError:
        return None
    for getter in (get_workspace, get_team_workspace):
        try:
            value = getter()
        except Exception:  # noqa: BLE001
            logger.debug("openjiuwen workspace getter failed", exc_info=True)
            continue
        if value:
            return str(value)
    return None


def publish_openjiuwen_workspace(workspace_root: str, *, session_id: str | None = None) -> None:
    """Publish an in-process workspace root onto Runtime CWD ContextVar."""
    root = str(Path(workspace_root).resolve())
    cwd = str(Path(root) / session_id) if session_id else root
    try:
        from openjiuwen.core.sys_operation.cwd import init_cwd
    except ImportError:
        return
    try:
        init_cwd(cwd, project_root=root, workspace=root)
    except Exception:  # noqa: BLE001
        logger.debug("init_cwd failed for session %s", session_id, exc_info=True)


def extract_trusted_builder_context(
    request: dict[str, Any] | None,
    *,
    session_id: str | None = None,
) -> TrustedBuilderContext | None:
    """Extract TrustedBuilderContext from a request when source is trusted.

    .. deprecated:: Security
        This function reads ``source`` and ``workspace_root`` from the request
        body itself, which any cross-process caller can forge. It must NOT be
        used for A2A / cross-process trust decisions. Same-process callers
        (WebUI backend / Orchestrator) should call
        ``agent.apply_trusted_builder_context()`` directly instead.

    Bare ``metadata.workspace_root`` without a trusted ``source`` is ignored
    (matches Runtime FEAT-002: absolute paths in ordinary Agent messages are
    not trusted input).
    """
    if not isinstance(request, dict):
        return None
    metadata = request.get("metadata") if isinstance(request.get("metadata"), dict) else {}
    nested = request.get("builder_context") or request.get("workspace_context")
    if not isinstance(nested, dict):
        nested = (
            metadata.get("builder_context") or metadata.get("workspace_context") if isinstance(metadata, dict) else None
        )
    bags: list[dict[str, Any]] = [request]
    if isinstance(metadata, dict):
        bags.append(metadata)
    if isinstance(nested, dict):
        bags.append(nested)

    source: str | None = None
    root: str | None = None
    sid = str(session_id or "").strip() or None
    for bag in bags:
        for key in _SOURCE_KEYS:
            value = bag.get(key)
            if isinstance(value, str) and value.strip():
                source = value.strip()
                break
        for key in _ROOT_KEYS:
            value = bag.get(key)
            if isinstance(value, str) and value.strip():
                root = value.strip()
                break
        if sid is None:
            for key in ("session_id", "sessionId", "contextId", "context_id"):
                value = bag.get(key)
                if isinstance(value, str) and value.strip():
                    sid = value.strip()
                    break

    has_trusted_source = source in TRUSTED_SOURCES
    has_complete_context = bool(source and root and sid)
    if not has_complete_context or not has_trusted_source:
        return None
    try:
        return receive_builder_context(session_id=sid, workspace_root=root, source=source)
    except TrustedContextError:
        logger.info("Ignoring invalid trusted builder context on request")
        return None


def bind_request_workspace(
    agent: Any,
    request: dict[str, Any],
    session_id: str,
    *,
    prefer_runtime_cwd: bool = False,
) -> None:
    """Bind agent workspace for one request (FEAT-002 consumer contract).

    Security: Trusted Builder Context (source + absolute workspace_root) is
    **never** extracted from the A2A request body. Any caller can forge those
    fields. Trusted inject is only for same-process callers (WebUI backend /
    Orchestrator) that call ``agent.apply_trusted_builder_context()`` directly.

    For cross-process A2A:
    - ``prefer_runtime_cwd=False``: keep DeploymentConfig shared parent
      and isolate with ``session_id`` (cross-process; ContextVar is invisible).
    - AgentApp (``prefer_runtime_cwd=True``): also honor same-process
      ``get_workspace()`` before YAML.
    """
    if prefer_runtime_cwd:
        agent.bind_session_workspace(session_id)


def extract_workspace_root_from_request(request: dict[str, Any] | None) -> str | None:
    """Trusted absolute session workspace only; bare metadata paths return None."""
    trusted = extract_trusted_builder_context(request)
    return trusted.workspace_root if trusted is not None else None
