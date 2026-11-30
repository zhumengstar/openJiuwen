# coding: utf-8

"""扩展点装配门面：组合发现与加载（Feat-Func-000b §4.1）。

**不新增任何职责**——只把「发现 → 选取 → 加载」三步串起来。
需要单独使用其中一步的宿主（例如只想列出已安装实现做诊断），直接用发现器。
"""
from __future__ import annotations

from typing import Optional

from agent_runtime.bootstrap.discovery import ExtensionDiscoverer, ExtensionEntry
from agent_runtime.bootstrap.loading import ExtensionLoader


class ExtensionRegistry:
    """门面：把发现、选取、加载三步串起来。

    **不新增任何职责**。需要单独使用其中一步的宿主（例如只想列出已安装实现做诊断），
    直接用发现器。
    """

    def __init__(
        self,
        discoverer: Optional[ExtensionDiscoverer] = None,
        loader: Optional[ExtensionLoader] = None,
    ) -> None:
        self._discoverer = discoverer or ExtensionDiscoverer()
        self._loader = loader or ExtensionLoader()

    def resolve(self, extension_point: str, *, name: Optional[str] = None) -> object:
        """选取并加载，返回可用实例。

        **两步的异常都不吞**：选不出抛「未找到」、装不上抛「加载失败」——
        调用方据类型就能区分是「没装这个适配件」还是「装了但坏了」，
        那是两种完全不同的处置。
        """
        entry = self._discoverer.select(extension_point, name=name)
        return self._loader.load(entry)

    def load(self, entry: ExtensionEntry) -> object:
        """只做第三步：加载调用方已选定的条目，装不上照样抛「加载失败」。

        给选取规则与通用的「优先级、名字、来源」不同的扩展点用，如客户存储实现按名字选。
        """
        return self._loader.load(entry)

    def discover(self, extension_point: str) -> list[ExtensionEntry]:
        """列出已安装实现，供诊断用。不加载。"""
        return self._discoverer.discover(extension_point)
