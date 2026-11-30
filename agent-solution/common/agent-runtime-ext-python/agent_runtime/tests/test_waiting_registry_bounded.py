# coding: utf-8

"""自定义 REST 入口续接等待登记表的有界性判据（状态外置：实例不得随会话数无限涨）。

## 这组判据防的是什么

该登记表原本是一个裸字典：写入点两处（流式与聚合路径），移除点只有两处
（收到取消、同会话下一条消息到达）。**会话在中断后被放弃时条目永久驻留**——
无上限、无过期、无按时清扫，进程生命周期内只增不减。

原则要求 runtime 实例「对外无状态」以支撑「实例内 async 并发 + 实例间多副本水平扩展」。
一个随会话数单调增长、无回收的进程内表，把实例的可服务时长与它见过多少个中断会话
绑在了一起——这正是「实例有状态」的具体形态。

## 期望值的来源

**同一个进程里的另一张同类表早就有界**：
`agent_runtime/adapters/outbound/remote/batch_runner.py` 的 `_EARLY_CALLBACK_CAPACITY = 256`，
注释逐字写着「**为什么必须有上限**：永不被认领的早到回调会让表只进不出」。
上游同类表亦然：`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
com/openjiuwen/service/app/orchestrator/RemoteInvocationCoordinatorState.java:23`
的 `MAX_EARLY_CALLBACKS = 256` 与 `:63-69` 的逐出循环（超限即移除最旧者）。

**取值与逐出策略都不是在这里定的**，是这两处既有事实。

## 每条判据怎样会失败

- 上限被去掉 → 第一条读到无界增长
- 逐出的不是最旧者 → 第二条读到留错了条目
- 逐出发生在写入之前 → 第三条读到覆盖写误伤了无辜条目
- 逐出不留告警 → 第四条红
- 路由退回裸字典 → 第五条读到那张表没有容量属性
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.inbound.rest.waiting_registry import (
    WAITING_CAPACITY,
    BoundedWaitingRegistry,
)


def test_registry_never_grows_past_its_capacity() -> None:
    """条目数不超过上限，无论写入多少个不同会话。

    **修前实测形态**：N 个不同会话各产出一个中断块后不再续接，条目数恒等于 N、无上界。

    **这条判据能失败**：把上限去掉立刻转红。
    """
    registry: "BoundedWaitingRegistry[str, str]" = BoundedWaitingRegistry(capacity=4)

    for index in range(100):
        registry[f"conv-{index}"] = f"anchor-{index}"

    assert len(registry) == 4


def test_eviction_drops_the_oldest_entry() -> None:
    """逐出的是**最旧**的那条，不是随便一条。

    与上游同——它取 `keySet().iterator().next()`，即插入序的第一个。
    Python 字典保持插入顺序，两者是同一件事。

    **这条判据能失败**：改成逐出最新者或任意一条立刻转红。
    """
    registry: "BoundedWaitingRegistry[str, str]" = BoundedWaitingRegistry(capacity=2)

    registry["conv-old"] = "a"
    registry["conv-mid"] = "b"
    registry["conv-new"] = "c"

    assert "conv-old" not in registry, "最旧的那条没有被逐出"
    assert set(registry) == {"conv-mid", "conv-new"}


def test_overwriting_an_existing_key_evicts_nobody() -> None:
    """覆盖写一个已存在的键**不逐出任何人**。

    覆盖写不增加条数。逐出若发生在写入之前，这一次写会先赶走一个无辜条目——
    那个会话的续接锚点就此丢失，而它什么都没做错。

    **这条判据能失败**：把逐出挪到写入之前立刻转红。
    """
    registry: "BoundedWaitingRegistry[str, str]" = BoundedWaitingRegistry(capacity=2)
    registry["conv-a"] = "1"
    registry["conv-b"] = "2"

    registry["conv-b"] = "2-updated"

    assert set(registry) == {"conv-a", "conv-b"}
    assert registry["conv-b"] == "2-updated"


def test_eviction_is_logged_with_the_conversation_it_dropped(caplog) -> None:
    """逐出留告警，并说清丢的是哪个会话。

    逐出意味着**那个会话的续接锚点没了**——它的下一条消息会被当作新查询处理。
    这是有界性的必然代价，但必须可见：持续出现说明有大量中断被发起后无人续接。

    **这条判据能失败**：去掉告警、或告警里不带会话标识立刻转红。
    """
    registry: "BoundedWaitingRegistry[str, str]" = BoundedWaitingRegistry(capacity=1)
    registry["conv-first"] = "a"

    with caplog.at_level(
        "WARNING", logger="agent_runtime.adapters.inbound.rest.waiting_registry"
    ):
        registry["conv-second"] = "b"

    messages = [record.getMessage() for record in caplog.records]
    assert messages, "逐出等待点时没有留下任何告警"
    assert any("conv-first" in message for message in messages), (
        f"告警里没说清丢的是哪个会话：{messages}"
    )


def test_capacity_default_matches_the_sibling_tables() -> None:
    """容量取值与早到回调表及上游同类表一致。

    取值不是在这里定的——见模块说明引的两处既有事实。
    """
    assert WAITING_CAPACITY == 256
    assert BoundedWaitingRegistry().capacity == 256


#: 全部**改变映射内容**的写法。判据对每一种都要求有界——
#: 不是对一份名单要求，而是对「所有能往里写的路子」要求。
_ALL_WRITE_FORMS = (
    ("下标赋值", lambda registry, i: registry.__setitem__(f"k{i}", i)),
    ("update()", lambda registry, i: registry.update({f"k{i}": i})),
    ("update(**kwargs)", lambda registry, i: registry.update(**{f"k{i}": i})),
    ("setdefault()", lambda registry, i: registry.setdefault(f"k{i}", i)),
    ("|=", lambda registry, i: registry.__ior__({f"k{i}": i})),
)


@pytest.mark.parametrize("form_name,write", _ALL_WRITE_FORMS, ids=[f[0] for f in _ALL_WRITE_FORMS])
def test_every_write_form_respects_the_bound(form_name: str, write) -> None:  # noqa: ANN001
    """有界性对**所有写法**成立，不只对下标赋值。

    ## 为什么这条必须存在

    该容器早先继承 `dict` 并只重载 `__setitem__`。CPython 的
    `dict.update`／`dict.setdefault`／`|=` 走 C 层槽位，**根本不经子类的
    `__setitem__`**。独立复核实测（容量 3、写 10 条）：下标赋值 3 条（有界），
    其余三种各 10 条（越界）。

    当时的调用点恰好都用下标赋值，故不构成对外缺陷——但那是巧合而非保证，
    而且**全仓没有任何判据会因此转红**。这与本轮那几个门禁洞是同一形态：
    写着守某件事，实际守的是它的一种特定写法。

    改用 `MutableMapping` 之后所有写法都落到唯一的写入口上。本判据把这一点钉死：
    退回继承 `dict`，除下标赋值外的每一条都会转红。
    """
    registry: "BoundedWaitingRegistry[str, int]" = BoundedWaitingRegistry(capacity=3)

    for i in range(10):
        write(registry, i)

    assert len(registry) <= 3, (
        f"经「{form_name}」写入 10 条后表里有 {len(registry)} 条，上限是 3——"
        f"这条写法绕过了逐出。有界性只对一部分写法成立时，"
        f"下一次有人改用它就会无声恢复无界"
    )


def test_the_bound_holds_through_the_mapping_protocol() -> None:
    """把它当成一个普通映射来用，有界性同样成立。

    与上一条的区别：上一条逐个点名写法，本条走**协议**——`dict(registry)`、
    `in`、`len()`、迭代都要正常，且写入后仍受管。缺了它，把类改成一个
    「只支持下标赋值、其余方法全删」的东西也能让上一条通过，而那会让调用方当场崩。
    """
    registry: "BoundedWaitingRegistry[str, int]" = BoundedWaitingRegistry(capacity=2)
    registry["a"] = 1
    registry["b"] = 2

    assert "a" in registry and len(registry) == 2
    assert dict(registry) == {"a": 1, "b": 2}
    assert sorted(registry.keys()) == ["a", "b"]
    assert registry.get("a") == 1 and registry.get("missing") is None

    registry["c"] = 3  # 触发逐出

    assert len(registry) == 2, f"逐出后应仍为 2 条，实得 {len(registry)}"
    assert "a" not in registry, "逐出的应是最旧的那一条"
    assert registry.pop("b") == 2, "pop 应取到值并移除"
    assert len(registry) == 1
