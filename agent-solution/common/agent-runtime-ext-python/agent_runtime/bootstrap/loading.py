# coding: utf-8

"""扩展点加载：导入并实例化（Feat-Func-000b §4.1）。

**这是基座唯一执行第三方代码的地方**。单独成件，使这一事实在类型层面可见
（§10 的代码执行面）。

不校验来源、签名或权限——遵从对标实现的装配路径（§13 已登记为刻意取舍），
由部署方的供应链管理承担。
"""
from __future__ import annotations

import logging
from typing import Any

from agent_runtime.bootstrap.discovery import ExtensionEntry
from agent_runtime.bootstrap.errors import ExtensionLoadError

_logger = logging.getLogger(__name__)


class ExtensionLoader:
    """导入并实例化实现——**基座唯一执行第三方代码的地方**。"""

    @staticmethod
    def load(entry: ExtensionEntry) -> object:
        """加载并实例化条目指向的实现。

        **失败时抛出，不吞掉异常返回空值**——空值会让调用方拿到一个看似成功的结果，
        真正的失败要到第一次使用时才炸，那时已经离出错点很远。

        错误消息里带上条目名与原始异常：装配失败最需要知道的就是「哪个适配件、
        为什么装不上」。
        """
        if entry.loader is None:
            raise ExtensionLoadError(
                f"扩展条目 {entry.name!r} 没有加载入口——它的包元数据声明不完整"
            )
        try:
            loaded = entry.loader()
        except Exception as exc:
            raise ExtensionLoadError(
                f"加载扩展 {entry.name!r}（扩展点 {entry.extension_point!r}）失败："
                f"{type(exc).__name__}: {exc}"
            ) from exc
        return _instantiate(loaded, entry)


def _instantiate(loaded: Any, entry: ExtensionEntry) -> object:
    """把加载结果化为实例。

    入口点指向的可能是类，也可能是已就绪的对象或工厂函数。**是类就实例化**，
    否则原样返回——适配件作者两种写法都常见，强制一种会让另一种在使用时才炸。
    """
    if isinstance(loaded, type):
        try:
            return loaded()
        except Exception as exc:
            raise ExtensionLoadError(
                f"实例化扩展 {entry.name!r} 失败：{type(exc).__name__}: {exc}"
            ) from exc
    return loaded
