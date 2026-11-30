# coding: utf-8
# 判据读执行器上真正生效的取值与影子任务快照：测试与被测件在上游 Java 侧同包，
# 读内部状态不构成受保护访问。
# pylint: disable=protected-access


"""远端调用过载一路到达本地智能体的判据（FEAT-004；测试方问题单 004-09 与 004-10）。

## 它锁的是什么

两件事，都从默认装配出发、看**交回本地智能体的那份回填值**：

1. **队列上限默认 256**。修前默认 0：超出并发预算的委托直接不发起，
   测试方按详设取值表做容量规划时实际行为与文档相反（问题单 004-09）。
2. **过载有独立的结果类别 `REMOTE_OVERLOADED`**，队列已满与排队等待超时两种情形
   都产出它。修前本仓根本没有这个类别，排队也没有超时（问题单 004-10）。

## 期望值来源（不从被测代码读）

- 上游 `openJiuwen/agent-runtime-java` 的 `RemoteInvocationDispatcher`：`submit` 在
  运行数与队列都满时 `fail(FAILED, "REMOTE_OVERLOADED", "Remote invocation queue is full")`；
  `failExpired` 在排队超时时 `fail(FAILED, "REMOTE_OVERLOADED",
  "Remote invocation queue wait timed out")`
- 上游 `RemoteInvocationBatchMapper` 的 `toolResult`：失败成员的工具结果是
  `{ok:false, code, message, ...}`
- 上游 `A2AProperties.RemoteInvocationProperties`：`maxQueueSize = 256`、
  `queueTimeoutSeconds = 30L`；`RemoteInvocationBatchCoordinator` 的 `createDispatcher`
  拒收负的队列上限与非正的排队超时
- 并发预算默认 16：上游 `A2AProperties.RemoteInvocationProperties.maxConcurrency`
- 受理个数：手算，并发预算加队列上限

## 为什么走编排层

交回本地智能体的值是编排层按批次结果组的（`RemoteBatchSettlement.build_backfill`），
经 `ServeRequest.resume_keyed_results` 递给本地智能体的续跑。只看执行器的返回值，
判据测不到「过载成员有没有进回填」「有没有给它补发边界帧」这两件编排层的事。
链路上只有远端协调件与本地智能体换成替身，批次执行件、单成员调用件、准入与结算规则、
编排层都是生产实现，装配走 `build_remote_batch_runner`。

## 每条判据怎样会失败

- 队列上限默认值改回 0 → 第一条：第十七个成员起就判过载，回填里过载的不止最后一个
- 队列已满退回跳过清单 → 第一条：最后一个成员的回填码是 `concurrency_limit`
- 去掉排队超时 → 第二条：排队的成员等到配额后照常发起，回填是远端答复
- 超时判成别的类别或文案 → 第二条
- 超时过早（例如把秒当毫秒）→ 第三条：本该轮到的成员也判了过载
- 显式配置不生效或键名绑不上 → 第四条
- 非法值被放行 → 第五、六条
"""
from __future__ import annotations

import asyncio
import json
import pathlib
from typing import Any

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.adapters.shadow import shadow_task_id
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler

#: 上游过载类别与两条文案，逐字抄自 `RemoteInvocationDispatcher`。
JAVA_OVERLOADED = "REMOTE_OVERLOADED"
JAVA_QUEUE_FULL = "Remote invocation queue is full"
JAVA_QUEUE_WAIT_TIMED_OUT = "Remote invocation queue wait timed out"

#: 上游默认值（`A2AProperties.RemoteInvocationProperties`）。并发预算由用户 2026-09-24 裁定照 Java（待修清单 B29）。
JAVA_DEFAULT_CONCURRENCY = 16
JAVA_DEFAULT_QUEUE_SIZE = 256
JAVA_DEFAULT_QUEUE_TIMEOUT_S = 30

_PARENT_TASK_ID = "parent-task-1"
_LOCAL_AGENT_ID = "root-agent"


class _Task:
    def __init__(self) -> None:
        self.id = ""
        self.metadata: dict = {}


class _ListResult:
    def __init__(self, tasks: list) -> None:
        self.tasks = tasks


class _Store:
    """任务存储替身：批次快照以影子任务为载体落在这里。"""

    def __init__(self) -> None:
        self.tasks: dict[str, _Task] = {}

    async def get(self, task_id, context):  # noqa: ANN001, ANN201
        return self.tasks.get(task_id)

    async def save(self, task, context) -> None:  # noqa: ANN001
        self.tasks[task.id] = task

    async def delete(self, task_id, context=None) -> None:  # noqa: ANN001, ARG002
        self.tasks.pop(task_id, None)

    async def list(self, params, context):  # noqa: ANN001, ANN201
        return _ListResult(list(self.tasks.values()))


class _Remote:
    """远端协调件替身——链路上唯一的外部世界边界。

    参数 hold：目标标识 → 该目标答复前停留的秒数。**停留总会结束**：
    去掉排队超时的变异下，排队的成员等到配额后照常发起，判据转红而不是挂住。
    """

    def __init__(self, hold: "dict[str, float] | None" = None) -> None:
        self._hold = dict(hold or {})
        #: 真的发到远端的目标标识，按发起顺序。
        self.calls: list[str] = []

    def call(  # noqa: ANN201
        self, agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001
        session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001
        event_rail=None, parts=(), task_id="",  # noqa: ANN001
    ):
        self.calls.append(agent_id)
        hold = self._hold.get(agent_id, 0.0)

        async def _gen():
            if hold:
                await asyncio.sleep(hold)
            yield QueryChunk.of_final_answer(_answer(agent_id))
            yield QueryChunk.of_completion(content=_answer(agent_id))  # 传输件的完成信号携带已算好的结果。

        return _gen()


def _answer(agent_id: str) -> str:
    return f"answer-from-{agent_id}"


class _DelegatingHandler(ConformingHandler):
    """本地智能体替身：首轮一次产出 `count` 个委派，续跑时记下交回给它的回填值。"""

    agent_id = _LOCAL_AGENT_ID

    def __init__(self, count: int, store: "_Store | None" = None) -> None:
        super().__init__()
        self._count = count
        self._store = store
        #: 续跑时收到的回填值：节点标识 → 该委派的结果。
        self.backfill: "dict[str, Any] | None" = None
        #: 被回灌恢复那一刻的影子快照。**只能在这一刻读**：这一轮续跑正常结束后影子即被删除
        #: （上游 `completeResume`），整轮跑完再读就读不到了。
        self.snapshot: "dict | None" = None

    async def stream_query(self, request):  # noqa: ANN001, ANN201
        if request.is_resume:
            self.backfill = request.resume_keyed_results
            if self._store is not None:
                task = self._store.tasks.get(
                    shadow_task_id(parent_task_id=_PARENT_TASK_ID, agent_id=_LOCAL_AGENT_ID)
                )
                self.snapshot = json.loads(task.metadata["_remote_batch"]) if task is not None else None
            yield QueryChunk.of_final_answer("父答")
            return
        for index in range(self._count):
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id=f"call-{index}", agent_id=f"sub-{index}", node_id=f"n{index}"
                )
            )


def _drive(
    runner: Any, count: int, *, store: "_Store | None" = None
) -> "tuple[dict[str, Any], list[tuple[str, str]], dict | None]":
    """跑一轮完整编排：返回交回本地智能体的回填值、成员边界帧 `(事件名, 委派标识)`，
    与本地智能体被回灌恢复那一刻的影子快照（给了 `store` 才读）。"""
    handler = _DelegatingHandler(count, store)

    async def _go() -> "list[tuple[str, str]]":
        orchestrator = ServeOrchestrator(handler, batch_runner=runner)
        request = ServeRequest(
            conversation_id="conv-overload",
            metadata={ServeRequest.TASK_ID_META_KEY: _PARENT_TASK_ID},
        )
        boundaries: list[tuple[str, str]] = []
        async for chunk in orchestrator.stream_query(request):
            if chunk.type != QueryChunk.TYPE_REMOTE_AGENT_OUTPUT or not chunk.data:
                continue
            source = chunk.data.get("source")
            if not isinstance(source, dict):
                continue
            event = source.get("event") or source.get("type")
            if event in ("node_start", "node_end"):
                tool_call_id = str((chunk.data.get("projection") or {}).get("toolCallId") or "")
                # 取不到委派标识时按委派归属的断言会全部空判，这里先挡住
                assert tool_call_id, f"边界帧没带委派标识：{chunk.data}"
                boundaries.append((str(event), tool_call_id))
        return boundaries

    boundaries = asyncio.run(_go())
    assert handler.backfill is not None, "本地智能体没有被续跑，回填值没交回去"
    if store is not None:
        assert shadow_task_id(parent_task_id=_PARENT_TASK_ID, agent_id=_LOCAL_AGENT_ID) not in store.tasks, (
            "本地智能体续跑完成后影子应被删除（上游 `completeResume`）"
        )
    return handler.backfill, boundaries, handler.snapshot


def _snapshot_entry(snapshot: "dict | None", tool_call_id: str) -> dict:
    """影子任务快照（本地智能体被回灌恢复那一刻读到的）里某个成员的条目。"""
    assert snapshot is not None, "本地智能体被回灌恢复时影子不在存储里"
    entries = [e for e in snapshot["members"] if e.get("toolCallId") == tool_call_id]
    assert len(entries) == 1, f"快照里 {tool_call_id} 的条目数不是 1：{snapshot['members']}"
    return entries[0]


def test_default_assembly_overloads_only_beyond_budget_plus_256() -> None:
    """默认装配：前 16 + 256 = 272 个成员都被发起，第 273 个在回填里是「队列已满」的过载失败。

    **断言的是边界，不只是有没有过载**：队列默认值若退回 0，从第十七个成员起就判过载——
    只断言「最后一个是过载」时那个变异照样绿。
    """
    admitted = JAVA_DEFAULT_CONCURRENCY + JAVA_DEFAULT_QUEUE_SIZE
    remote = _Remote()
    store = _Store()
    runner = build_remote_batch_runner(remote, task_store=store, task_factory=_Task)

    backfill, boundaries, snapshot = _drive(runner, admitted + 1, store=store)

    assert len(backfill) == admitted + 1
    overloaded = {node: value for node, value in backfill.items() if isinstance(value, dict)}
    assert overloaded == {
        f"n{admitted}": {
            "ok": False, "code": JAVA_OVERLOADED, "message": JAVA_QUEUE_FULL, "remoteAgentId": f"sub-{admitted}",
        },
    }, f"回填里的过载成员不是恰好最后一个：{sorted(overloaded)[:5]} 共 {len(overloaded)} 个"
    for index in range(admitted):
        assert backfill[f"n{index}"] == _answer(f"sub-{index}"), backfill[f"n{index}"]
    # 过载的成员没有被发到远端
    assert len(remote.calls) == admitted
    assert f"sub-{admitted}" not in remote.calls
    # 也没有任何边界帧：它没被发起过，开头与收尾都不该有
    assert [b for b in boundaries if b[1] == f"call-{admitted}"] == []
    assert sum(1 for event, _ in boundaries if event == "node_start") == admitted
    assert sum(1 for event, _ in boundaries if event == "node_end") == admitted
    # 影子任务快照里它是失败态、回灌值带过载类别——续轮补齐同批结果时读的就是这一份
    entry = _snapshot_entry(snapshot, f"call-{admitted}")
    assert entry["state"] == "FAILED", entry
    assert entry["result"]["code"] == JAVA_OVERLOADED, entry


def test_queue_wait_timeout_overloads_the_waiting_member() -> None:
    """排队等待超时：排在后面的成员判「排队等待超时」的过载失败，远端一次都没收到它。

    并发预算 1、队列 1、排队超时 0.05 秒；第一个成员在远端停 0.5 秒（超时的 10 倍），
    第二个成员排队等不到配额。排队超时显式给小值，是因为默认的 30 秒不能在判据里真等——
    默认值另由下面一条锁。**队列上限也显式给**：本条验的是超时，不该随队列默认值变。
    """
    remote = _Remote(hold={"sub-0": 0.5})
    store = _Store()
    runner = build_remote_batch_runner(
        remote, task_store=store, task_factory=_Task,
        concurrency=1, queue_limit=1, queue_timeout_s=0.05,
    )

    backfill, boundaries, snapshot = _drive(runner, 2, store=store)

    assert backfill == {
        "n0": _answer("sub-0"),
        "n1": {"ok": False, "code": JAVA_OVERLOADED, "message": JAVA_QUEUE_WAIT_TIMED_OUT, "remoteAgentId": "sub-1"},
    }, backfill
    assert remote.calls == ["sub-0"], f"排队超时的成员仍被发到了远端：{remote.calls}"
    assert boundaries == [("node_start", "call-0"), ("node_end", "call-0")], boundaries
    entry = _snapshot_entry(snapshot, "call-1")
    assert entry["state"] == "FAILED", entry
    assert entry["result"]["code"] == JAVA_OVERLOADED, entry
    assert "startedAt" not in entry, f"没被发起的成员写进了开始时间：{entry}"


def test_a_member_whose_turn_comes_in_time_is_dispatched() -> None:
    """对照组：排队的成员在超时前轮到，就照常发起，不判过载。

    排队超时 2 秒、第一个成员停 0.05 秒（超时的 1/40）——第二个成员等 0.05 秒就拿到配额。
    超时算早了（例如把秒当成毫秒）这一条转红。
    """
    remote = _Remote(hold={"sub-0": 0.05})
    runner = build_remote_batch_runner(
        remote, task_store=_Store(), task_factory=_Task,
        concurrency=1, queue_limit=1, queue_timeout_s=2,
    )

    backfill, _, _ = _drive(runner, 2)

    assert backfill == {"n0": _answer("sub-0"), "n1": _answer("sub-1")}, backfill
    assert remote.calls == ["sub-0", "sub-1"]


def test_default_assembly_waits_the_upstream_30_seconds() -> None:
    """默认装配的排队超时是上游的 30 秒。"""
    runner = build_remote_batch_runner(_Remote(), task_store=_Store(), task_factory=_Task)

    assert runner._queue_timeout_s == JAVA_DEFAULT_QUEUE_TIMEOUT_S
    assert runner._queue_limit == JAVA_DEFAULT_QUEUE_SIZE


_EXPLICIT_CONFIG = """
openjiuwen:
  service:
    a2a:
      remote-invocation:
        max-concurrency: 3
        max-queue-size: 0
        queue-timeout-seconds: 7
"""


def _load(tmp_path: pathlib.Path, text: str) -> RuntimeConfig:
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return ConfigLoader().load(
        RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=str(path))]
    )


def test_explicit_config_with_authority_keys_reaches_the_local_agent(tmp_path) -> None:  # noqa: ANN001
    """配置文件按权威键名（横杠写法）配并发 3、队列 0、排队超时 7 秒，一路生效到回填值。

    **队列 0 是上游认可的取值**：不排队，超出并发预算的委托当场判过载——
    五个委托、并发 3，后两个过载（手算）。
    """
    section = _load(tmp_path, _EXPLICIT_CONFIG).a2a.remote_invocation
    assert (section.max_concurrency, section.max_queue_size, section.queue_timeout_seconds) == (3, 0, 7)

    remote = _Remote()
    runner = build_remote_batch_runner(
        remote, task_store=_Store(), task_factory=_Task, remote_invocation=section
    )
    assert (runner._budget, runner._queue_limit, runner._queue_timeout_s) == (3, 0, 7)

    backfill, _, _ = _drive(runner, 5)

    def queue_full(agent_id: str) -> dict:
        return {"ok": False, "code": JAVA_OVERLOADED, "message": JAVA_QUEUE_FULL, "remoteAgentId": agent_id}

    assert backfill == {
        "n0": _answer("sub-0"),
        "n1": _answer("sub-1"),
        "n2": _answer("sub-2"),
        "n3": queue_full("sub-3"),
        "n4": queue_full("sub-4"),
    }, backfill
    assert remote.calls == ["sub-0", "sub-1", "sub-2"]


@pytest.mark.parametrize(
    "key,value",
    [("max-queue-size", -1), ("queue-timeout-seconds", 0), ("queue-timeout-seconds", -5)],
)
def test_invalid_queue_values_are_rejected_at_load(tmp_path, key: str, value: int) -> None:  # noqa: ANN001
    """负的队列上限、零或负的排队超时在加载配置时就拒收，照上游 `createDispatcher`。"""
    text = (
        "openjiuwen:\n  service:\n    a2a:\n      remote-invocation:\n"
        f"        {key}: {value}\n"
    )
    with pytest.raises(ConfigError):
        _load(tmp_path, text)


def test_invalid_queue_values_are_rejected_by_the_executor() -> None:
    """宿主绕过配置直接构造执行器时同样拒收；队列 0 放行。

    此前负的队列上限被静默夹成 0——配错的值悄悄变成「不排队」。
    """
    async def _caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001, ANN202
        raise AssertionError("不该被调用")

    with pytest.raises(ValueError):
        RemoteBatchExecutor(_caller, queue_limit=-1)
    with pytest.raises(ValueError):
        RemoteBatchExecutor(_caller, queue_timeout_s=0)
    with pytest.raises(ValueError):
        RemoteBatchExecutor(_caller, queue_timeout_s=-1)
    assert RemoteBatchExecutor(_caller, queue_limit=0)._queue_limit == 0
