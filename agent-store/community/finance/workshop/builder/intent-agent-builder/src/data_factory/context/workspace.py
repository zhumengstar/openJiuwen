"""WorkspaceManager for Data Factory Agent (L2 §8.1, §8.2).

FEAT-011: Manages workspace file writing with boundary enforcement, semantic
directory isolation, and overwrite-on-rerun policy.

Path model: workspace_root is the multi-session parent root. Session isolation
is via session_root = {workspace_root}/{session_id}/. Public paths are relative
to session_root (no session_id prefix).

Semantic directories (L2 §8.1):
  - testsets/  → main datasets, train/val/test splits, stage reports
  - inputs/    → File Part temporary files

NOT written: requirements/, agents/ (other Agents' semantic directories).
"""

from __future__ import annotations

import json
import logging
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from data_factory.deployment_config import DeploymentConfig

logger = logging.getLogger(__name__)

# Allowed semantic directories for writing (L2 §8.1)
ALLOWED_WRITE_DIRS = frozenset({"testsets", "inputs"})


def _validate_session_id(session_id: str) -> str:
    """Validate session_id as a safe token (defense-in-depth).

    Rejects path separators, '..', and null bytes that could escape the
    session workspace root via ``parent / session_id``.
    """
    sid = str(session_id or "").strip()
    if not sid:
        raise ValueError("session_id must be a non-empty token")
    contains_forbidden_token = any(token in sid for token in ("\x00", "..", "/", "\\"))
    if contains_forbidden_token:
        raise ValueError("session_id must not contain path separators, '..', or null bytes")
    return sid


class PathBoundaryError(ValueError):
    """Raised when a path escapes the session_root boundary."""


@dataclass
class WorkspaceContext:
    """Session-bound view over WorkspaceManager (local helper, not public SPI).

    Public Workspace Context is the relative-locator object in
    ``runtime_workspace`` / ``finance_builder_base.core``. Trusted absolute
    roots are received via ``TrustedBuilderContext`` (Runtime FEAT-002).
    """

    manager: WorkspaceManager
    session_id: str

    # ── convenience properties ──────────────────────────────────────────

    @property
    def workspace_root(self) -> Path:
        return self.manager.workspace_root

    @property
    def session_root(self) -> Path:
        return self.manager.session_root(self.session_id)

    @property
    def testsets_dir(self) -> Path:
        return self.manager.testsets_dir(self.session_id)

    @property
    def inputs_dir(self) -> Path:
        return self.manager.inputs_dir(self.session_id)

    # ── delegate methods ─────────────────────────────────────────────────

    def write_artifact(self, filename: str, data: bytes) -> str:
        return self.manager.write_artifact(self.session_id, filename, data)

    def write_json_artifact(self, filename: str, data: dict[str, Any]) -> str:
        return self.manager.write_json_artifact(self.session_id, filename, data)

    def write_file_part(self, filename: str, data: bytes) -> str:
        return self.manager.write_file_part(self.session_id, filename, data)

    def validate_path(self, path: str) -> bool:
        return self.manager.validate_path(self.session_id, path)

    def resolve_path(self, path: str) -> Path:
        return self.manager.resolve_path(self.session_id, path)

    def read_file(self, path: str) -> bytes:
        return self.manager.read_file(self.session_id, path)

    def file_exists(self, path: str) -> bool:
        return self.manager.file_exists(self.session_id, path)

    def list_dir(self, subdir: str = "") -> list[str]:
        return self.manager.list_dir(self.session_id, subdir)


class WorkspaceManager:
    """Manages session-scoped workspace directories and file I/O (L2 §8.1, §8.2)."""

    def __init__(self, config: DeploymentConfig) -> None:
        ws_root = config.workspace.root
        if not ws_root:
            raise ValueError("workspace.root is required in deployment config")
        self.workspace_root = Path(ws_root).resolve()
        self._session_parents: dict[str, Path] = {}
        self._session_dirs: dict[str, Path] = {}

    def bind_session(self, session_id: str, injected_root: str) -> Path:
        """Bind a host root for one session (L1 §5.5 / Runtime FEAT-002).

        - Shared parent: ``injected_root`` is multi-session; session dir is
          ``{parent}/{session_id}/``.
        - Trusted W1: last path component is already ``session_id`` (WebUI
          session workspace); use it as ``session_root`` without nesting.
        """
        _validate_session_id(session_id)
        if not str(injected_root or "").strip():
            raise ValueError("session_id and injected workspace root are required")
        path = Path(injected_root).resolve()
        if path.name == session_id:
            self._session_dirs[session_id] = path
            self._session_parents.pop(session_id, None)
            return path
        self._session_parents[session_id] = path
        self._session_dirs.pop(session_id, None)
        return path / session_id

    # ── public API ──────────────────────────────────────────────────────────

    def session_root(self, session_id: str) -> Path:
        """Return the session-scoped root directory.

        Validates session_id to prevent path traversal (defense-in-depth).
        """
        _validate_session_id(session_id)
        bound = self._session_dirs.get(session_id)
        if bound is not None:
            return bound
        parent = self._session_parents.get(session_id, self.workspace_root)
        return parent / session_id

    def testsets_dir(self, session_id: str) -> Path:
        """Ensure testsets/ directory exists and return it."""
        d = self.session_root(session_id) / "testsets"
        d.mkdir(parents=True, exist_ok=True)
        return d

    def inputs_dir(self, session_id: str) -> Path:
        """Ensure inputs/ directory exists and return it."""
        d = self.session_root(session_id) / "inputs"
        d.mkdir(parents=True, exist_ok=True)
        return d

    def write_artifact(self, session_id: str, filename: str, data: bytes) -> str:
        """Write artifact data to testsets/ and return workspace-relative path.

        Overwrites existing files (no version suffix). Returns a path relative
        to session_root (e.g. "testsets/main_dataset.xlsx").

        Raises PathBoundaryError if filename attempts to escape testsets/.
        """
        self._enforce_semantic_dir(filename, "testsets")
        d = self.testsets_dir(session_id)
        safe = self._safe_basename(filename)
        filepath = d / safe
        filepath.write_bytes(data)
        rel = filepath.relative_to(self.session_root(session_id))
        logger.info("Artifact written: %s", rel)
        return str(rel).replace("\\", "/")

    def write_json_artifact(self, session_id: str, filename: str, data: dict[str, Any]) -> str:
        """Write JSON artifact to testsets/ and return workspace-relative path."""
        self._enforce_semantic_dir(filename, "testsets")
        d = self.testsets_dir(session_id)
        safe = self._safe_basename(filename)
        filepath = d / safe
        filepath.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
        rel = filepath.relative_to(self.session_root(session_id))
        logger.info("JSON artifact written: %s", rel)
        return str(rel).replace("\\", "/")

    def write_file_part(self, session_id: str, filename: str, data: bytes) -> str:
        """Write a File Part to inputs/ and return workspace-relative path.

        Returns a path relative to session_root (e.g. "inputs/sample.xlsx").
        File Parts are written to inputs/ only, never to testsets/.
        """
        self._enforce_semantic_dir(filename, "inputs")
        d = self.inputs_dir(session_id)
        safe = self._safe_basename(filename)
        filepath = d / safe
        filepath.write_bytes(data)
        rel = filepath.relative_to(self.session_root(session_id))
        logger.info("File part written: %s", rel)
        return str(rel).replace("\\", "/")

    def validate_path(self, session_id: str, path: str) -> bool:
        """Reject boundary-crossing paths (L2 §8.2).

        Returns True if the resolved path stays within session_root.
        Rejects paths with ../, absolute paths, and symlink escapes.
        """
        if not path:
            return False
        # Reject obvious boundary-crossing attempts early
        contains_parent_reference = ".." in path
        has_posix_prefix = path.startswith("/")
        has_windows_prefix = path.startswith("\\")
        if any((contains_parent_reference, has_posix_prefix, has_windows_prefix)):
            return False
        try:
            sroot = self.session_root(session_id)
            resolved = (sroot / path).resolve()
            sroot_resolved = sroot.resolve()
            # Must be within session_root
            if resolved == sroot_resolved or sroot_resolved in resolved.parents:
                return True
            # Symlink check: if the resolved path is a symlink, verify target
            if resolved.is_symlink():
                target = resolved.readlink().resolve()
                return target == sroot_resolved or sroot_resolved in target.parents
            return False
        except (OSError, ValueError):
            return False

    def resolve_path(self, session_id: str, path: str) -> Path:
        """Resolve a workspace-relative path to an absolute path, with boundary check.

        Raises PathBoundaryError if the path escapes session_root.
        Returns absolute path relative to session_root.
        """
        if not self.validate_path(session_id, path):
            raise PathBoundaryError(f"Path boundary violation: {path}")
        return (self.session_root(session_id) / path).resolve()

    def read_file(self, session_id: str, path: str) -> bytes:
        """Read a file from the workspace, with boundary check.

        Raises PathBoundaryError if the path escapes session_root.
        """
        abs_path = self.resolve_path(session_id, path)
        if not abs_path.is_file():
            raise FileNotFoundError(f"File not found: {path}")
        return abs_path.read_bytes()

    def file_exists(self, session_id: str, path: str) -> bool:
        """Check if a file exists within the workspace, with boundary check."""
        if not self.validate_path(session_id, path):
            return False
        return self.resolve_path(session_id, path).is_file()

    def list_dir(self, session_id: str, subdir: str = "") -> list[str]:
        """List files in a workspace subdirectory, with boundary check.

        subdir must be one of the allowed semantic directories (testsets, inputs).
        """
        if subdir and subdir not in ALLOWED_WRITE_DIRS:
            raise PathBoundaryError(f"Directory not allowed for listing: {subdir}")
        if subdir == "testsets":
            d = self.testsets_dir(session_id)
        elif subdir == "inputs":
            d = self.inputs_dir(session_id)
        elif not subdir:
            d = self.testsets_dir(session_id)  # default
        else:
            d = self.resolve_path(session_id, subdir)
        if not d.is_dir():
            return []
        return [
            str(p.relative_to(self.session_root(session_id))).replace("\\", "/") for p in d.iterdir() if p.is_file()
        ]

    # ── internal helpers ────────────────────────────────────────────────────

    @staticmethod
    def _safe_basename(filename: str) -> str:
        """Strip any directory components from the filename."""
        return Path(filename).name

    @staticmethod
    def _enforce_semantic_dir(filename: str, expected_dir: str) -> None:
        """Ensure the filename targets only the expected semantic directory.

        Raises PathBoundaryError if the filename tries to escape.
        """
        safe = Path(filename).name
        if safe != filename:
            raise PathBoundaryError(f"Filename must not contain directory components: {filename}")
        if not safe:
            raise PathBoundaryError("Filename must not be empty")
