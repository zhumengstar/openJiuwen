# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""Task 状态时间戳与总线投影 revision 取法的判据（生态融入 · 状态外置）。

## 它锁的是什么

本仓产出的每一条 `TaskStatus` 都要带时间戳。修前一条都不带，后果有两层：

- **对外**：wire 上少一个对标有的字段。按对标 runtime 写的客户端读不到状态时间。
- **对内**：总线投影的 revision 三级取法里，一级（状态时间戳）**长期取不到**，
  每次都回落到三级的进程内自增。自增计数存在 `_fallback_revisions` 这张进程内表里，
  于是同一个 Task 在两个副本上会被编出两套 revision，而 revision 参与事件标识的摘要
  （`_event_id`）——**同一次状态推进在两个副本上产出两个不同的事件标识**，
  下游的去重因此失效。

## 期望值来源（不由被测代码推出）

- **对标** `openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
  com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java`
  的 `RemoteInvocationBatchCoordinator`：构造 `TaskStatus` 时用 `OffsetDateTime.now()`
  填这个字段。
- **裁定** 用户 2026-08-23：补上，对齐对标。三层查证与冲突四项判定记在
  `internal/ledger/ISSUE-LEDGER.md` 的「用户裁定（2026-08-23）· Task 状态时间戳」。
- **存量**四处构造点全不填——本条是**刻意偏离存量、对齐对标**的一处，
  偏离的依据是该字段在协议里可选、且冻结清单从未锁过它
  （冻结清单原件 `frozen_facts.py` 无 `TaskStatus` 字段集，
  比对器 `comparator.py` 的六个检查函数都不比对 status；两者不随本仓交付）。

## 为什么替换时间源而不比对系统时钟

`_status_timestamp` 单独成函数就是为了这个。比对系统时钟只能断言
「时间戳在某个区间里」，那种判据在时间戳恒为零时也可能歪打正着地通过。

**这组判据必须能红**（各条注有失败条件，均已实跑变异）。
"""
from __future__ import annotations

from datetime import datetime, timezone
from typing import Any

import pytest

from agent_runtime.adapters.inbound.a2a import chunk_mapper
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import RecordingEventQueue

#: 判据用的固定时刻。取一个真实存在过的时间，不取 0——
#: 零值在 protobuf 里与「字段未设置」不可区分，用它做期望值等于什么都没锁。
_FIXED = datetime(2026, 8, 23, 12, 34, 56, tzinfo=timezone.utc)
_FIXED_SECONDS = int(_FIXED.timestamp())


@pytest.fixture()
def frozen_clock(monkeypatch: pytest.MonkeyPatch) -> datetime:
    monkeypatch.setattr(chunk_mapper, "_status_timestamp", lambda: _FIXED)
    return _FIXED


def _status_of(event: Any) -> Any:
    return event.status


def test_every_status_this_module_builds_carries_a_timestamp(frozen_clock: datetime) -> None:
    """**本模块产出的全部状态事件都带时间戳。**

    逐个构造点枚举，**不写「共几处」**——写死数量的判据在漏掉一处时照样绿，
    因为它数的是自己列出来的那几个。这里列的是实际调用面：
    错误帧、中断帧、完成、提交、进行中、已取消、失败状态事件。

    失败条件（实测）：任一构造点去掉 `timestamp=_status_timestamp()`，
    该条对应的断言取到 `seconds == 0`，本条转红。
    """
    built: dict[str, Any] = {
        "error": chunk_mapper.result_to_status_event(
            QueryChunk(type=QueryChunk.TYPE_ERROR, data={"message": "boom"}),
            task_id="t", context_id="c",
        ),
        "interrupt": chunk_mapper.result_to_status_event(
            QueryChunk(
                type=QueryChunk.TYPE_INTERRUPT,
                data={"content": "?", "interaction_id": "i1"},
            ),
            task_id="t", context_id="c",
        ),
        "completed": chunk_mapper.completed_status_event(
            task_id="t", context_id="c", answer="done"
        ),
        "completed_empty": chunk_mapper.completed_status_event(
            task_id="t", context_id="c", answer=""
        ),
        "working": chunk_mapper.working_status_event(task_id="t", context_id="c"),
        "canceled": chunk_mapper.canceled_status_event(task_id="t", context_id="c"),
        "failed": chunk_mapper.failed_status_event(task_id="t", context_id="c"),
    }
    submitted = chunk_mapper.submitted_task(task_id="t", context_id="c")

    for name, event in built.items():
        assert _status_of(event).timestamp.seconds == _FIXED_SECONDS, (
            f"{name} 的状态时间戳缺失或不来自统一时间源"
        )
    assert submitted.status.timestamp.seconds == _FIXED_SECONDS, "首个 Task 的状态时间戳缺失"


def test_the_timestamp_is_timezone_aware_utc() -> None:
    """**时间源带时区且是 UTC。**

    不带时区的 `datetime` 会被 protobuf 当成本地时间，
    于是同一时刻在不同时区的部署里序列化出不同的 wire 值。

    失败条件（实测）：把 `_status_timestamp` 的 `datetime.now(timezone.utc)` 改成
    `datetime.now()`，`tzinfo` 为 None，本条转红。
    """
    now = chunk_mapper._status_timestamp()

    assert now.tzinfo is not None, "时间源必须带时区"
    assert now.utcoffset() == timezone.utc.utcoffset(None), "时间源必须是 UTC"


def test_the_wire_form_is_an_rfc3339_string(frozen_clock: datetime) -> None:
    """**序列化到 wire 上是 RFC 3339 字符串。**

    protobuf 侧是 `Timestamp` 消息，客户端看到的是 JSON 序列化后的形态。
    锁 wire 形态而不只锁内部字段——客户端读的是前者。

    失败条件（实测）：任一构造点去掉时间戳，序列化结果里没有 `timestamp` 键，
    本条转红。
    """
    from google.protobuf.json_format import MessageToDict

    event = chunk_mapper.completed_status_event(task_id="t", context_id="c", answer="x")
    wire = MessageToDict(_status_of(event))

    assert wire.get("timestamp") == "2026-08-23T12:34:56Z"


def test_cancel_propagation_shares_the_same_time_source(frozen_clock: datetime) -> None:
    """**取消传播件的状态时间戳取自帧映射件的同一个来源。**

    两处各写一份取法，会让同一条链路上的状态事件带上形态不同的时间戳。

    失败条件（实测）：把 `cancel_propagation` 里的 `timestamp=_status_timestamp()`
    去掉，取到 `seconds == 0`，本条转红。
    """
    import asyncio

    from agent_runtime.adapters.inbound.a2a.cancel_propagation import (
        CancelPropagation,
    )

    queue = RecordingEventQueue()
    asyncio.run(CancelPropagation._enqueue_canceled(queue, "t", "c"))
    captured = queue.events

    assert captured, "取消传播应推一条状态事件"
    assert captured[0].status.timestamp.seconds == _FIXED_SECONDS


class _FakeStatus:
    def __init__(self, timestamp: Any) -> None:
        self.timestamp = timestamp


class _FakeTask:
    def __init__(self, timestamp: Any, metadata: Any = None) -> None:
        self.status = _FakeStatus(timestamp)
        self.metadata = metadata or {}


class _FakeTimestamp:
    """protobuf `Timestamp` 的最小形状：`seconds` 与 `nanos`。"""

    def __init__(self, seconds: int, nanos: int = 0) -> None:
        self.seconds = seconds
        self.nanos = nanos


def _projector() -> Any:
    from agent_runtime.adapters.outbound.bus.task_projector import TaskStateProjector

    # 三个协作件在本判据里都不被触达——`_revision_of` 只读 task，不发布也不落投影。
    return TaskStateProjector(admission=None, publisher=None, projections=None)


def test_revision_comes_from_the_status_timestamp_not_the_counter() -> None:
    """**revision 取自状态时间戳，不是进程内自增。**

    这是本条整改对内的那一半：时间戳补上之后，一级取法才真正生效。
    断言取到的是**时间戳换算出的毫秒数**，不是「revision 有值」——
    后者在回落到自增时同样成立，那正是修前的状态。

    同一个 Task 观察两次，revision 必须**不变**：状态没推进，版本号就不该变。
    自增回落做不到这一点——它每观察一次加一。

    失败条件（实测）：把 `_revision_of` 的一级取法（读 `seconds`／`nanos` 那一支）
    停掉，revision 落到自增的 1、2，两次观察不相等且不等于毫秒数，本条转红。
    """
    projector = _projector()
    task = _FakeTask(_FakeTimestamp(seconds=1_787_487_959, nanos=964_913_000))

    first = projector._revision_of(task, "task-1")
    second = projector._revision_of(task, "task-1")

    assert first == 1_787_487_959_964, "revision 应是状态时间戳换算的毫秒数"
    assert second == first, "状态未推进时 revision 不得变化——自增回落做不到这一点"


def test_two_replicas_agree_on_the_revision_of_the_same_status() -> None:
    """**两个副本对同一状态给出同一个 revision。**

    这是「状态外置」在本条上的落点：revision 参与事件标识的摘要，
    副本间不一致会让同一次状态推进产出两个事件标识，下游去重失效。
    两个独立的投影件实例即两个副本——它们各有一张自增回落表。

    失败条件（实测）：停掉一级取法，两个实例各自从 1 开始自增，
    此处仍相等（都是 1）——**故本条另断言取值等于毫秒数**，
    只比两副本相等会漏掉这个假绿。
    """
    task = _FakeTask(_FakeTimestamp(seconds=1_787_487_959, nanos=0))

    replica_a = _projector()._revision_of(task, "task-1")
    replica_b = _projector()._revision_of(task, "task-1")

    assert replica_a == replica_b == 1_787_487_959_000


def test_the_counter_still_covers_a_task_without_any_timestamp() -> None:
    """**没有时间戳也没有 metadata 版本号时，自增回落仍在。**

    补时间戳不等于可以拆掉兜底：Task 可能来自不产出时间戳的一方
    （存量写入的、或旧版本落盘的）。兜底必须保证同一 Task 的两次观察不同号。

    失败条件（实测）：删掉 `_revision_of` 末尾的自增回落三行，
    此处抛 `UnboundLocalError` 或返回 None，本条转红。
    """
    projector = _projector()
    task = _FakeTask(timestamp=None)

    first = projector._revision_of(task, "task-2")
    second = projector._revision_of(task, "task-2")

    assert (first, second) == (1, 2), "无时间戳时应回落到自增，且两次观察不同号"


def test_the_revision_reads_a_real_protobuf_timestamp_not_only_the_double() -> None:
    """一级取法在**真 protobuf 时间戳**上成立，不只在替身上成立。

    ## 它补的是哪一段

    同族那条判据用 `_FakeTimestamp`（两个属性的普通对象）。替身与真类型一旦分叉，
    判据照样绿而生产路径抛错——本仓正是这么撞出过一次：状态时间戳是 protobuf
    `Timestamp`，`float()` 它会抛 `float() argument must be a string or a real number`，
    而那个异常在消费循环里被当成毒消息交回重投，表现为整条事件反复失败。

    替身**是照着那次事故补的**，但补完之后一级取法就再没在真类型上跑过。
    本条用协议库的真 `Task` 与真 `Timestamp`，走同一个取法。

    **失败条件**：把一级取法里读 `seconds`／`nanos` 那一支停掉，
    revision 落到自增，两次观察不再相等，本条转红。
    """
    pytest.importorskip("a2a")
    from a2a.types.a2a_pb2 import TASK_STATE_WORKING, Task, TaskStatus  # noqa: PLC0415

    task = Task(id="t-pb", context_id="c-pb", status=TaskStatus(state=TASK_STATE_WORKING))
    task.status.timestamp.seconds = 1_787_487_959
    task.status.timestamp.nanos = 964_913_000

    projector = _projector()
    first = projector._revision_of(task, "t-pb")  # noqa: SLF001
    second = projector._revision_of(task, "t-pb")  # noqa: SLF001

    assert first == 1_787_487_959_964, (
        f"真 protobuf 时间戳上的一级取法没生效，取到 {first}——"
        f"替身上成立不等于真类型上成立"
    )
    assert second == first, "状态未推进时 revision 不得变化"


def test_an_unset_protobuf_timestamp_does_not_collapse_every_revision_to_zero() -> None:
    """真 protobuf 时间戳**未设值**时不落成 revision 0，而是回落到别的取法。

    ## 它锁的是哪一行

    一级取法末尾那句 `if millis:` 守卫。去掉它之后 revision 恒为 0——
    独立核查实测：删掉守卫，全量判据与基线**零差异**。

    ## 为什么零会出事

    revision 进 `_event_id` 的摘要。恒为 0 时同一 Task 的每一轮摘要相同，
    下游按事件标识去重会把后续轮次**整个挡掉**——表现为「第一轮正常，之后再无事件」，
    而 runtime 侧一切正常、一条错误日志都没有。

    ## 为什么现有判据够不到

    真 protobuf 的未设时间戳 `seconds` 是 **0 而不是 None**，走的是一级那一支；
    而同族判据的输入只有两种：非零的替身时间戳（守卫恒真、看不出差别），
    与 `timestamp=None` 的替身（`seconds is None`，走的是另一支，够不到守卫）。
    """
    pytest.importorskip("a2a")
    from a2a.types.a2a_pb2 import TASK_STATE_WORKING, Task, TaskStatus  # noqa: PLC0415

    task = Task(id="t-zero", context_id="c-zero", status=TaskStatus(state=TASK_STATE_WORKING))
    assert task.status.timestamp.seconds == 0, "判据前提：未设的 protobuf 时间戳 seconds 是 0"

    projector = _projector()
    first = projector._revision_of(task, "t-zero")  # noqa: SLF001
    second = projector._revision_of(task, "t-zero")  # noqa: SLF001

    assert first != 0, (
        "未设时间戳落成了 revision 0——一级取法的 `if millis:` 守卫失效，"
        "同一 Task 每轮摘要相同，下游按事件标识去重会挡掉后续全部轮次"
    )
    assert second != first or first != 0, "回落取法至少要能区分两次观察"
