"""Filesystem containment and copy primitives for Builder artifacts."""

from __future__ import annotations

from pathlib import Path

from finance_builder_base.runtime import (
    UnsafeWorkspacePath,
    copy_directory_tree,
    require_path_within,
    resolve_directory,
)
from finance_builder_base.runtime import (
    io_path as io_path,
)


class UnsafePathError(ValueError):
    """Compatibility error for existing Scheduling callers."""

    def __init__(self, message: str, *, code: str = "workspace.invalid_path") -> None:
        super().__init__(message)
        self.code = code


def _translate(exc: UnsafeWorkspacePath) -> UnsafePathError:
    return UnsafePathError(exc.message, code=exc.code)


def resolved_directory(path: str | Path, *, must_exist: bool = True) -> Path:
    try:
        return resolve_directory(path, must_exist=must_exist)
    except UnsafeWorkspacePath as exc:
        if exc.code == "workspace.path_unavailable":
            raise UnsafePathError("directory is missing or unavailable") from exc
        raise _translate(exc) from exc


def require_within(path: Path, root: Path) -> Path:
    try:
        return require_path_within(path, root)
    except UnsafeWorkspacePath as exc:
        if exc.code == "workspace.path_outside_root":
            raise UnsafePathError("path leaves authorized root") from exc
        if exc.code == "workspace.path_unavailable":
            raise UnsafePathError("path is unavailable") from exc
        raise _translate(exc) from exc


def copy_solution_tree(source: Path, destination: Path) -> None:
    """Copy a solution without following symlinks or copying transient state."""

    try:
        copy_directory_tree(
            source.parent,
            source.name,
            destination.parent,
            destination.name,
        )
    except UnsafeWorkspacePath as exc:
        if exc.code == "workspace.target_exists":
            raise FileExistsError(exc.message) from exc
        raise _translate(exc) from exc
