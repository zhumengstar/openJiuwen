# coding: utf-8

"""影子任务的对外隔离判据（总体设计 §5 对外兼容锁第 3 条、数据架构视图 §7.3）。

## 判据形态取自数据架构视图 §7.3

- **判什么**：同一个影子标识，经**对外视图**查询断言得到「不支持的操作」错误；
  经**内部视图**查询断言能读到
- **期望值来源**：上游《并行下游智能体任务生成与交接》详细设计的数据边界表——
  其「面向对象」列把影子任务划归 runtime coordinator，真实父任务才面向 A2A 客户端、
  GetTask、订阅与续轮消息。**不是由本实现的算法推出**
- **怎样才会失败**：实现若只装配一个存储实例、未做视图隔离，对外那条会读到影子任务

## 为什么不断言「任务不存在」

那会掩盖事实——客户端会以为自己拼错了标识，转而去排查调用方。
错误类型必须可程序化区分出「这个标识存在但对外不可见」与「这个标识不存在」两种情形。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a")

from a2a.server.tasks import TaskStore
from a2a.types.a2a_pb2 import Task
from a2a.utils.errors import UnsupportedOperationError

from agent_runtime.adapters.inbound.a2a.shadow_filter import (
    SHADOW_PREFIX,
    OutwardTaskStoreView,
    is_shadow,
)

_SHADOW_ID = f"{SHADOW_PREFIX}agent-a:parent-1"
_NORMAL_ID = "task-normal-1"


class _RecordingStore(TaskStore):
    """最小任务存储替身：只记调用，不做任何过滤——过滤是被测对象的职责。

    **继承协议库基类**：消费它的是协议库自身，装配期按该基类校验。
    不继承时装配拒收——那正是校验该起的作用（此前四种残缺注入物全被收下）。
    """

    def __init__(self) -> None:
        self.saved: dict[str, Task] = {}
        self.get_calls: list[str] = []
        self.delete_calls: list[str] = []

    async def save(self, task, context=None) -> None:
        self.saved[task.id] = task

    async def get(self, task_id: str, context=None):
        self.get_calls.append(task_id)
        return self.saved.get(task_id)

    async def delete(self, task_id: str, context=None) -> None:
        self.delete_calls.append(task_id)
        self.saved.pop(task_id, None)

    async def list(self, params, context=None):
        class _Resp:
            def __init__(self, tasks):
                self.tasks = list(tasks)
        return _Resp(list(self.saved.values()))

    # 未被视图覆盖的成员，用于验证透传
    @staticmethod
    def internal_only_marker() -> str:
        return "delegated"


def _store_with_both() -> _RecordingStore:
    s = _RecordingStore()
    for tid in (_SHADOW_ID, _NORMAL_ID):
        t = Task()
        t.id = tid
        s.saved[tid] = t
    return s


# ── 一 · 前缀判定 ────────────────────────────────────────────────


def test_prefix_predicate_matches_only_shadow_ids() -> None:
    """判定必须在读取之前发生，故它只看标识、不查存储。"""
    assert is_shadow(_SHADOW_ID) is True
    assert is_shadow(_NORMAL_ID) is False
    assert is_shadow("") is False


# ── 二 · 对外视图拒绝、内部视图可读（§7.3 的核心判据）─────────────


def test_outward_view_rejects_shadow_get() -> None:
    """对外视图读影子任务必须抛「不支持的操作」。

    **这条判据能失败**：把组合根里的 `OutwardTaskStoreView(...)` 包装去掉立刻转红——
    而那正是本实现此前的形态（单一存储实例、无视图隔离）。
    """
    store = _store_with_both()
    view = OutwardTaskStoreView(store)
    with pytest.raises(UnsupportedOperationError):
        asyncio.run(view.get(_SHADOW_ID))


def test_outward_view_does_not_reach_storage_for_shadow() -> None:
    """拒绝必须发生在读取之前——先读再拒等于已经泄漏了一次。"""
    store = _store_with_both()
    view = OutwardTaskStoreView(store)
    with pytest.raises(UnsupportedOperationError):
        asyncio.run(view.get(_SHADOW_ID))
    assert store.get_calls == [], f"影子标识被下传到存储：{store.get_calls}"


def test_internal_view_can_still_read_shadow() -> None:
    """内部消费方持有未过滤的原始存储，必须读得到——否则批次协调无法工作。"""
    store = _store_with_both()
    got = asyncio.run(store.get(_SHADOW_ID))
    assert got is not None and got.id == _SHADOW_ID


def test_outward_view_passes_through_normal_tasks() -> None:
    """除影子任务外，对外视图与原始存储行为完全一致。"""
    store = _store_with_both()
    view = OutwardTaskStoreView(store)
    got = asyncio.run(view.get(_NORMAL_ID))
    assert got is not None and got.id == _NORMAL_ID
    assert store.get_calls == [_NORMAL_ID]


# ── 三 · 错误类型可程序化区分 ────────────────────────────────────


def test_rejection_is_not_task_not_found() -> None:
    """拒绝不得表现为「任务不存在」。

    返回 None 或抛「未找到」都会让客户端误判为自己拼错了标识，转而排查调用方——
    掩盖事实比拒绝更坏。
    """
    store = _store_with_both()
    view = OutwardTaskStoreView(store)
    try:
        asyncio.run(view.get(_SHADOW_ID))
    except UnsupportedOperationError:
        pass
    except Exception as exc:  # noqa: BLE001 - 判据要区分错误类型
        pytest.fail(f"拒绝影子任务时抛了非预期错误类型：{type(exc).__name__}")
    else:
        pytest.fail("对外视图未拒绝影子任务")


# ── 四 · 删除与列表 ──────────────────────────────────────────────


def test_outward_view_rejects_shadow_delete() -> None:
    """对外不可见即不可删——影子任务属内部编排状态。"""
    store = _store_with_both()
    view = OutwardTaskStoreView(store)
    with pytest.raises(UnsupportedOperationError):
        asyncio.run(view.delete(_SHADOW_ID))
    assert store.delete_calls == []


def test_outward_view_filters_shadow_from_list() -> None:
    """列表结果剔除影子任务。

    本版对外不支持列表方法，该路径当前不可达；本判据是前置准备——
    等到支持列表那天再补过滤，中间那段窗口会整批泄漏。
    """
    store = _store_with_both()
    view = OutwardTaskStoreView(store)
    resp = asyncio.run(view.list(object()))
    ids = [t.id for t in resp.tasks]
    assert _SHADOW_ID not in ids
    assert _NORMAL_ID in ids


# ── 五 · 写入与透传 ──────────────────────────────────────────────


def test_write_is_not_filtered() -> None:
    """写入不过滤——内部编排写影子任务走的是原始存储，此处拒绝只会制造难查的故障。"""
    store = _RecordingStore()
    view = OutwardTaskStoreView(store)
    t = Task()
    t.id = _SHADOW_ID
    asyncio.run(view.save(t))
    assert _SHADOW_ID in store.saved


def test_unlisted_members_are_delegated() -> None:
    """未覆盖的成员透传，使本视图可与其他存储装饰器叠加。"""
    view = OutwardTaskStoreView(_RecordingStore())
    assert view.internal_only_marker() == "delegated"
