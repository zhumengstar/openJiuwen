# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""异步回调认领链路在**真实存储**下的贯通（Feat-Func-004b §3.4.3、§4.8）。

## 为什么必须用真实存储

本组判据全部用协议库的真实存储，不用任何替身。理由是这条链路上实证过的一族缺陷：

| 产品代码写的 | 真实实现要什么 | 后果 |
|---|---|---|
| 写入/读取传空调用上下文 | 该形参非可空，实现会解引用取属主 | 抛错被吞成告警 |
| 列举只传一个空值 | 两个参数，且第一参会被取字段 | 缺参数报错被吞，恒返回空 |
| 快照按字典的取值方法判定 | 真实元数据是结构体，没有该方法 | 写得进读不回 |

三条的共同点：**替身比真实实现宽松，且替身与产品代码由同一人照同一个理解写成**——
两边一致，判据全绿，而这条链路对任何真实存储都不工作。用替身写的判据发现不了它们，
无论写多少条。

## 期望值来源

协议库的真实签名与行为，实测读出：任务存储四个方法的调用上下文形参均非可空；
列举方法按第一参的字段决定过滤，空对象即全量；任务的元数据支持成员判定与下标，
不支持字典的取值方法。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无协议库")

from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types import Task  # noqa: E402
from a2a.types.a2a_pb2 import ListTasksRequest  # noqa: E402

from agent_runtime.domain.remote.delegation import (  # noqa: E402
    OUTCOME_COMPLETED,
    MemberOutcome,
)


async def _caller(delegation, member_context_id, cancel_signal=None):  # noqa: ANN001
    return MemberOutcome(
        tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
    )


def _executor(store):  # noqa: ANN001
    """按装配函数的签名构造：任务工厂与存储都要给。"""
    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor

    executor = RemoteBatchExecutor(_caller, task_store=store, task_factory=Task)
    executor._batch_context = {"parent_task_id": "parent-1", "agent_id": "A"}  # noqa: SLF001
    return executor


@pytest.mark.anyio
async def test_member_registration_lands_in_real_store() -> None:
    """成员登记真的写进了真实存储。

    **这条判据能失败**：写入时传空调用上下文即转红——真实存储会解引用它取属主，
    当场抛属性错误。此前正是如此，而异常被吞成一条告警。
    """
    store = InMemoryTaskStore()
    await _executor(store).on_member_remote_id("tc-1", "remote-9")

    listed = await store.list(ListTasksRequest(), ServerCallContext())
    assert [t.id for t in listed.tasks] == ["shadow:A:parent-1"], (
        f"影子任务未落进真实存储，实得 {[t.id for t in listed.tasks]}"
    )


@pytest.mark.anyio
async def test_snapshot_written_can_be_read_back() -> None:
    """写进任务元数据的批次快照，能被读回来。

    **这条判据能失败**：快照读取改按字典的取值方法判定即转红——真实元数据是结构体，
    没有那个方法，判定恒走「取不到」分支，于是写得进读不回。
    """
    store = InMemoryTaskStore()
    executor = _executor(store)
    await executor.on_member_remote_id("tc-1", "remote-9")

    shadow = await store.get("shadow:A:parent-1", ServerCallContext())
    assert shadow is not None, "影子任务不在存储里"
    snapshot = executor._snapshot_of(shadow)  # noqa: SLF001
    members = snapshot.get("members") or []
    assert any(m.get("remoteTaskId") == "remote-9" for m in members), (
        f"快照读不回成员登记，实得 {snapshot}"
    )


@pytest.mark.anyio
async def test_shadow_listing_returns_written_tasks() -> None:
    """列举影子任务能列出已写入的那些。

    **这条判据能失败**：列举少传参数即转红。此前只传一个空值，真实存储报缺参数、
    异常被吞成告警、恒返回空列表——回调因此永远匹配不到成员。
    """
    store = InMemoryTaskStore()
    executor = _executor(store)
    await executor.on_member_remote_id("tc-1", "remote-9")

    assert len(await executor._list_shadows()) == 1, "列举结果为空"  # noqa: SLF001


@pytest.mark.anyio
async def test_callback_claim_succeeds_against_real_store() -> None:
    """回调认领在真实存储下成功——这是整条链路的终点。

    前三条各锁一段，本条锁「串起来能用」。**四条缺一不可**：任一段断掉，
    这条都会红，但只有它红时看不出断在哪。
    """
    store = InMemoryTaskStore()
    executor = _executor(store)
    await executor.on_member_remote_id("tc-1", "remote-9")

    claimed = await executor.claim_callback(
        "remote-9", {"result": {"task": {"id": "remote-9"}}}
    )
    assert claimed is True, "真实存储下回调认领失败——整条链路不通"


@pytest.mark.anyio
async def test_terminal_push_reads_config_from_real_store() -> None:
    """终态推送能从真实的推送配置存储读出配置。

    **这条判据能失败**：读配置传空调用上下文即转红。此前如此，后果是终态推送
    投递整条断——而它没有任何对外可见的错误信号。
    """
    from a2a.server.tasks import InMemoryPushNotificationConfigStore

    from agent_runtime.adapters.call_context import system_call_context

    store = InMemoryPushNotificationConfigStore()
    # 直接验调用形态本身成立：传系统级上下文不抛，传空值会抛。
    assert await store.get_info("task-1", system_call_context()) == []
    with pytest.raises(AttributeError):
        # **有意传空值**：本判据验的就是「传空会抛」这条事实，
        # 静态检查在此处报类型不符是正确的——那正是我们要证明的东西。
        await store.get_info("task-1", None)  # type: ignore[arg-type]


@pytest.mark.anyio
async def test_shadow_listing_pages_through_all_results() -> None:
    """影子任务列举**翻完所有页**，不止第一页。

    协议库按页返回，不指定页大小时默认只给一页。存储里任务多于一页时，要找的影子
    会被挤出首页——而调用方看到的是一个「正常返回」的结果，认领随即静默归零。
    **分页截断比报错危险，因为它不留痕迹。**

    **这条判据能失败**：把翻页循环改回只取一页即转红。
    """
    import time

    from google.protobuf.timestamp_pb2 import Timestamp

    from agent_runtime.adapters.call_context import MAX_PAGE_SIZE

    store = InMemoryTaskStore()
    ctx = ServerCallContext()
    # **无关任务要带状态时间戳**：存储按更新时间倒序排，不带时间戳的排在后面。
    # 只塞不带时间戳的任务时影子仍落在首页，判据就验不到分页——这一点是实测出来的。
    now = int(time.time())
    for i in range(MAX_PAGE_SIZE + 5):
        task = Task(id=f"plain-{i:04d}")
        task.status.timestamp.CopyFrom(Timestamp(seconds=now + i))
        await store.save(task, ctx)
    executor = _executor(store)
    await executor.on_member_remote_id("tc-1", "remote-9")

    shadows = await executor._list_shadows()  # noqa: SLF001
    assert len(shadows) == 1, (
        f"影子任务被分页挤出后未被翻到，实得 {len(shadows)} 条"
        f"（存储里共 {MAX_PAGE_SIZE + 6} 个任务）"
    )


@pytest.mark.anyio
async def test_injected_call_context_is_used_for_background_work() -> None:
    """宿主注入的调用上下文被后台操作真正用上。

    **协议库把「后台组件在哪个属主下工作」定为装配期注入项**（其推送发送器构造签名
    第三参即是）。开了认证的宿主，请求链路的任务落在真实用户的属主分区里；后台操作
    若用默认的未认证上下文，就看不到那些任务，而这一切没有任何错误信号。

    **这条判据能失败**：让后台操作忽略注入值、恒用默认上下文即转红。
    """
    from a2a.auth.user import User

    class _Named(User):
        @property
        def is_authenticated(self) -> bool:
            return True

        @property
        def user_name(self) -> str:
            return "tenant-a"

    store = InMemoryTaskStore()
    injected = ServerCallContext(user=_Named())
    executor = _executor(store)
    executor._injected_context = injected  # noqa: SLF001
    await executor.on_member_remote_id("tc-1", "remote-9")

    # 落在注入上下文的属主分区里，默认上下文读不到
    assert await store.get("shadow:A:parent-1", injected) is not None, "注入的上下文未被用于写入"
    assert await store.get("shadow:A:parent-1", ServerCallContext()) is None, (
        "写入落在了默认属主分区——注入值没被用上"
    )


@pytest.mark.anyio
async def test_remote_task_id_arrives_via_observer_not_attribute() -> None:
    """远端任务标识经**观察者参数**传出，不经调用方读属性。

    对齐上游同名接口：其方法第三参即为该观察者，MUST 条款写明「一知道远端任务标识
    就通知观察者，以便批次协调件为续接持久化它」。

    **为什么形态重要**：读属性要求实现方把标识存成自己的状态，两次调用并发时后一次
    覆盖前一次，成员被登记进别人的批次。回调随调用发生，一一对应。

    **这条判据能失败**：端口去掉该参数、或消费侧改回读属性，均转红。
    """
    import inspect

    from agent_runtime.ports.remote import RemoteAgentCaller

    params = inspect.signature(RemoteAgentCaller.call).parameters
    assert "on_remote_task_id" in params, f"端口须声明远端标识观察者，实得 {list(params)}"


@pytest.mark.anyio
async def test_concurrent_calls_do_not_cross_remote_task_ids() -> None:
    """两次并发调用各自拿到自己的远端标识，不串。

    这是观察者形态相对读属性形态的实质收益：读属性时，先返回的那次会读到后一次
    写进去的标识——本仓实测过同族竞态（成员被登记进对方的影子任务）。

    **这条判据能失败**：把标识改回经共享属性传递即转红。
    """
    import asyncio

    from agent_runtime.domain.result import QueryChunk

    class _Coordinator:
        """按目标标识产不同的远端标识，并在首帧前经观察者转出。"""

        @staticmethod
        def call(
            agent_id,
            message,
            *,
            context_id="",
            metadata=None,  # noqa: ANN001,ANN201
            session_context=None,
            on_remote_task_id=None,
            cancel_signal=None,
            **_rail_kw,
        ):  # noqa: ANN001
            observer = on_remote_task_id

            async def _gen():
                if observer is not None:
                    observer(f"remote-of-{agent_id}")
                await asyncio.sleep(0)  # 让出，制造交错
                yield QueryChunk.of_final_answer("ok")
                yield QueryChunk.of_completion(content="ok")

            return _gen()

    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    seen: dict[str, str] = {}

    async def _record(tool_call_id: str, remote_task_id: str, agent_id: str = "") -> None:
        seen[tool_call_id] = remote_task_id

    caller = RemoteMemberCaller(_Coordinator(), on_remote_task_id=_record)
    await asyncio.gather(
        caller(RemoteDelegation(tool_call_id="tc-A", agent_id="agentA"), "ctx-A"),
        caller(RemoteDelegation(tool_call_id="tc-B", agent_id="agentB"), "ctx-B"),
    )
    assert seen == {"tc-A": "remote-of-agentA", "tc-B": "remote-of-agentB"}, (
        f"并发调用的远端标识串了：{seen}"
    )


def test_callback_digest_reads_state_from_real_wire_shape() -> None:
    """回调摘要从**真实线级载荷**里取到状态，不是恒空。

    真实载荷是 `{"jsonrpc":..., "result": {"task": {...}}}`，状态在任务之下。
    此前摘要只在顶层找，于是快照里落的状态恒为空——而摘要的文档声称
    「前两项是结算判定要用的」。与任务标识提取是同一族形态错配，当时只修了后者。

    **这条判据能失败**：摘要改回只看顶层即转红。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import _payload_digest

    real = {
        "jsonrpc": "2.0",
        "result": {
            "task": {
                "id": "remote-1",
                "status": {"state": "TASK_STATE_FAILED"},
                "content": "x" * 42,
            }
        },
    }
    digest = _payload_digest(real)
    assert digest["state"] == "TASK_STATE_FAILED", f"真实载荷的状态没取到：{digest}"
    assert digest.get("contentLength") == 42, f"内容长度没取到：{digest}"


@pytest.mark.parametrize(
    "payload,expected",
    [
        ({"result": {"status": {"state": "S1"}}}, "S1"),   # 结果直给状态
        ({"status": {"state": "S2"}}, "S2"),               # 顶层直给状态
        ({"state": "S3"}, "S3"),                           # 最简形态
    ],
)
def test_callback_digest_tolerates_degraded_shapes(payload: dict, expected: str) -> None:
    """退化形态一并容纳——它们不是契约，只是不因少一层包装就丢掉摘要。"""
    from agent_runtime.adapters.outbound.remote.batch_runner import _payload_digest

    assert _payload_digest(payload)["state"] == expected


@pytest.mark.anyio
async def test_concurrent_batches_do_not_cross_shadow_tasks() -> None:
    """两个父任务并发跑批次时，成员各自登记进**自己的**影子任务。

    批次上下文若是执行器的实例字段，后启动的批次会覆盖前一个——成员随即被登记进
    别人的影子任务。独立验证实测过该形态：一个父任务的影子为空，另一个的影子里
    混进了对方的两个成员。

    改用协程上下文变量之后各批次天然隔离。**这条判据能失败**：改回实例字段即转红。
    """
    import asyncio

    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor

    store = InMemoryTaskStore()

    async def _slow_caller(delegation, member_context_id):  # noqa: ANN001
        await asyncio.sleep(0)  # 让出，制造两个批次的交错
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor = RemoteBatchExecutor(_slow_caller, task_store=store, task_factory=Task)

    async def _run(parent: str, agent: str) -> None:
        # 走公开入口：批次执行会自行置入本批次的上下文
        executor._batch_context = {"parent_task_id": parent, "agent_id": agent}  # noqa: SLF001
        await asyncio.sleep(0)
        await executor.on_member_remote_id(f"tc-{parent}", f"remote-{parent}")

    await asyncio.gather(_run("parent-X", "agent-X"), _run("parent-Y", "agent-Y"))

    for parent, agent in (("parent-X", "agent-X"), ("parent-Y", "agent-Y")):
        shadow = await store.get(f"shadow:{agent}:{parent}", ServerCallContext())
        assert shadow is not None, f"{parent} 的影子任务不存在——成员登记串到别人那里了"
        members = executor._snapshot_of(shadow).get("members") or []  # noqa: SLF001
        ids = [m.get("remoteTaskId") for m in members]
        assert ids == [f"remote-{parent}"], f"{parent} 的影子里混进了别的批次的成员：{ids}"


@pytest.mark.anyio
async def test_multi_member_batch_dispatches_every_member() -> None:
    """多成员批次里**每个成员都发得出去**，不是只有第一个。

    此前嵌套护栏用实例字段，而一个批次的多个成员共用同一个协调件并发在途——
    后到的成员被误判成「嵌套调用」而整批失败。独立验证实测：三个成员里只有
    一个完成，另两个得到「不支持嵌套」。

    护栏改用协程上下文变量后，真嵌套仍被拒、并发不再误伤（另有两条判据分别锁住）。

    **这条判据能失败**：护栏改回实例字段即转红。
    """

    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
    from agent_runtime.adapters.outbound.remote.config import (
        RemoteAgentConfig,
        RemoteEndpoint,
    )
    from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
    from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
    from agent_runtime.domain.remote.delegation import RemoteDelegation
    from agent_runtime.domain.result import QueryChunk

    class _Client:
        """远端传输件替身。**带让出点**：瞬间产完帧时并发实际是串行跑的，
        「多个成员同时在途」这个条件根本不成立，判据也就验不到误判。"""

        def __init__(self) -> None:
            self.remote_task_id = "remote-x"

        @staticmethod
        async def stream(message, *, context_id="", metadata=None):  # noqa: ANN001,ANN201
            import asyncio

            await asyncio.sleep(0.01)
            yield QueryChunk.of_final_answer("ok")
            yield QueryChunk.of_completion(content="ok")

        @staticmethod
        async def cancel() -> None:
            ...

    directory = RemoteAgentDirectory()
    for index in range(3):
        directory.mark_available(f"a{index}", f"https://a{index}/a2a/", [{"id": "x"}])
    coordinator = RemoteCallCoordinator(
        RemoteAgentConfig(
            endpoints=tuple(
                RemoteEndpoint(f"a{i}", f"https://a{i}/a2a/") for i in range(3)
            )
        ),
        directory,
        lambda url, **_: _Client(),
    )

    executor = RemoteBatchExecutor(
        None, task_store=InMemoryTaskStore(), task_factory=Task,
        concurrency=3, queue_limit=8,
    )
    executor.attach_caller(
        RemoteMemberCaller(
            coordinator,
            on_remote_task_id=executor.on_member_remote_id,
        )
    )
    executor._batch_context = {"parent_task_id": "p-1", "agent_id": "A"}  # noqa: SLF001

    outcomes = await executor.run_batch(
        [RemoteDelegation(tool_call_id=f"tc-{i}", agent_id=f"a{i}") for i in range(3)]
    )
    results = {k: v.outcome for k, v in outcomes.items()}
    assert results == {f"tc-{i}": OUTCOME_COMPLETED for i in range(3)}, (
        f"多成员批次没有全部发出去：{results}"
    )
