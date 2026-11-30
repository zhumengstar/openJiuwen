# coding: utf-8

"""远端事件的投射轨（FEAT-027 §5）。

## 这是什么

一次远端调用的事件流经过这里，变成上游 SSE 上带来源标签的帧。三件事：

1. **首次获知下游 taskId** 时发一条委派边（`CL-33b1dbf1a506`）
2. **每帧下游产物**按「有没有标签」二分：有则原样保留，无则打上本跳的生产者标签（`CL-2724da869d30`、`CL-a0de59d11945`）
3. **下游状态**投射为状态帧，并施加去重与终态保护（`CL-9d15caed46fe`、`CL-776ec6ac2f7c`）

## 一次调用一条轨

轨是**请求级**的：它持有的四样东西（委派是否已发、下游 taskId、上一次状态、是否已达终态）
只在这一次远端调用的事件流消费期间有意义。多个成员并发时各持一条轨，
**成员之间没有共享可变状态**，故不需要跨成员的锁——终态保护**以该调用成员为粒度**
（`CL-ca1f5c50e3ca`），其时点由 `CL-776ec6ac2f7c` 定，这个结构对两者天然对齐。

同一条轨内部也不需要锁：一个成员的事件来自单条异步迭代器，逐帧顺序消费，
**同一条轨不存在并发进入**。

## 为什么不碰批次结算

`CL-80333933650b` 要求流式投射不改变 all-settled 汇聚与结果回填。本件因此只产出帧，
不读也不写批次的结算状态——批次的终局判定读的是成员的最终结果，与投射帧是两条路径。
"""
from __future__ import annotations

import uuid
from typing import Any, Mapping, Sequence

from agent_runtime.adapters.a2a_wire import TERMINAL_RESULT_META_KEY
from agent_runtime.domain.agent_event import (
    AGENT_EVENT_KEY,
    AgentEvent,
    AgentEventType,
    AgentRef,
    has_agent_event,
    normalize_state,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.remote import RemoteArtifact

#: 本跳的终局标记键，投射时剥掉（上游 `forwardRemoteArtifact` 剥 `TERMINAL_RESULT_METADATA`）。
#: 取值取自适配层根的共用件，须与入站侧所打的 `_agentcore_terminal` 同值，
#: 否则多跳投射时剥不掉、会原样上行。沿革见台账 NAR-0295。
_TERMINAL_RESULT_KEY = TERMINAL_RESULT_META_KEY

#: 终态集合（`CL-776ec6ac2f7c`）。归一后的小写名。
_TERMINAL_STATES = frozenset({"completed", "failed", "canceled", "rejected"})


class RemoteProtocolError(RuntimeError):
    """下游事件违反 A2A 约定。

    与传输故障分开：传输故障可以退避重试，协议错误重试多少次都还是错的，
    须让该成员失败并让调用方看到原因。
    """


#: 下游产物的形态定义在端口层（`agent_runtime/ports/remote.py`）——它是投射器
#: 协议的入参类型，两处各定义一份会让「端口声明的那个」与「实现收的那个」
#: 悄悄分叉，而类型检查看不出来（结构相同即通过）。此处只做转出，不重定义。


class AgentEventRail:
    """一次远端调用的事件投射轨。"""

    def __init__(
        self,
        *,
        local_agent_id: str,
        parent_task_id: str,
        remote_agent_id: str,
        enabled: bool = True,
        remote_task_id: str = "",
    ) -> None:
        self._local_agent_id = local_agent_id
        self._parent_task_id = parent_task_id
        #: 成员标识只取配置的 agentName，**不回退到工具名**（`CL-7b37559001c3` 末句：
        #: 「tool name 回退在当前版本不作为 `agentEvent.source.agentId` 的合法取值」）。
        #: 上游确有该回退，权威对它作了收紧；差异登记在
        #: `internal/ledger/ISSUE-LEDGER.md` 的「FEAT-027 承接与上游的两条差异」。
        #:
        #: **空值不在这里拦**：构造 `AgentEvent` 时 `source.agentId` 必填非空会抛，
        #: 那是唯一的判定处。在这里再拦一次会让同一条规则有两个执行点，
        #: 改了一处漏另一处时表现为「有时拦有时不拦」。
        self._remote_agent_id = remote_agent_id
        self._enabled = enabled

        #: 续轮建轨时带入首轮的远端标识，**只用于一致性校验**：续轮远端回来的标识与它
        #: 不一致时按 `CL-83fbc8173752` 判协议错误（上游 `MemberEventObserver` 的
        #: `observeRemoteTask` 同样先比对成员已有的 `remoteTaskId`）。
        #:
        #: **委派边照发一次**：轨与调用一一对应，续轮是一次新的调用。上游每次调用新建观察者，
        #: 是否已发委派边记在观察者的实例字段 `isDelegationPublished` 上，发不发只看它，
        #: 与成员有没有 `remoteTaskId` 无关；
        #: 上游 L2 `Feat-Func-027` §3.1（直接下游流式事件投射）：「delegation 只在 observer
        #: 生命周期内发布一次」。续轮这一条的产物标识与首轮相同（`delegation:{父任务}:{远端任务}`）。
        self._remote_task_id = remote_task_id
        self._delegation_published = False
        self._last_state = ""
        self._last_parts: tuple[str, ...] = ()
        self._terminal_reached = False

    # ── 委派边 ────────────────────────────────────────────────────────

    def observe_remote_task(self, remote_task_id: str) -> list[QueryChunk]:
        """捕获下游 taskId、校验一致性、首发委派边。三件事在同一处完成。

        **「委派边先于该子 Task 的首个状态或产物」这条承诺由结构保证**
        （`CL-0a4248ccbb3d`）：本方法是每帧进入投射之前的必经点，委派边在它内部产出，
        而该帧的投射结果在它返回之后才产出。顺序由控制流决定，
        没有一条路径能让某帧绕过它。

        抛 `RemoteProtocolError`：taskId 为空，或与首次记录的不一致（`CL-83fbc8173752`）。
        """
        if not remote_task_id:
            # 依据 `CL-d80e43209be5`（source.taskId 必填非空）。
            raise RemoteProtocolError("远端事件的 task id 为空，无法作为事件来源标识")
        if self._remote_task_id and self._remote_task_id != remote_task_id:
            raise RemoteProtocolError(
                # 依据 `CL-83fbc8173752`（taskId 一致性）。
                f"远端事件的 task id 与本次调用已记录的不符："
                f"已记录 {self._remote_task_id}，本次 {remote_task_id}"
            )
        self._remote_task_id = remote_task_id

        if not self._enabled or self._delegation_published:
            return []
        self._delegation_published = True
        return [self._delegation_chunk(remote_task_id)]

    def _delegation_chunk(self, remote_task_id: str) -> QueryChunk:
        event = AgentEvent(
            type=AgentEventType.DELEGATION,
            source=AgentRef(agent_id=self._local_agent_id, task_id=self._parent_task_id),
            target=AgentRef(agent_id=self._remote_agent_id, task_id=remote_task_id),
        )
        # 正文为空时客户端拿到空产物、无法渲染这条边，故给固定文案（照上游）。
        # **正文是固定的控制面文案，不承载业务正文**（`CL-33b1dbf1a506` 末句：
        # 「delegation 是控制面消息，不承载业务数据正文」）。上游把成员的调用消息
        # 放进这里，权威对它作了收紧；差异登记在 `internal/ledger/ISSUE-LEDGER.md`。
        #
        # 理由在权威之外也独立成立：委派边经任意多跳原样透传到客户端，正文带着
        # 用户的原始查询，等于让调用链上每一跳的客户端都看到它——而那份查询
        # 本该只到它被委派去的那个 Agent。
        text = f"任务已委派给 {self._remote_agent_id}"
        return self._chunk(
            artifact_id=f"delegation:{self._parent_task_id}:{remote_task_id}",
            content=text,
            metadata={},
            event=event,
        )

    # ── 产物投射 ──────────────────────────────────────────────────────

    def project_artifact(self, artifact: RemoteArtifact) -> QueryChunk | None:
        """投射一帧下游产物。

        返回 None 表示该帧被终态保护挡下（`CL-776ec6ac2f7c`）——已投过终态的 source
        后续迟到的产物不再向上游投。

        **保留与注入的判据是标签值是否为空（上游 `existingEvent == null`），不是内容对不对**：按内容判会让多跳链路上
        C1 的残缺标签被本跳「修正」成指向本跳，`CL-a0de59d11945` 的「经 B1、A 透传后
        仍看到 C1」就不成立。
        """
        if self._terminal_reached:
            return None

        metadata = dict(artifact.metadata or {})
        metadata.pop(_TERMINAL_RESULT_KEY, None)   # 内部标记不外泄

        if has_agent_event(metadata):
            # 已有标签一律原样透传，本跳不解析、不校验、不评判：权威 `FEAT-027`「已有标签保留」
            # MUST 与 §5.11「中间 Runtime 责任」逐字为「不区分已知或未知 `type`，
            # 不解析或校验内部结构，原样保留 metadata 和 Artifact identity。**已有标签即使不完整，
            # 也不得因此把远端调用成员判定为失败或改变 fan-in 业务结果**」。
            # 校验只落在本跳自己生成标签时（§5.11「生产者责任」），见下方注入分支。
            # 沿革见台账 NAR-0296。
            return self._chunk(
                artifact_id=artifact.artifact_id,
                content=artifact.content,
                metadata=metadata,
                event=None,
            )
        # 走到这里即「没有标签」，含键在值空的情形：空值键不随元数据带出去
        # （上游注入时以新标签覆盖同一键，效果相同）。
        metadata.pop(AGENT_EVENT_KEY, None)
        if not self._enabled:
            return self._chunk(
                artifact_id=artifact.artifact_id,
                content=artifact.content,
                metadata=metadata,
                event=None,
            )

        event = AgentEvent(
            type=AgentEventType.OUTPUT,
            source=AgentRef(agent_id=self._remote_agent_id, task_id=artifact.task_id),
        )
        return self._chunk(
            artifact_id=f"remote:{self._remote_agent_id}:{artifact.task_id}:{artifact.artifact_id}",
            content=artifact.content,
            metadata=metadata,
            event=event,
        )

    # ── 状态投射 ──────────────────────────────────────────────────────

    def observe_status(
        self, task_id: str, raw_state: str, *, parts: Sequence[str] = ()
    ) -> list[QueryChunk]:
        """投射一帧下游状态，并施加两道过滤。

        两道过滤的判据不同：**去重**看 state 与正文是否都与上一次相同
        （`CL-bd925ae5dbf4` 明写不同 message 的同名 state 各投一次——进度文案变化有信息量）；
        **终态保护**只看是否已达终态（`CL-776ec6ac2f7c`）。
        """
        if not self._enabled or self._terminal_reached:
            return []

        state = normalize_state(raw_state)
        # 正文为空时用状态名，否则客户端拿到空产物、无法渲染（照上游 onStatus）。
        text = list(parts) or [state]
        signature = tuple(text)
        if state == self._last_state and signature == self._last_parts:
            return []

        self._last_state = state
        self._last_parts = signature
        if state in _TERMINAL_STATES:
            self._terminal_reached = True

        event = AgentEvent(
            type=AgentEventType.STATUS,
            source=AgentRef(agent_id=self._remote_agent_id, task_id=task_id),
            state=state,
        )
        # 同一 source 会投多帧状态，标识必须互不相同（照上游带随机段）。
        return [
            self._chunk(
                artifact_id=f"status:{self._remote_agent_id}:{task_id}:{uuid.uuid4()}",
                content=text[0] if text else state,
                metadata={},
                event=event,
            )
        ]

    # ── 帧构造 ────────────────────────────────────────────────────────

    @staticmethod
    def _chunk(
        *,
        artifact_id: str,
        content: Any,
        metadata: Mapping[str, Any],
        event: AgentEvent | None,
    ) -> QueryChunk:
        """组一帧领域结果。

        **标签走 `data` 而不是顶层新字段**：`QueryChunk` 的顶层字段面是既定兼容锚
        （见 `agent_runtime/domain/result.py` 的类文档），载荷一律进 `data`。
        本特性是新增能力，没有理由动一个为兼容而立的约束。
        """
        payload: dict[str, Any] = {
            "content": content,
            "artifactId": artifact_id,
            "metadata": dict(metadata),
        }
        if event is not None:
            payload[AGENT_EVENT_KEY] = event.to_wire()
        elif metadata.get(AGENT_EVENT_KEY) is not None:
            # 保留分支：下游标签**原样带出，一个字段都不改写**。
            # **本方法不解析、不校验它**——中间 Runtime 对已有标签不区分已知或未知
            # type，原样保留，不完整也不据此判成员失败（`CL-915efcf791a1`、
            # `CL-a0de59d11945`）。此处若解析，等于把已撤掉的合法性判定又加回来。
            payload[AGENT_EVENT_KEY] = metadata[AGENT_EVENT_KEY]
        return QueryChunk(type=QueryChunk.TYPE_REMOTE_AGENT_OUTPUT, data=payload)
