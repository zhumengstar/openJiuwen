# coding: utf-8

"""扩展点发现：读包元数据、按名解析、优先级选取（Feat-Func-000b §4.1）。

**本模块不导入任何实现模块**——它只读取声明。这是它与加载器分开的唯一理由：
二者的信任级别不同，把「谁能执行第三方代码」这条边界画在文件之间，
它才不会消失在方法之中。
"""
from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import Any, Callable, Optional

from agent_runtime.bootstrap.errors import ExtensionNotFound

_logger = logging.getLogger(__name__)

#: 入口点分组名前缀。适配件在包元数据里注册到 f"{前缀}.{扩展点名}"。
DEFAULT_GROUP_PREFIX = "openjiuwen.agent_runtime"

#: 未声明优先级时的取值。**数值小者优先**——留出 0–99 给需要压过默认实现的适配件。
DEFAULT_PRIORITY = 100


@dataclass(frozen=True)
class ExtensionEntry:
    """一个已声明但**尚未加载**的扩展点实现。

    `loader` 是延迟加载入口——持有本对象不意味着实现模块已被导入。

    `source` 是入口点声明里的来源标识（入口点的 `value`，形如 `module:attr`；
    判据替身不给时为空串）：同名同优先级的条目按它排，使「谁被采用」不随包安装
    顺序变化——同名的两个插件谁胜出的结果在每台机器上一样可复现。
    """

    name: str
    priority: int = DEFAULT_PRIORITY
    extension_point: str = ""
    loader: Optional[Callable[[], Any]] = field(default=None, repr=False)
    source: str = ""


class ExtensionDiscoverer:
    """只读包元数据，不导入任何实现模块。

    一个实例持有一份发现结果，同进程可多套并存（例如宿主为不同租户装配不同实现）。
    """

    def __init__(self, *, group_prefix: str = DEFAULT_GROUP_PREFIX) -> None:
        self._group_prefix = group_prefix
        self._cache: dict[str, list[ExtensionEntry]] = {}

    def discover(self, extension_point: str) -> list[ExtensionEntry]:
        """发现某扩展点下全部已安装实现。

        返回按优先级升序排好的条目列表；未声明优先级者取默认值。

        **单条读取失败只跳过该条**，不影响其余——一个装坏的适配件不该让整个
        扩展点不可用。

        本方法可重复调用，结果由实例缓存；**缓存后不再感知新装包**——发现发生在
        装配期，运行期不重新扫描（§4.1.2 的时机约定）。
        """
        cached = self._cache.get(extension_point)
        if cached is not None:
            return list(cached)

        group = f"{self._group_prefix}.{extension_point}"
        entries: list[ExtensionEntry] = []
        for raw in self._raw_entry_points(group):
            entry = self._to_entry(raw, extension_point)
            if entry is not None:
                entries.append(entry)

        # 优先级升序；同优先级按名称，再按来源标识（入口点 `value`），使结果**可复现**——
        # 否则同优先级同名的选取会随包安装顺序变化，成为一个只在某些机器上出现的问题。
        entries.sort(key=lambda e: (e.priority, e.name, e.source))
        self._cache[extension_point] = entries
        return list(entries)

    def select(
        self, extension_point: str, *, name: Optional[str] = None
    ) -> ExtensionEntry:
        """选出唯一实现——**只做决策，不加载**。

        `name` 非空时按名精确匹配；为空时取优先级最高者。

        **按名未匹配时不回退到优先级选取**：宿主指名要某个实现，给它另一个
        等于静默换掉了它的选择——那比报错难查得多。
        """
        entries = self.discover(extension_point)
        if name:
            for entry in entries:
                if entry.name == name:
                    return entry
            raise ExtensionNotFound(
                f"扩展点 {extension_point!r} 下没有名为 {name!r} 的实现；"
                f"已发现 {[e.name for e in entries]}"
            )
        if not entries:
            raise ExtensionNotFound(
                f"扩展点 {extension_point!r} 下没有任何已安装实现"
                f"（入口点分组 {self._group_prefix}.{extension_point}）"
            )
        return entries[0]

    # ── 与包元数据的接缝 ────────────────────────────────────

    # 保留实例方法：本方法是判据替换用的覆写接缝（见下方文档字符串），
    # 改静态后子类替身签名不兼容。
    def _raw_entry_points(self, group: str) -> list[Any]:  # pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator
        """读取某分组下的原始入口点。读取失败返回空列表而不抛出。

        单独成方法是为了让判据能替换它——判据不该依赖测试环境里真的装了适配件包。
        """
        try:
            from importlib.metadata import entry_points

            return list(entry_points(group=group))
        except Exception:  # noqa: BLE001  元数据读取失败不该让装配整体失败
            _logger.warning("读取入口点分组失败：%s", group, exc_info=True)
            return []

    @staticmethod
    def _to_entry(raw: Any, extension_point: str) -> Optional[ExtensionEntry]:
        """把一个原始入口点转为条目；**名称缺失即跳过该条**。

        优先级从入口点的额外属性取，取不到用默认值——包元数据的形态由适配件作者
        决定，本实现不因它少写一个字段而拒绝整个条目。
        """
        name = getattr(raw, "name", "") or ""
        if not name:
            _logger.warning("入口点缺少名称，已跳过：%r", raw)
            return None
        priority = _coerce_priority(getattr(raw, "priority", None))
        return ExtensionEntry(
            name=name,
            priority=priority,
            extension_point=extension_point,
            loader=getattr(raw, "load", None),
            source=str(getattr(raw, "value", "") or ""),
        )


def _coerce_priority(value: Any) -> int:
    """把声明里的优先级转为整数；缺失或不成数即取默认值。

    不因一个写错的优先级拒绝整个条目——那会让适配件因为元数据里的一个笔误
    彻底不可见，而它的实现可能完全正常。
    """
    if value is None:
        return DEFAULT_PRIORITY
    try:
        return int(value)
    except (TypeError, ValueError):
        _logger.warning("优先级声明无法解析，取默认值：%r", value)
        return DEFAULT_PRIORITY
