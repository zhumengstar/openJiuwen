# coding: utf-8

"""自定义 REST 入口的续接等待登记表（有界）。

写入点两处（流式与聚合路径各一），移除点只有两处——收到取消、以及同会话的下一条消息到达。
会话在中断后被放弃时（用户不再发消息、也不调取消），条目没有任何移除点；无界时表随中断会话
数单调增长，把实例的可服务时长与它见过多少个中断会话绑在一起，与「runtime 实例对外无状态」
直接冲突，故设上限。

形态照我方早到回调表（`batch_runner.py` 的 `_EARLY_CALLBACK_CAPACITY = 256`）与上游
`RemoteInvocationCoordinatorState` 的 `MAX_EARLY_CALLBACKS = 256`：超限即移除最旧者。

逐出最旧的等待点意味着**那个会话的续接锚点没了**：它的下一条消息会被当作新查询处理。
这是有界性的必然代价，不是缺陷——无界的替代方案是进程内存随会话数增长，最终整个实例不可用。
取 256 的理由与早到回调表相同：远大于单实例同时挂起的中断数，又小到即使全满也不构成内存
压力。**逐出时记一条告警**：有等待点在无人认领的情况下积压到了上限，是需要被看见的运行事实
（多半说明客户端在大量发起中断后不再续接）。

进程内、不跨副本是既定裁定：权威 `CL-b08c474fc02d` 的 MUST 只到「当前实例内恢复」，
我方根设计据此裁定「等待点与等待截止不建」。本模块只解决同一个实例内它会不会无限增长。
沿革见台账 NAR-0205。
"""
from __future__ import annotations

import logging
from collections.abc import MutableMapping
from typing import Iterator, TypeVar

_logger = logging.getLogger(__name__)

#: 条数上限。取值与理由同我方早到回调表（`_EARLY_CALLBACK_CAPACITY`）与上游
#: `RemoteInvocationCoordinatorState.java` 的 `MAX_EARLY_CALLBACKS`。
WAITING_CAPACITY = 256


_K = TypeVar("_K")
_V = TypeVar("_V")


class BoundedWaitingRegistry(MutableMapping[_K, _V]):
    """会话标识 → 续接锚点的有界映射，超限按写入顺序逐出最旧者。

    **做成映射类型而不是另设一套方法名**：调用方两处写、两处取，都是字典用法。
    Python 的字典保持插入顺序，「最旧」即第一个键——与上游用 `LinkedHashMap`
    取 `keySet().iterator().next()` 是同一件事。

    **继承 `MutableMapping` 而不是 `dict`**：继承 `dict` 时 `update`／`setdefault`／`|=` 在
    CPython 里走 C 层槽位，不经子类重载的 `__setitem__`，有界性只对下标赋值这一种写法成立。
    `MutableMapping` 的 `update`／`setdefault`／`pop`／`|=` 全部是 mixin，实现都落到本类的
    `__setitem__`／`__delitem__` 上——有界性对所有写法成立，逐出逻辑仍只写在一处。

    代价：不再是 `dict` 的实例（`isinstance(x, dict)` 为假），全仓无一处依赖这一点。
    沿革见台账 NAR-0206。
    """

    def __init__(self, capacity: "int | None" = None) -> None:
        """容量**在构造时读模块常量**，不写进默认参数值。

        默认参数在函数定义时求值一次——写成 `capacity=WAITING_CAPACITY` 之后，
        改模块常量对已导入的模块不再生效，判据也就无法用一个小容量做真实的黑盒验证
        （只能改成读源码的文本判据，而那种判据测不出「那条路径用了它」）。
        """
        resolved = WAITING_CAPACITY if capacity is None else capacity
        if resolved < 1:
            raise ValueError(f"续接等待登记表的容量须为正数，实得 {resolved}")
        self._capacity = resolved
        #: 真正装数据的地方。**用普通字典而不是继承它**——见类文档：
        #: 继承时 `update`／`setdefault`／`|=` 会绕过重载的 `__setitem__`。
        self._items: "dict[_K, _V]" = {}

    @property
    def capacity(self) -> int:
        return self._capacity

    # ── `MutableMapping` 的五个抽象方法。其余（`get`／`pop`／`update`／
    #    `setdefault`／`__contains__`／`|=` …）由 mixin 提供，**全部落到这五个上** ──

    def __getitem__(self, key: _K) -> _V:
        return self._items[key]

    def __delitem__(self, key: _K) -> None:
        del self._items[key]

    def __iter__(self) -> "Iterator[_K]":
        return iter(self._items)

    def __len__(self) -> int:
        return len(self._items)

    def __repr__(self) -> str:  # pragma: no cover - 诊断用
        return f"{type(self).__name__}({self._items!r}, capacity={self._capacity})"

    def __ior__(self, other: "MutableMapping[_K, _V] | dict[_K, _V]") -> "BoundedWaitingRegistry[_K, _V]":
        """`|=` 也走 `update` → `__setitem__`，故同样有界。

        **`MutableMapping` 不提供它**（`__ior__` 是 `dict` 在 3.9 引入的）。
        不补的话 `registry |= {...}` 会抛 `AttributeError`——那已经好过继承 `dict` 时的
        「静默无界」，但一个常见写法直接报错会让人绕道去写别的，
        而绕出来的写法未必仍受管。补上它，四种写法就都落在同一个写入口上。
        """
        self.update(other)
        return self

    def __setitem__(self, key: _K, value: _V) -> None:
        # **唯一的写入口**：`MutableMapping` 的 mixin 方法最终都调到这里，
        # 故逐出只需写在这一处，且对任何写法都成立。
        #
        # **先写再逐出**：反过来时，写入一个已存在的键会先逐出一个无辜条目，
        # 而那次写入本不增加条数。
        self._items[key] = value
        while len(self._items) > self._capacity:
            eldest = next(iter(self._items))
            del self._items[eldest]
            _logger.warning(
                "续接等待登记表已达上限 %d，逐出最旧的等待点：conversation_id=%s。"
                "该会话的下一条消息将被当作新查询而非续接。"
                "持续出现说明有大量中断被发起后无人续接。",
                self._capacity, eldest,
            )
