"""调用作用域的受信根上下文（评审 Major 1 修复）。

此前受信工作区根经进程级环境变量 ``DEVELOPER_WORKSPACE_ROOT`` 传递：同一
Developer 进程并发服务多个 Builder Session 时互相覆写（业务调用的多轮
LLM/工具往返窗口长达数十秒），调用后也不恢复，`/query` 路径还会静默复用
上一会话残留的根值——存在并发竞态与跨会话串档。

本模块以 ``contextvars.ContextVar`` 承载每次业务调用作用域内的受信根：
绑定层在调用前进入作用域、调用结束复位；Skill 侧只读当前作用域的根，
缺失即显式拒绝（fail closed），不回落到环境残留或进程 cwd。

``DEVELOPER_TEMPLATE_ROOT`` 保持环境变量形态：模板根是进程级常量
（入口装配期一次性设置，不含会话态），无并发覆写问题。
"""

from __future__ import annotations

from collections.abc import Iterator
from contextlib import contextmanager
from contextvars import ContextVar
from pathlib import Path

#: 工作区引用（``@workspace:<相对路径>``）的单文件大小上限（字节）。
#: 357 条菜单意图清单实测约 60KB，上限留足余量又防止超大文件进入业务上下文。
WORKSPACE_REFERENCE_MAX_BYTES = 1024 * 1024

#: 受信工作区根的调用作用域载体（None 表示当前调用没有受信工作区）。
_workspace_root: ContextVar[Path | None] = ContextVar("developer_trusted_workspace_root", default=None)


class TrustedWorkspaceRootMissing(RuntimeError):
    """当前调用作用域内没有受信工作区根：显式拒绝，不回落旧值/cwd。"""


def trusted_workspace_root() -> Path:
    """读取当前调用作用域的受信工作区根；缺失显式报错（fail closed）。"""
    root = _workspace_root.get()
    if root is None:
        raise TrustedWorkspaceRootMissing(
            "workspace reference requires the per-call trusted workspace root "
            "(this call was not made through a workspace-bound entry)"
        )
    return root


@contextmanager
def scoped_workspace_root(root: Path) -> Iterator[Path]:
    """在当前调用作用域内登记受信工作区根，退出时复位（不污染其它调用）。"""
    token = _workspace_root.set(root)
    try:
        yield root
    finally:
        _workspace_root.reset(token)
