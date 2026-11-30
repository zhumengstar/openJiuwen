"""语义目录、相对路径交换与跨 Session 工作区隔离（T002，VER-002/003/004）。

语义（Runtime L1 单机会话工作区约定）：

- 语义目录固定为 ``requirements/``、``testsets/``、``agents/``、
  ``evaluations/``、``reports/``；Agent 默认写入约定目录，可继续创建子目录；
- 对外交换一律使用工作区相对路径（``ResourceRef`` 的 workspace-path
  locator）；同机内部可解析为绝对路径，但解析结果不得写入公共消息、
  普通日志或报告；
- 路径解析复用 base ``resolve_workspace_path``：``..``、绝对路径、越界
  符号链接在进入 Agent 领域处理前拒绝，错误（``UnsafeWorkspacePath``）
  不含宿主绝对路径；
- 每个 Builder Session 一个 ``SessionWorkspace`` 视图：解析始终位于对应
  工作区，双工作区同一相对路径的不同内容互不可见。

Runtime 不创建/删除工作区本身（WebUI 后端职责）；语义目录在既有工作区根
内按需创建。
"""

from __future__ import annotations

from pathlib import Path

from finance_builder_base.contracts import ResourceRef
from finance_builder_base.runtime import resolve_workspace_path
from finance_builder_base.runtime.workspace import UnsafeWorkspacePath

#: 语义目录约定（Runtime L1 固定，首版 additive）。
SEMANTIC_DIRECTORIES: tuple[str, ...] = (
    "requirements",
    "testsets",
    "agents",
    "evaluations",
    "reports",
)


class SessionWorkspace:
    """一个 Builder Session 的工作区视图：语义目录 + 安全解析 + 相对路径交换。

    构造时不创建工作区根——根目录必须由 WebUI 后端预先创建；根缺失即
    ``UnsafeWorkspacePath(workspace.root_missing)``，绝不静默自建。
    """

    def __init__(self, root: str | Path) -> None:
        candidate = Path(root).resolve()
        # 触发现有根校验（不存在/不是目录即抛公共安全错误），不创建。
        resolve_workspace_path(candidate, ".")
        self._root = candidate

    @property
    def root(self) -> Path:
        """宿主侧工作区根（仅进程内使用，不得写入公共消息/日志/报告）。"""
        return self._root

    # ---------------------------------------------------------- 语义目录

    def ensure_semantic_directories(self) -> tuple[str, ...]:
        """在既有工作区根内创建全部语义目录（幂等），返回相对目录名。"""
        for name in SEMANTIC_DIRECTORIES:
            path = self.resolve(name, must_exist=False)
            path.mkdir(parents=True, exist_ok=True)
        return SEMANTIC_DIRECTORIES

    def semantic_file(self, directory: str, name: str) -> str:
        """构造语义目录下的相对文件路径（``directory`` 必须是语义目录之一）。"""
        if directory not in SEMANTIC_DIRECTORIES:
            raise UnsafeWorkspacePath(
                "workspace.unknown_semantic_directory",
                directory,
                "unknown semantic directory",
            )
        relative = f"{directory}/{name}"
        # 只校验不解析落盘：越界/绝对 name 在此拒绝。
        self.resolve(relative, must_exist=False)
        return relative

    # ---------------------------------------------------------- 安全解析

    def resolve(
        self,
        relative_path: str | Path,
        *,
        required_type: str | None = None,
        must_exist: bool = True,
    ) -> Path:
        """把相对路径解析到本工作区内；越界输入在进入领域处理前拒绝。

        返回的绝对路径仅供同机内部 IO 使用；错误不含宿主绝对路径。
        """
        return resolve_workspace_path(
            self._root,
            relative_path,
            required_type=required_type,
            must_exist=must_exist,
        )

    # ------------------------------------------------------ 相对路径交换

    def read_text(self, relative_path: str | Path, *, encoding: str = "utf-8") -> str:
        """读取本工作区内的相对路径文件（不存在/越界即公共安全错误）。"""
        path = self.resolve(relative_path, required_type="file")
        return path.read_text(encoding=encoding)

    def write_text(
        self,
        relative_path: str | Path,
        content: str,
        *,
        encoding: str = "utf-8",
    ) -> ResourceRef:
        """写入本工作区内的相对路径文件，返回公共安全的相对路径引用。"""
        path = self.resolve(relative_path, must_exist=False)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding=encoding)
        return self.resource_ref(relative_path)

    @staticmethod
    def resource_ref(
        self,
        relative_path: str | Path,
        *,
        name: str | None = None,
        media_type: str | None = None,
    ) -> ResourceRef:
        """对外产物引用：只含工作区相对 locator，绝不含宿主绝对路径。"""
        locator = str(relative_path).replace("\\", "/")
        payload: dict[str, str] = {"kind": "workspace-path", "locator": locator}
        if name is not None:
            payload["name"] = name
        if media_type is not None:
            payload["media_type"] = media_type
        # ResourceRef 校验拒绝绝对路径与 ".."，双保险。
        return ResourceRef.model_validate(payload)
