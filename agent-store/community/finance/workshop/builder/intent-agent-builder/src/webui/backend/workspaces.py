"""Session 工作区管理：目录骨架、路径解析、文件树、上传与删除（L2 §6）。

职责边界：本模块承担全部文件系统职责——按后端生成的 ``session_id``
操作 ``{workspace_root}/{session_id}/``；路径解析（§6.2 四步防越界）、
文件树、上传写入、文件删除。调用方（workspace_api）先经 SessionStore
校验会话存在，再调用本模块——不信任任何请求直传路径。

安全约束（L1 §3.4）：对浏览器一律使用工作区相对路径；错误不回显
服务端绝对路径。
"""

from __future__ import annotations

import os
import shutil
from pathlib import Path, PurePosixPath

#: 工作区骨架用途目录（L2 §6.1，新建 Session 时创建，可空）。
SKELETON_DIRS = (
    "requirements",
    "testsets",
    "agents",
    "evaluations",
    "reports",
)


class WorkspaceError(ValueError):
    """工作区操作失败；message 公共安全（不含服务端绝对路径）。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


def normalize_relative_path(relative: str) -> str:
    """归一工作区相对路径（统一 ``/`` 分隔，供 API 响应回显）。"""
    return str(PurePosixPath(relative.replace("\\", "/")))


class WorkspaceManager:
    """按 session_id 管理工作区目录与文件操作。"""

    def __init__(self, *, workspace_root: str) -> None:
        self._root = Path(workspace_root)

    # ---- 会话级 ------------------------------------------------------------

    def workspace_dir(self, session_id: str) -> Path:
        """返回会话工作区目录（相对共享根的 session 子目录）。"""
        return self._root / session_id

    def create_skeleton(self, session_id: str) -> Path:
        """创建会话工作区骨架（§6.1 五个用途目录，可空）。"""
        workspace = self.workspace_dir(session_id)
        for name in SKELETON_DIRS:
            (workspace / name).mkdir(parents=True, exist_ok=True)
        return workspace

    def exists(self, session_id: str) -> bool:
        return self.workspace_dir(session_id).is_dir()

    def remove(self, session_id: str) -> None:
        """删除整个会话工作区目录（独立动作，不级联会话记录）。

        目录不存在时抛 WorkspaceError（调用方回 404），不静默成功。
        """
        workspace = self.workspace_dir(session_id)
        if not workspace.is_dir():
            raise WorkspaceError("session workspace does not exist")
        shutil.rmtree(workspace)

    # ---- 路径解析（§6.2）----------------------------------------------------

    def resolve_path(self, session_id: str, relative: str) -> Path:
        """把工作区相对路径解析为绝对路径；越界一律拒绝。

        四步（L2 §6.2）：统一 ``/`` 分隔 → 拒绝 ``\\0`` 与绝对路径 →
        ``realpath`` 归一 → 要求仍位于工作区之下（含拒绝越界符号链接）。
        失败抛 WorkspaceError；message 不含绝对路径。
        """
        workspace = self.workspace_dir(session_id)
        if "\0" in relative:
            raise WorkspaceError("invalid path")
        # 统一分隔符：Windows 下反斜杠视为分隔符尝试，统一为 "/"。
        normalized = relative.replace("\\", "/")
        pure = PurePosixPath(normalized)
        is_posix_absolute = pure.is_absolute()
        has_drive_prefix = len(normalized) >= 2 and normalized[1] == ":"
        if is_posix_absolute or has_drive_prefix:
            raise WorkspaceError("invalid path")
        candidate = workspace.joinpath(*pure.parts)
        workspace_real = os.path.realpath(workspace)
        candidate_real = os.path.realpath(candidate)
        if candidate_real != workspace_real and not candidate_real.startswith(workspace_real + os.sep):
            raise WorkspaceError("path escapes session workspace")
        return Path(candidate_real)

    # ---- 文件树（VER-002）----------------------------------------------------

    def list_tree(self, session_id: str) -> list[dict]:
        """当前 Session 工作区文件树（相对路径 + is_dir，仅此 Session）。"""
        workspace = self.workspace_dir(session_id)
        if not workspace.is_dir():
            raise WorkspaceError("session workspace does not exist")
        workspace_real = os.path.realpath(workspace)
        entries: list[dict] = []
        for current, dirs, files in os.walk(workspace_real):
            dirs.sort()
            files.sort()
            current_real = os.path.realpath(current)
            rel_dir = (
                ""
                if current_real == workspace_real
                else os.path.relpath(current_real, workspace_real).replace(os.sep, "/")
            )
            for name in dirs:
                rel = f"{rel_dir}/{name}" if rel_dir else name
                entries.append({"path": rel, "type": "dir"})
            for name in files:
                rel = f"{rel_dir}/{name}" if rel_dir else name
                entries.append({"path": rel, "type": "file"})
        return entries

    # ---- 上传（US-003 / VER-005）---------------------------------------------

    def prepare_write_target(self, session_id: str, relative: str) -> Path:
        """校验上传目标（越界/目录拒绝）并创建父目录，返回绝对路径。

        供 API 层分块流式写盘（大文件不整读入内存）；路径安全校验
        （§6.2 四步防越界）全部收敛在本模块。返回的绝对路径只供
        服务端写盘，绝不进入任何响应或错误信息。
        """
        target = self.resolve_path(session_id, relative)
        if target.is_dir():
            raise WorkspaceError("target is a directory")
        target.parent.mkdir(parents=True, exist_ok=True)
        return target

    def write_file(self, session_id: str, relative: str, data: bytes) -> str:
        """把上传字节写入当前 Session 的相对路径，返回该相对路径。

        目标目录不存在时自动创建（含用途目录，如 ``requirements/``）；
        路径经 ``resolve_path`` 校验，越界拒绝。同名文件覆盖。
        """
        target = self.prepare_write_target(session_id, relative)
        target.write_bytes(data)
        return normalize_relative_path(relative)

    # ---- 下载 / 删除（VER-004）-----------------------------------------------

    def read_file(self, session_id: str, relative: str) -> Path:
        """校验并返回可下载文件路径（必须存在且为文件）。"""
        target = self.resolve_path(session_id, relative)
        if not target.is_file():
            raise WorkspaceError("file not found")
        return target

    def delete_file(self, session_id: str, relative: str) -> None:
        """删除工作区文件；目录不可删（VER-004，破坏性操作由 API 层强制 confirm）。"""
        target = self.resolve_path(session_id, relative)
        if not target.exists():
            raise WorkspaceError("file not found")
        if target.is_dir():
            raise WorkspaceError("directories cannot be deleted")
        target.unlink()
