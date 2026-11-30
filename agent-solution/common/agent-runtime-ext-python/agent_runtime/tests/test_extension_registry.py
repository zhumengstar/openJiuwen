# coding: utf-8

"""扩展点装配门面的判据（Feat-Func-000b §4.1 的 K2）。

## 判什么

此前适配件只能由组合根直接构造，宿主想换实现必须改本仓代码。本组判据钉住
入口点装配的三件：发现（只读声明）、加载（唯一执行第三方代码处）、门面（串联）。

## 期望值来源

我方详设 §4.1 对三个类的契约定义，逐条落成断言：优先级升序且数值小者优先、
默认优先级、单条失败不影响其余、按名未匹配不回退、加载失败抛出而不返回空值、
两类异常可区分。**不由被测代码推出**。

## 怎样才会失败

- 排序方向反了 → 优先级那条转红
- 按名未匹配时回退到优先级 → 不回退那条转红
- 加载失败吞掉返回空值 → 抛出那条转红
- 单条失败中断整批 → 隔离那条转红
"""
from __future__ import annotations

import pytest

from agent_runtime.bootstrap.discovery import (
    DEFAULT_PRIORITY,
    ExtensionDiscoverer,
    ExtensionEntry,
)
from agent_runtime.bootstrap.errors import ExtensionLoadError, ExtensionNotFound
from agent_runtime.bootstrap.loading import ExtensionLoader
from agent_runtime.bootstrap.registry import ExtensionRegistry


class _RawEntryPoint:
    """入口点替身。字段面与标准库的入口点对象一致。"""

    def __init__(self, name: str, target=None, priority=None, boom: bool = False):  # noqa: ANN001
        self.name = name
        self._target = target
        self._boom = boom
        if priority is not None:
            self.priority = priority

    def load(self):  # noqa: ANN201
        if self._boom:
            raise ImportError("这个适配件装坏了")
        return self._target


class _StubDiscoverer(ExtensionDiscoverer):
    """替换与包元数据的接缝——判据不该依赖测试环境里真装了适配件包。"""

    def __init__(self, raws: list, **kwargs) -> None:  # noqa: ANN001
        super().__init__(**kwargs)
        self._raws = raws
        self.groups_read: list[str] = []

    def _raw_entry_points(self, group: str) -> list:
        self.groups_read.append(group)
        return list(self._raws)


class _Impl:
    pass


# ── 发现：只读声明 ───────────────────────────────────────────


def test_entries_sorted_by_priority_smaller_first() -> None:
    """按优先级升序，**数值小者优先**。

    方向弄反会让所有宿主拿到与预期相反的实现，而它不报错。

    **这条判据能失败**：排序方向反转立刻转红。
    """
    d = _StubDiscoverer([
        _RawEntryPoint("低优先", priority=200),
        _RawEntryPoint("高优先", priority=10),
        _RawEntryPoint("中间", priority=100),
    ])
    assert [e.name for e in d.discover("handler")] == ["高优先", "中间", "低优先"]


def test_missing_priority_takes_default() -> None:
    """未声明优先级时取默认值。"""
    d = _StubDiscoverer([_RawEntryPoint("无声明")])
    assert d.discover("handler")[0].priority == DEFAULT_PRIORITY


def test_unparsable_priority_falls_back_instead_of_dropping_entry() -> None:
    """优先级写错时取默认值，**不丢弃整个条目**。

    元数据里的一个笔误不该让一个实现完全不可见——它的实现可能完全正常。
    """
    d = _StubDiscoverer([_RawEntryPoint("笔误", priority="不是数字")])
    entries = d.discover("handler")

    assert len(entries) == 1, "条目因优先级笔误被丢弃"
    assert entries[0].priority == DEFAULT_PRIORITY


def test_entry_without_name_is_skipped_others_survive() -> None:
    """无名条目被跳过，**其余照常**。

    一个声明不全的适配件不该让整个扩展点不可用。

    **这条判据能失败**：把跳过改成抛出立刻转红。
    """
    d = _StubDiscoverer([_RawEntryPoint(""), _RawEntryPoint("正常")])
    assert [e.name for e in d.discover("handler")] == ["正常"]


def test_same_priority_order_is_reproducible() -> None:
    """同优先级按名称定序，结果**可复现**。

    否则同优先级的选取会随包安装顺序变化，成为一个只在某些机器上出现的问题。
    """
    d1 = _StubDiscoverer([_RawEntryPoint("b"), _RawEntryPoint("a")])
    d2 = _StubDiscoverer([_RawEntryPoint("a"), _RawEntryPoint("b")])

    assert [e.name for e in d1.discover("h")] == [e.name for e in d2.discover("h")]


def test_discovery_does_not_load_implementations() -> None:
    """发现阶段**不导入实现模块**。

    发现器只读声明——这是它与加载器分开的唯一理由。若发现即加载，
    「只读声明不执行第三方代码」这条边界就不成立了。

    **这条判据能失败**：在发现阶段调用加载入口立刻转红。
    """
    loaded: list[str] = []

    class _Watching(_RawEntryPoint):
        def load(self):  # noqa: ANN201
            loaded.append(self.name)
            return _Impl

    _StubDiscoverer([_Watching("会记录加载")]).discover("handler")
    assert loaded == [], f"发现阶段导入了实现：{loaded}"


def test_group_name_is_prefix_plus_extension_point() -> None:
    """入口点分组名 = 前缀 + 扩展点名。

    分组名是适配件作者与本实现之间的约定，写错会让所有已安装适配件都发现不到。
    """
    d = _StubDiscoverer([], group_prefix="custom.prefix")
    d.discover("cache")
    assert d.groups_read == ["custom.prefix.cache"]


def test_discovery_result_is_cached() -> None:
    """结果由实例缓存，重复调用不重新读取。

    发现发生在装配期，运行期不重新扫描。
    """
    d = _StubDiscoverer([_RawEntryPoint("x")])
    d.discover("handler")
    d.discover("handler")
    assert len(d.groups_read) == 1, f"重复读取了元数据：{d.groups_read}"


# ── 选取：只决策不加载 ───────────────────────────────────────


def test_select_by_name_does_not_fall_back_on_miss() -> None:
    """按名未匹配时抛出，**不回退到优先级选取**。

    宿主指名要某个实现，给它另一个等于静默换掉了它的选择——那比报错难查得多。

    **这条判据能失败**：加上回退逻辑立刻转红。
    """
    d = _StubDiscoverer([_RawEntryPoint("实际装的")])

    with pytest.raises(ExtensionNotFound) as caught:
        d.select("handler", name="宿主要的")

    assert "实际装的" in str(caught.value), "错误消息应列出已发现的实现，便于排查"


def test_select_without_name_takes_highest_priority() -> None:
    """不指名时取优先级最高者。"""
    d = _StubDiscoverer([_RawEntryPoint("低", priority=200), _RawEntryPoint("高", priority=1)])
    assert d.select("handler").name == "高"


def test_select_on_empty_extension_point_raises() -> None:
    """零条目时抛出「未找到」，错误消息带上分组名。

    装配失败时最需要知道的是「该往哪个分组注册」。
    """
    d = _StubDiscoverer([], group_prefix="pfx")

    with pytest.raises(ExtensionNotFound) as caught:
        d.select("cache")

    assert "pfx.cache" in str(caught.value)


# ── 加载：唯一执行第三方代码处 ───────────────────────────────


def test_load_failure_raises_instead_of_returning_none() -> None:
    """加载失败**抛出，不返回空值**。

    空值会让调用方拿到一个看似成功的结果，真正的失败要到第一次使用时才炸——
    那时已经离出错点很远。

    **这条判据能失败**：把异常改成返回 None 立刻转红。
    """
    entry = ExtensionEntry(
        name="坏件", extension_point="handler",
        loader=_RawEntryPoint("坏件", boom=True).load,
    )

    with pytest.raises(ExtensionLoadError) as caught:
        ExtensionLoader().load(entry)

    message = str(caught.value)
    assert "坏件" in message, "错误消息应含条目名"
    assert "ImportError" in message or "装坏了" in message, "错误消息应含原始异常"


def test_class_target_is_instantiated() -> None:
    """入口点指向类时**实例化**它。"""
    entry = ExtensionEntry(name="x", loader=_RawEntryPoint("x", target=_Impl).load)
    assert isinstance(ExtensionLoader().load(entry), _Impl)


def test_non_class_target_is_returned_as_is() -> None:
    """指向已就绪对象或工厂时**原样返回**。

    两种写法都常见，强制一种会让另一种在使用时才炸。
    """
    ready = _Impl()
    entry = ExtensionEntry(name="x", loader=_RawEntryPoint("x", target=ready).load)
    assert ExtensionLoader().load(entry) is ready


def test_entry_without_loader_raises_load_error() -> None:
    """条目没有加载入口时抛「加载失败」，不抛别的类型。"""
    with pytest.raises(ExtensionLoadError):
        ExtensionLoader().load(ExtensionEntry(name="声明不全"))


# ── 门面：串联但不吞异常 ─────────────────────────────────────


def test_registry_resolves_end_to_end() -> None:
    """门面一步到位：选取 + 加载。"""
    registry = ExtensionRegistry(
        _StubDiscoverer([_RawEntryPoint("默认", target=_Impl)]), ExtensionLoader()
    )
    assert isinstance(registry.resolve("handler"), _Impl)


def test_registry_distinguishes_not_found_from_load_failure() -> None:
    """两类失败**类型可区分**。

    调用方据类型就能知道是「没装这个适配件」还是「装了但坏了」——
    那是两种完全不同的处置：前者去装包，后者去查适配件本身。

    **这条判据能失败**：把两类异常合并成一种立刻转红。
    """
    empty = ExtensionRegistry(_StubDiscoverer([]), ExtensionLoader())
    with pytest.raises(ExtensionNotFound):
        empty.resolve("handler")

    broken = ExtensionRegistry(
        _StubDiscoverer([_RawEntryPoint("坏件", boom=True)]), ExtensionLoader()
    )
    with pytest.raises(ExtensionLoadError):
        broken.resolve("handler")


def test_registry_exposes_discovery_for_diagnosis() -> None:
    """门面提供只列出不加载的入口，供诊断用。"""
    registry = ExtensionRegistry(
        _StubDiscoverer([_RawEntryPoint("a"), _RawEntryPoint("b")]), ExtensionLoader()
    )
    assert [e.name for e in registry.discover("handler")] == ["a", "b"]
