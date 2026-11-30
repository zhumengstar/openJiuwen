# coding: utf-8

"""判据共用的测试替身库。

## 收什么

三类，各自的方法面都取自被替身的那一方，不自造：

- **端口替身**：满足我方端口协议的最小实现——处理器、缓存、编排器、批次执行件、回调鉴权、审计落地。
  各测试继承后只覆写自己关心的方法；
- **协议库形态替身**：a2a-sdk 的请求上下文、事件队列、任务存储、终态通知投递件，签名逐字照协议库，
  缺省值取真实对象在同样条件下的取值；
- **脚本化产出替身**：openjiuwen `Runner` 的执行入口，逐个产出构造时给的帧。

下面两条对三类同样成立，新加的替身照此写。

## 它解决什么

全仓有一百多个测试替身，各自只实现被测路径用到的那几个方法。后果有两层：

**表层**是静态检查看不过去——替身被当作实现传进产品代码，而它不满足端口协议。
**深层**是判据可能测不到真实约束：替身比真实实现宽松，集成方按端口写自己的实现时，
会撞上我方判据从未覆盖的要求。

散着补的问题在于下一次协议加方法时要再补一百多处，而漏掉的那处不会有任何提示。
此处提供满足协议的最小实现，各测试继承后只覆写自己关心的方法——**协议变动时改一处**。

## 默认实现不撒谎

能真做的就真做（缓存替身用内存字典，读写语义与真实实现同构），做不了的抛异常而非
静默返回成功。**「返回成功但什么也没做」是本仓反复踩到的形态**，替身里更危险：
它让判据在一个不存在的成功路径上通过。

## 每个默认实现都留痕

**这是本模块最要紧的一条。** 替身此前的「不完整」本身在充当一道断言：产品代码一旦
读到替身没实现的成员就当场抛属性错误，判据随即转红。补齐方法面等于拆掉这道免费防线——
若不补回等量的显式断言，判据会静默变弱。

实测确证过三处：判重改用「判存 + 带期写入」两条命令后判据仍绿（原判据只认得三个方法名）；
鉴权之前插一次存储访问后，四条「未鉴权不得触达存储」的判据全部失效；
处理器每轮结束误清一次框架会话，被基类的空实现静默吸收。

故所有默认实现都记录自己被调用过——`ConformingCache.ops` 记方法与键，
`ConformingHandler.calls` 记方法名，`RecordingTaskStore.ops`、`ScriptedRunner.calls`、
`ScriptedBatchRunner.ops` 同理。**判据可以断言这些痕迹**，那才是免费断言的等价替代。
"""
from __future__ import annotations

import asyncio
from typing import Any, AsyncIterator, Callable, Iterable, Optional

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import OUTCOME_COMPLETED, MemberOutcome
from agent_runtime.domain.result import QueryChunk, QueryResponse
from agent_runtime.ports.interrupt import InterruptReason


class ConformingHandler:
    """满足 `AgentHandler` 全部方法面的最小处理器。

    覆写 `stream_query` 即可定制产出；`query` 默认聚合流式结果，与编排层的实际形态一致
    （阻塞路径就是把流式排干），不另写一套可能与流式分叉的逻辑。
    """

    #: **刻意醒目**：产品代码若把它当成装配处配置的服务名用出去，读日志或看报文
    #: 一眼就能认出取错了源。此前用的是一个看着像真名的值，取错源时看不出来。
    agent_id = "__conforming_double__"
    priority = 0

    def __init__(self) -> None:
        #: 默认实现的调用痕迹，按发生顺序记方法名。判据可据此断言「不该被调的没被调」——
        #: 例如每轮流式结束误清一次框架会话，此前被空实现静默吸收。
        self.calls: list[str] = []

    def is_healthy(self) -> bool:
        self.calls.append("is_healthy")
        return True

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        self.calls.append("stream_query")
        yield QueryChunk.of_final_answer("ok")

    async def query(self, request: ServeRequest) -> QueryResponse:
        """按协议返回聚合响应，**不是帧列表**。

        我第一版写成了返回帧列表——静态检查立刻指出与协议不符。那正是补齐替身的
        收益：替身只实现被用到的方法时，这类误读没有任何东西会指出来，而集成方
        按协议写实现时会得到一个与我方判据不同的形态。
        """
        self.calls.append("query")
        chunks = [chunk async for chunk in self.stream_query(request)]
        return QueryResponse(
            result=chunks[-1].data if chunks else None,
            conversation_id=getattr(request, "conversation_id", ""),
        )

    async def start(self) -> None:
        """无需准备。**空实现不等于登记态桩**——此处确实没有要做的事。"""
        self.calls.append("start")

    async def stop(self) -> None:
        """无需释放，理由同 `start`。"""
        self.calls.append("stop")

    async def clear_session(self, conversation_id: str) -> None:
        """替身不持会话态，无可清理。**但记下这次调用**——误清是静默故障：
        多轮对话第二轮起丢上下文，而每一轮自身看起来都正常。
        """
        self.calls.append(f"clear_session:{conversation_id}")


class ConformingCache:
    """满足 `RuntimeRedisClient` 全部方法面的内存实现。

    **真做而非假装**：读写、判存、批量读、前缀遍历都按内存字典实现，语义与真实客户端
    同构。生存期不做真实过期（测试进程内不值得起定时器），但**记录下来**——
    需要断言"写入是否带了过期"的判据可以读 `ttls`。
    """

    def __init__(self) -> None:
        self.data: dict[str, bytes] = {}
        #: 每次写入携带的生存期，键同 `data`。值为 ``None`` 表示按外部治理写入（不带过期）。
        self.ttls: dict[str, Optional[int]] = {}
        #: 结构化键：字段→字节串（hash）与成员集（set），键同 `data` 命名空间。
        self.hashes: dict[str, dict[bytes, bytes]] = {}
        self.sets: dict[str, set[bytes]] = {}
        #: **每次写入携带的生存期，按写入顺序记，删除不抹掉它。**
        #:
        #: `ttls` 反映的是「现在存着什么」，`delete` 会把它抹掉；
        #: 而「写入那一刻带没带过期」是另一回事——补偿式删除
        #: （例如幂等占位回滚）之后读 `ttls` 会读到空，
        #: 那与「写入没带存活期」是两个完全不同的事实。实测踩过。
        self.ttl_at_write: list[tuple[str, Optional[int]]] = []
        #: **协议全部九个方法的调用痕迹**，形如 ``"setnx:<键>"``，按发生顺序。
        #:
        #: 记在基类而不是各子类：子类只覆写自己关心的方法时，其余方法的调用不留痕，
        #: 「未鉴权不得触达存储」这类判据就只覆盖被覆写的那几个。实测过——
        #: 判重改用未被覆写的两条命令后，判据仍然全绿。
        self.ops: list[str] = []

    def _store(self, key: str, value: bytes, ttl_s: Optional[int]) -> None:
        """所有写入的落点。

        **公开方法各自调它，不互相调用**：子类常覆写公开方法来记录调用序列，
        基类内部若从一个公开方法调另一个，子类就会观察到基类的内部实现——
        判据断言「只发生了一次原子写」时，会因为基类内部多走了一跳而转红。
        实测踩过：判重判据看到 `setnx` 后面跟着一条 `set`，那条来自基类自己。
        """
        self.data[key] = value
        self.ttls[key] = ttl_s
        self.ttl_at_write.append((key, ttl_s))

    async def get(self, key: str) -> Optional[bytes]:
        self.ops.append(f"get:{key}")
        return self.data.get(key)

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        self.ops.append(f"set:{key}")
        self._store(key, value, ttl_s)

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        self.ops.append(f"setex:{key}")
        self._store(key, value, ttl_s)

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        self.ops.append(f"setnx:{key}")
        if key in self.data:
            return False
        self._store(key, value, ttl_s)
        return True

    async def delete(self, key: str) -> None:
        self.ops.append(f"delete:{key}")
        # 与 Redis 同：DEL 删的是键，不分类型——字符串、Hash、Set 一律删掉。
        self.data.pop(key, None)
        self.hashes.pop(key, None)
        self.sets.pop(key, None)
        self.ttls.pop(key, None)

    async def exists(self, key: str) -> bool:
        self.ops.append(f"exists:{key}")
        return key in self.data or key in self.hashes or key in self.sets

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        self.ops.append(f"write_externally_governed:{key}")
        self._store(key, value, None)

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        self.ops.append(f"delete_if_equals:{key}")
        if self.data.get(key) != expected:
            return False
        self.data.pop(key, None)
        self.ttls.pop(key, None)
        return True

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        self.ops.append(f"mget:{','.join(keys)}")
        return [self.data.get(k) for k in keys]

    # ── FEAT-003-STRUCT：结构化命令（hash/set/脚本）的内存同构实现 ──
    # 与真实客户端同语义：写入必带过期（记进 `ttls`），调用留痕进 `ops`。
    # `hdel`/`srem` 不带过期参数（端口签名）：删空整键时键消亡，过期随之消亡；
    # 部分删除不触碰剩余键的过期。

    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        self.ops.append(f"hset:{key}")
        h = self.hashes.setdefault(key, {})
        created = 0 if field.encode("utf-8") in h else 1
        h[field.encode("utf-8")] = value
        self.ttls[key] = ttl_s
        return created

    async def hget(self, key: str, field: str) -> Optional[bytes]:
        self.ops.append(f"hget:{key}")
        return self.hashes.get(key, {}).get(field.encode("utf-8"))

    async def hdel(self, key: str, *fields: str) -> int:
        self.ops.append(f"hdel:{key}")
        h = self.hashes.get(key, {})
        removed = 0
        for field in fields:
            if h.pop(field.encode("utf-8"), None) is not None:
                removed += 1
        if not h:
            self.hashes.pop(key, None)
            self.ttls.pop(key, None)
        return removed

    async def hgetall(self, key: str) -> dict[str, bytes]:
        self.ops.append(f"hgetall:{key}")
        return {f.decode("utf-8"): v for f, v in self.hashes.get(key, {}).items()}

    async def sadd(self, key: str, *members: str, ttl_s: int) -> int:
        self.ops.append(f"sadd:{key}")
        s = self.sets.setdefault(key, set())
        added = 0
        for m in members:
            b = m.encode("utf-8")
            if b not in s:
                s.add(b)
                added += 1
        self.ttls[key] = ttl_s
        return added

    async def sismember(self, key: str, member: str) -> bool:
        self.ops.append(f"sismember:{key}")
        return member.encode("utf-8") in self.sets.get(key, set())

    async def srem(self, key: str, *members: str) -> int:
        self.ops.append(f"srem:{key}")
        s = self.sets.get(key, set())
        removed = 0
        for m in members:
            if m.encode("utf-8") in s:
                s.discard(m.encode("utf-8"))
                removed += 1
        if not s:
            self.sets.pop(key, None)
            self.ttls.pop(key, None)
        return removed

    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        self.ops.append(f"hincrby:{key}")
        h = self.hashes.setdefault(key, {})
        f = field.encode("utf-8")
        new = int(h.get(f, b"0")) + delta
        h[f] = str(new).encode("utf-8")
        self.ttls[key] = ttl_s
        return new

    async def eval(self, script: str, keys: list[str], *args: object) -> object:
        # 测试替身只服务端口面契约（装配期结构校验）：脚本语义由真实实现
        # 的判据覆盖（结构化命令判据直接驱动单机实现），这里返回中性值并留痕。
        self.ops.append(f"eval:{keys[0] if keys else '-'}")
        return None

    async def aclose(self) -> None:
        """无底层连接可释放。**空实现不是登记态桩**——此处确实没事可做。

        端口把释放列为契约的一部分（对齐上游的可自动关闭形态），故替身也要有。
        """
        self.ops.append("aclose")

    def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:
        self.ops.append(f"scan:{match}")
        # 只支持真实实现里被用到的那一种形态：尾部通配。
        # 不支持的形态**抛异常而非返回空**——返回空会让判据在"没匹配到"这条
        # 不存在的路径上通过，而真实实现本会匹配出结果。
        if not match.endswith("*") or "*" in match[:-1] or "?" in match:
            raise NotImplementedError(f"替身只支持尾部通配，实得 {match!r}")
        prefix = match[:-1]

        async def _iter() -> AsyncIterator[bytes]:
            for key in [*self.data, *self.hashes, *self.sets]:
                if key.startswith(prefix):
                    yield key.encode("utf-8")

        return _iter()


class ConformingOrchestrator:
    """满足入口所需编排器方法面的最小替身：`stream_query` / `resume_query` / `cancel_active`。

    **覆写 `emit` 定制产出**，不覆写两个入口方法——那两个方法各自负责记录调用痕迹，
    覆写它们会让痕迹断掉。与 `ConformingHandler` 的用法同构（那里覆写 `stream_query`，
    因为它是唯一的产出点；这里有两个入口，故产出点单独抽出来）。

    **记录与产出分开是有代价换来的**：一个自建替身曾让 `resume_query` 先记锚点、
    再复用 `stream_query`，而后者又追加了一项 `None` 把刚记下的顶掉——读数看起来像
    「产品没保留锚点」，实际是替身的记录顺序错了。**替身写错时，它报的是产品的错。**
    """

    #: 每次进入执行入口时记下本轮的续接锚点（非续接为 `None`），按发生顺序。
    #: 判据据此断言「这一轮是不是续接、带的是哪个锚点」。
    def __init__(self) -> None:
        self.recovery_points: list[Optional[str]] = []
        self.cancelled: list[str] = []
        #: 产出点是否被驱动过。覆写 `emit` 的子类不置它，那正是「换了产出」的标记。
        self.emitted = False

    async def emit(self) -> AsyncIterator[QueryChunk]:
        """产出什么由子类决定。默认产一条终答——最短的成功路径。

        **是实例方法不是静态方法**：子类要按自身状态决定产出（如
        `test_waiting_survives_failure` 按 `self.mode` 切中断/失败），
        覆写时必然带 `self`；基类若是静态方法，参数个数对不上，
        上游 CodeCheck 判 G.CLS.02。而记一次产出痕迹又让 `self`
        真正被用到，不至于反过来触发「方法不访问实例」。
        """
        self.emitted = True
        yield QueryChunk.of_final_answer("ok")

    async def stream_query(
        self,
        request: ServeRequest,
        *,
        on_cooperative_cancel: Optional[Callable[[Optional[InterruptReason]], None]] = None,
        on_response_metadata: Optional[Callable[[dict[str, Any]], None]] = None,
    ) -> AsyncIterator[QueryChunk]:
        """`on_cooperative_cancel` 与 `on_response_metadata` 收下但不调——本替身不模拟协作式取消，
        也不产响应元数据尾帧。

        **收下这两个参数是必需的，不是形式**：真实编排器的两个入口都带它们，
        入口层无条件透传。替身少一个关键字参数，入口层一驱动就 `TypeError`——
        那报的是替身的错，读起来却像产品的错。要模拟取消或响应元数据的判据自己覆写它。
        """
        self.recovery_points.append(None)
        async for chunk in self.emit():
            yield chunk

    async def resume_query(
        self,
        request: ServeRequest,
        resume: Any,
        *,
        on_cooperative_cancel: Optional[Callable[[Optional[InterruptReason]], None]] = None,
        on_response_metadata: Optional[Callable[[dict[str, Any]], None]] = None,
    ) -> AsyncIterator[QueryChunk]:
        """续接入口同样收下取消出参与响应元数据回调，理由见 `stream_query`。"""
        self.recovery_points.append(getattr(resume, "recovery_point_id", None) or None)
        async for chunk in self.emit():
            yield chunk

    async def cancel_active(self, conversation_id: str) -> int:
        self.cancelled.append(conversation_id)
        return 1


class RecordingEventQueue:
    """协议库 `EventQueue` 的入队面：`enqueue_event` 按发生顺序记进 `events`。

    只给执行器实际调用的这一个方法。协议库队列的 `close`、`tap`、`dequeue_event` 不给——
    执行器若改为调用它们，判据当场以属性错误转红，那是要看的变化。
    """

    def __init__(self) -> None:
        self.events: list[Any] = []

    async def enqueue_event(self, event: Any) -> None:
        self.events.append(event)


class FakeRequestContext:
    """协议库 `RequestContext` 的属性面：执行器与去协议化实际读取的几项，外加 `get_user_input`。

    缺省值取协议库真实对象没有请求体时的取值：`message`、`current_task`、`call_context` 为空，
    `metadata` 为空字典，`tenant` 为空串。产品按 `getattr(..., None)` 读这几项，
    缺省为空与不给这个属性走同一条路。

    `user_input` 给定时 `get_user_input` 恒返回它、与消息内容无关，判据借此把文本投影钉死，
    不顺带去验文本抽取；不给时照协议库的取法：没有消息给空串，有消息按分隔符拼接文本片段。
    """

    def __init__(
        self,
        *,
        user_input: Optional[str] = None,
        task_id: str = "task-1",
        context_id: str = "conv-1",
        tenant: str = "",
        metadata: Any = None,
        message: Any = None,
        current_task: Any = None,
        call_context: Any = None,
    ) -> None:
        self._user_input = user_input
        self.task_id = task_id
        self.context_id = context_id
        self.tenant = tenant
        self.metadata = {} if metadata is None else metadata
        self.message = message
        self.current_task = current_task
        self.call_context = call_context

    def get_user_input(self, delimiter: str = "\n") -> str:
        if self._user_input is not None:
            return self._user_input
        if self.message is None:
            return ""
        from a2a.helpers.proto_helpers import get_message_text

        return get_message_text(self.message, delimiter)


class ScriptedRunner:
    """openjiuwen `Runner` 的两个执行入口与 `start`：逐个产出构造时给的帧，与输入无关。

    两个入口的参数面照框架：两个位置参数（智能体或工作流、输入），`session`、`context`、
    `stream_modes`、`envs` 四个关键字参数。**被调即记**：调用时而非开始迭代时把实参记进
    `calls`，判据据此区分「没被调用」与「被调用了但产出被丢弃」。

    不带资源管理器：产品按 `getattr(runner, "resource_mgr", None)` 探测工作流登记，
    要模拟登记的判据自己挂一个。
    """

    def __init__(self, frames: Iterable[Any] = ()) -> None:
        self.frames = list(frames)
        #: 每次调用一项：`entry`（`agent` 或 `workflow`）、`agent_id`、`inputs` 与四个关键字参数。
        self.calls: list[dict[str, Any]] = []
        self.started = False

    def run_agent_streaming(
        self, agent: Any, inputs: Any, *, session: Any = None, context: Any = None,
        stream_modes: Any = None, envs: Any = None,
    ) -> AsyncIterator[Any]:
        return self._record("agent", agent, inputs, session=session, context=context,
                            stream_modes=stream_modes, envs=envs)

    def run_workflow_streaming(
        self, workflow: Any, inputs: Any, *, session: Any = None, context: Any = None,
        stream_modes: Any = None, envs: Any = None,
    ) -> AsyncIterator[Any]:
        return self._record("workflow", workflow, inputs, session=session, context=context,
                            stream_modes=stream_modes, envs=envs)

    def _record(self, entry: str, target: Any, inputs: Any, **kwargs: Any) -> AsyncIterator[Any]:
        self.calls.append({"entry": entry, "agent_id": target, "inputs": inputs, **kwargs})
        return self._stream()

    async def _stream(self) -> AsyncIterator[Any]:
        for frame in self.frames:
            yield frame

    async def start(self) -> None:
        self.started = True

    @property
    def inputs(self) -> list[Any]:
        """每次调用收到的输入，按调用顺序。"""
        return [call["inputs"] for call in self.calls]

    @property
    def agent_call(self) -> Optional[tuple[Any, Any]]:
        """最近一次经智能体入口的 `(标识, 输入)`；没有则为空。"""
        return self._last("agent")

    @property
    def workflow_call(self) -> Optional[tuple[Any, Any]]:
        """最近一次经工作流入口的 `(标识, 输入)`；没有则为空。"""
        return self._last("workflow")

    def _last(self, entry: str) -> Optional[tuple[Any, Any]]:
        hits = [call for call in self.calls if call["entry"] == entry]
        return (hits[-1]["agent_id"], hits[-1]["inputs"]) if hits else None


class ScriptedBatchRunner:
    """`RemoteBatchRunner` 端口的四个方法，签名逐字照端口：少一个关键字参数，产品传它时当场抛。

    `run_batch` 记下每批委派的标识；给了 `completed_content` 时每个委派都当作已完成回填这段内容，
    不给时不回填任何成员。其余三个方法：没有远端等待点、没有被占住的等待点可还、不写影子，
    调用记进 `ops`（方法名与成员标识）。
    不带回调认领：装配层按方法在不在判批次执行件是否兼任回灌，要兼任的用 `BackfillingBatchRunner`。
    """

    def __init__(self, completed_content: Optional[str] = None) -> None:
        self.completed_content = completed_content
        self.batches: list[list[str]] = []
        self.ops: list[str] = []

    async def run_batch(
        self, delegations: Iterable[Any], *, parent_context_id: str = "", parent_task_id: str = "",
        parent_trace_id: str = "", agent_id: str = "", call_depth: int = 0,
        on_member_output: Any = None, cancel_signal: Any = None, parent_request: Any = None,
    ) -> dict[str, MemberOutcome]:
        batch = list(delegations)
        self.batches.append([d.tool_call_id for d in batch])
        if self.completed_content is None:
            return {}
        return {
            d.tool_call_id: MemberOutcome(
                tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content=self.completed_content)
            for d in batch
        }

    async def waiting_member(
        self, *, parent_task_id: str, agent_id: str, tool_call_id: str, targeted_inputs: Any = None,
    ) -> None:
        self.ops.append(f"waiting_member:{tool_call_id}")
        return None

    async def release_wait_point(
        self, *, parent_task_id: str, agent_id: str, tool_call_id: str, claim: str = "",
    ) -> None:
        self.ops.append(f"release_wait_point:{tool_call_id}")
        return None

    async def complete_resume(
        self, *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
    ) -> None:
        self.ops.append(f"complete_resume:{','.join(tool_call_ids)}")
        return None


class BackfillingBatchRunner(ScriptedBatchRunner):
    """同时满足批次执行与回调回灌两个端口：`claim_callback` 恒认领，并记进 `claimed`。

    判据要断言的是「回灌真的到达了南向」——只读响应体不够，编排入口没接回灌方法时接收器同样返回受理。
    """

    def __init__(self, completed_content: Optional[str] = None) -> None:
        super().__init__(completed_content)
        self.claimed: list[tuple[str, Any]] = []

    async def claim_callback(self, remote_task_id: str, payload: Any) -> bool:
        self.claimed.append((remote_task_id, payload))
        return True


class AllowAllAuthorizer:
    """回调鉴权端口的一律放行实现：用在验的不是鉴权的判据里，鉴权自有其判据。"""

    def __init__(self) -> None:
        self.asked = 0

    async def authorize(self, headers: dict, body: dict) -> bool:
        self.asked += 1
        return True


class DenyAllAuthorizer:
    """回调鉴权端口的一律拒绝实现。`called` 记下是否被问过：区分「鉴权拒了」与「根本没走到鉴权」。"""

    def __init__(self) -> None:
        self.called = False

    async def authorize(self, headers: dict, body: dict) -> bool:
        self.called = True
        return False


class RecordingPushSender:
    """协议库 `PushNotificationSender` 的投递面：`send_notification(task_id, event)`，签名逐字照协议库。

    推送能力位取投递件与回灌之与，缺投递件时卡片不得声明推送，故装配判据要给它。投递按顺序记进 `sent`。
    """

    def __init__(self) -> None:
        self.sent: list[tuple[str, Any]] = []

    async def send_notification(self, task_id: str, event: Any) -> None:
        self.sent.append((task_id, event))


class RecordingAuditSink:
    """护栏审计落地端口 `GuardrailAuditSink.write(record)`：落地的记录按顺序记进 `records`。"""

    def __init__(self) -> None:
        self.records: list[Any] = []

    async def write(self, record: Any) -> None:
        self.records.append(record)


class TaskPage:
    """协议库 `ListTasksResponse` 的读法：`tasks` 与 `next_page_token`。"""

    def __init__(self, tasks: list[Any]) -> None:
        self.tasks = tasks
        self.next_page_token = ""


class RecordingTaskStore:
    """协议库 `TaskStore` 的字典实现，四个方法的参数面逐字照协议库抽象类：参数全部必需。

    替身比真实实现宽松，产品少传参数的缺陷就会被它吸收：回调认领曾因 `list` 只传一个参数
    而对任何真实存储失效，当时的替身把两个参数都写成可选，整组判据全绿。

    `ops` 按发生顺序记 `get:<标识>`、`save:<标识>`、`delete:<标识>`、`list`。
    """

    def __init__(self) -> None:
        self.tasks: dict[str, Any] = {}
        self.ops: list[str] = []

    async def get(self, task_id: str, context: Any) -> Any:
        self.ops.append(f"get:{task_id}")
        return self.tasks.get(task_id)

    async def save(self, task: Any, context: Any) -> None:
        self.ops.append(f"save:{task.id}")
        self.tasks[task.id] = task

    async def delete(self, task_id: str, context: Any) -> None:
        self.ops.append(f"delete:{task_id}")
        self.tasks.pop(task_id, None)

    async def list(self, params: Any, context: Any) -> TaskPage:
        self.ops.append("list")
        return TaskPage(list(self.tasks.values()))


class YieldingTaskStore(RecordingTaskStore):
    """读写前各让出一次事件循环，复现真实 Redis 往返的调度形态。

    不让出就测不到并发覆盖缺陷：`asyncio` 单线程协作式调度下，没有 await 点的读改写天然原子。
    """

    async def get(self, task_id: str, context: Any) -> Any:
        await asyncio.sleep(0)
        return await super().get(task_id, context)

    async def save(self, task: Any, context: Any) -> None:
        await asyncio.sleep(0)
        await super().save(task, context)


__all__ = [
    "AllowAllAuthorizer",
    "BackfillingBatchRunner",
    "ConformingHandler",
    "ConformingCache",
    "ConformingOrchestrator",
    "DenyAllAuthorizer",
    "FakeRequestContext",
    "RecordingAuditSink",
    "RecordingEventQueue",
    "RecordingPushSender",
    "RecordingTaskStore",
    "ScriptedBatchRunner",
    "ScriptedRunner",
    "TaskPage",
    "YieldingTaskStore",
]
