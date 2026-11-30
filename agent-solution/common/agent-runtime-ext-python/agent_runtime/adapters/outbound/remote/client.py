# coding: utf-8

"""远程 A2A 流式调用（FEAT-004 §2：工具触发时以 SendStreamingMessage 语义调远端）。

RemoteAgentClient 经 a2a-sdk 客户端向远端 A2A Agent 发起流式调用，把远端 StreamResponse
（task/status_update/artifact_update）映射为 QueryChunk 流——即 inbound chunk_mapper
的逆：
  artifact_update → OUTPUT（DataPart frame 还原 type/content/plugin/data）
  status_update COMPLETED → COMPLETED；FAILED／CANCELED／REJECTED → 错误帧（类别照上游 resultCategory）；
    INPUT_REQUIRED／AUTH_REQUIRED → INTERRUPTED（远端中断
    投影为父 Task 中断，权威 FEAT-004 §5.1 父任务等待与恢复语义）
**流关闭无终态不合成 COMPLETED**（§5：不得误报 completed）；COMPLETED 只由远端终态承载。
metadata 受控转发（调用方按白名单传入）。a2a-sdk 绑定隔离本 adapter。
"""
from __future__ import annotations

import json
import logging
import uuid
from collections.abc import Mapping
from typing import Any, AsyncIterator, Callable, Optional, Sequence

from agent_runtime.adapters.a2a_wire import (
    ERROR_METADATA_KEY,
    TERMINAL_RESULT_META_KEY,
    response_metadata_of,
)
from agent_runtime.adapters.outbound.remote.agent_event_rail import RemoteArtifact
from agent_runtime.adapters.outbound.remote.part_content import (
    business_parts_text,
    task_result_text,
)
from agent_runtime.domain.agent_event import AGENT_EVENT_KEY
from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.message_part import MessagePart
from agent_runtime.domain.remote.delegation import (
    REMOTE_ERROR_FIELD,
    REMOTE_RESPONSE_METADATA_FIELD,
    RemoteFailureDescriptor,
    remote_result_category,
)
from agent_runtime.domain.result import QueryChunk

#: Task 型事件的载荷种类（`CL-83fbc8173752` 说的「Task 型事件」）。
#:
#: **按种类判而不是按「有没有 taskId」判**：后者会把「缺 taskId」这件事
#: 变成「不是 Task 型事件」，于是该报协议错误的形态被静默跳过。
_TASK_SHAPED_PAYLOADS = frozenset({"status_update", "artifact_update", "task"})

_logger = logging.getLogger(__name__)


class RemoteAgentClient:
    """向单个远端 A2A Agent 发起流式调用并归一结果（a2a-sdk Client 注入，duck-typed）。"""

    def __init__(
        self, a2a_client: Any, *, event_rail: Any = None,
        message_metadata_for: Optional[Callable[[str], dict]] = None,
    ) -> None:
        #: 注入的协议库客户端（duck-typed；send_message → AsyncIterator[StreamResponse]）。
        self.client = a2a_client
        #: 按会话标识取出站消息要带的元数据（DFX-001 批二的 `parent_run_id`，由装配处从传播副索引给）。
        #: **在构造请求时写进消息**，不在 httpx 钩子里改已造好的请求体：钩子改体只能换发送用的 `stream`，
        #: `request.content` 仍是旧体，宿主排在后面的请求钩子（例如按体签名）读到的就与发出去的不一致。
        self._message_metadata_for = message_metadata_for
        self._remote_task_id = ""  # 远端 Task id（从事件捕获，供取消级联）
        #: FEAT-027 事件投射轨。**可选注入**：不传时本件的行为与本特性引入前逐帧一致，
        #: 故既有调用方与既有判据不受影响（详设 §6.2 的开关在装配处生效）。
        self._event_rail = event_rail
        #: 出站消息标识，**每个实例取一次**。本件由装配处的工厂按调用新建（一次调用一个实例），
        #: 同一实例上再次 `stream()` 只会是首投重发——上游 `A2ARemoteAgentClient` 在
        #: `prepareCall` 里构造一次请求参数、重发时原样再发，消息标识因此逐次相同；
        #: 按次现取会让远端把每次重发看成一条新消息。
        self._message_id = str(uuid.uuid4())
        self._delivery_acknowledged = False
        #: 远端产物按到达累积成的任务产物（协议 JSON 形态），照上游协议库 `ClientTaskManager.appendArtifactToTask`：
        #: 上游完成时的结果文本取自这份累积（`tue.getTask()`），见 `_accumulate_artifact`。按产物标识保序。
        self._artifacts: dict[str, dict[str, Any]] = {}
        #: 远端 Task 的元数据按帧累积（task 帧整份重置、status_update 帧合并），照上游协议库
        #: `ClientTaskManager` 对合并 Task 的处理：完成态的响应元数据从合并后的 Task 读，而非只读
        #: 当前状态事件（Feat-Func-001b §4.4，上游 `extractTaskResponseMetadata(outcome.task())`）。
        self._task_metadata: dict[str, Any] = {}

    @property
    def remote_task_id(self) -> str:
        return self._remote_task_id

    @property
    def delivery_acknowledged(self) -> bool:
        """远端是否已受理最近一次 `stream()` 投递：回过任何事件，或已回 2xx 建立了事件流。

        断流降级据它判首投能否重发：受理之后的中断不重发。两种受理信号：

        - 回过事件（哪怕是不产结果块的任务对象或进行中状态）；
        - **还没回事件，但远端已回 2xx、事件流已建立**，随后在读流时断开。上游
          `A2ARemoteAgentClient.submitInvocation` 只重发 `sendMessage` 同步抛出的失败，
          流建立之后经回调浮出的失败不重发（源码注释：重发可能让远端把任务跑两遍）。

        **不能用「是否已知远端任务标识」代替**——续轮在投递前就预置了标识，那会把续轮首投的
        5xx 误当成已受理。
        """
        return self._delivery_acknowledged

    async def stream(
        self,
        text: str,
        *,
        context_id: str = "",
        metadata: Optional[dict] = None,
        session_context: Optional[dict] = None,
        parts: Sequence[MessagePart] = (),
        task_id: str = "",
    ) -> AsyncIterator[QueryChunk]:
        """发起一次南向调用。

        参数 session_context：会话上下文五字段（Feat-Func-004b §2.3.1）。
        **本件不读存储**——它是传输件，取数由调用编排件在发起前做好。
        传 None 时只发文本片段，与不带上下文的调用形态一致。

        参数 task_id：续轮要续接的远端 Task 标识，首轮为空。非空时写进出站消息，
        远端据它把本条消息判为同 Task 续接，而不是新建一个 Task。

        参数 parts：本次调用要带给远端的中立片段（Feat-Func-036b §4.8），
        在 `_build_request` 里按 §5.2 逆映射为协议库片段。**缺省空元组**，
        此时出站消息与本批之前逐字节相同。
        """
        if task_id:
            # 续轮一开始就已知远端标识：首帧到达前发生的取消与断流降级都要用它。
            self._remote_task_id = task_id
        message_metadata = (
            self._message_metadata_for(context_id) if self._message_metadata_for and context_id else None
        )
        request = self._build_request(
            text, context_id, metadata or {},
            session_context=session_context, parts=parts, task_id=task_id,
            message_id=self._message_id, message_metadata=message_metadata,
        )
        self._delivery_acknowledged = False
        # Java每次sendMessage新建ClientTaskManager，重发/新流不复用旧流产物与元数据。
        self._artifacts.clear()
        self._task_metadata.clear()
        try:
            async for resp in self.client.send_message(request):
                self._delivery_acknowledged = True
                self._capture_task_id(resp)
                self._accumulate_artifact(resp)
                for chunk in self._project(resp):
                    yield chunk
                result = self._map(
                    resp, task_text_of=self._task_text, task_metadata=self._task_metadata
                )
                if result is not None:
                    labeled = self._label(resp, result)
                    if labeled is not None:
                        yield labeled
        except Exception as exc:
            # 远端已回 2xx、事件流已建立、首个事件前断开：已受理，断流降级据此不重发（见属性说明）。
            # 异常原样上抛，只补记受理。
            if _broke_inside_established_event_stream(exc):
                self._delivery_acknowledged = True
            # **非流式应答里的 JSON-RPC 错误带上结构化 `data`**（待修清单 N43，见 `_with_error_details`）；
            # 流式时不带，上游流内错误的消息只有远端原文。
            detailed = None if self.is_streaming() else _with_error_details(exc)
            if detailed is not None:
                raise detailed from None
            raise

    def _project(self, resp: Any) -> list[QueryChunk]:
        """产出 FEAT-027 的投射帧：委派边与状态帧。

        **委派边必须在任何其他帧之前产出**（`CL-0a4248ccbb3d`）——本方法在每帧
        映射之前被调用，委派边在其中最先产出，顺序由控制流保证。

        状态帧是**额外**的一帧，不替代 `_map` 对状态的业务映射：`_map` 把终态映射成
        终答或错误，那是本仓批次结算要的；状态帧描述的是下游状态到达这件事本身，
        两者服务不同的消费方（`CL-9d15caed46fe` 与 FEAT-004 的 fan-in 各取所需）。
        """
        rail = self._event_rail
        if rail is None:
            return []
        out: list[QueryChunk] = []
        which = resp.WhichOneof("payload")
        # **判别依据是事件类型，不是「有没有拿到 taskId」**（`CL-83fbc8173752`：
        # 「若远端已经产生 Task 型事件，后续事件 taskId 缺失或不一致，
        # 按协议错误处理」）。
        #
        # 按「拿没拿到」判时，缺 taskId 的 Task 型事件被静默跳过——
        # 那一帧的来源信息凭空消失，父流上看不出下游产过它，而排查时没有线索。
        # 轨的协议错误分支也因此在生产路径上零调用点。
        # **取值与判别分开**：下方状态帧要用这个标识，而「要不要走轨」
        # 由事件类型决定，不由这个值是否为空决定。
        task_id = self._task_id_of(resp)
        if which in _TASK_SHAPED_PAYLOADS:
            out.extend(rail.observe_remote_task(task_id))
        status = None
        if which == "status_update":
            status = resp.status_update.status
        elif which == "task" and self.is_streaming():
            # 流式时任务对象同样投一帧状态（待修清单 N97），照上游 `handleOutcomeTask`
            # 在 `isStreaming` 时 `eventObserver.onStatus(...)`：
            # 远端以任务对象报告状态时父流上才看得到下游状态。非流式应答不投，上游同。
            # 沿革见台账 NAR-0340。
            status = resp.task.status
        if status is not None:
            text = _status_text(status)
            out.extend(
                rail.observe_status(
                    task_id, _state_name(status.state), parts=[text] if text else []
                )
            )
        return out

    def is_streaming(self) -> bool:
        """本次调用是否流式，照协议库 `BaseClient.send_message` 的判法：客户端配置与远端卡片都声明流式。

        注入的客户端不带这两项时（测试替身）按流式看待——替身模拟的是 `send_message` 逐帧产出的形态。
        """
        # 公开名优先：安全代理（`SecuredA2AClient`）只暴露 `config`／`card`，只读私有名会把受保护
        # 目标的非流式调用判成流式；协议库 `BaseClient` 只有私有名，故回退。沿革见台账 NAR-0341。
        config = getattr(self.client, "config", None)
        card = getattr(self.client, "card", None)
        if config is None:
            config = getattr(self.client, "_config", None)
        if card is None:
            card = getattr(self.client, "_card", None)
        if config is None or card is None:
            return True
        capabilities = getattr(card, "capabilities", None)
        return bool(getattr(config, "streaming", True)) and bool(getattr(capabilities, "streaming", False))

    def _label(self, resp: Any, result: QueryChunk) -> Optional[QueryChunk]:
        """给产物帧贴上生产者标签；**终态之后迟到的产物返回空表示不投**。

        **标签合并进同一帧，不另发一帧**：一帧下游产物对应一帧上游产物，
        另发一帧会让客户端看到成对的重复内容。合并的两个键取自投射轨的产出
        （`agentEvent` 与改写后的 `artifactId`），其余载荷仍由 `_map` 决定。
        """
        rail = self._event_rail
        if rail is None or resp.WhichOneof("payload") != "artifact_update":
            return result
        update = resp.artifact_update
        projected = rail.project_artifact(
            RemoteArtifact(
                task_id=update.task_id,
                artifact_id=update.artifact.artifact_id,
                metadata=_struct_metadata(update.artifact),
            )
        )
        if projected is None:
            # 终态保护挡下即整帧不投（`CL-776ec6ac2f7c`：已投射终态 status 后不再投射该 source
            # 迟到的 status 或 output），不只挡标签——否则下游已收尾、父流上又冒出它的产物。
            # 沿革见台账 NAR-0342。
            return None
        data = dict(result.data)
        for key in (AGENT_EVENT_KEY, "artifactId"):
            if key in projected.data:
                data[key] = projected.data[key]
        return QueryChunk(type=result.type, data=data)

    @staticmethod
    def _task_id_of(resp: Any) -> str:
        which = resp.WhichOneof("payload")
        if which == "status_update":
            return str(resp.status_update.task_id or "")
        if which == "artifact_update":
            return str(resp.artifact_update.task_id or "")
        if which == "task":
            return str(resp.task.id or "")
        return ""

    def _capture_task_id(self, resp: Any) -> None:
        which = resp.WhichOneof("payload")
        tid = ""
        if which == "status_update":
            tid = resp.status_update.task_id
        elif which == "artifact_update":
            tid = resp.artifact_update.task_id
        elif which == "task":
            tid = resp.task.id
        elif which == "message":
            tid = resp.message.task_id
        if tid:
            self._remote_task_id = tid

    async def subscribe(self, task_id: str) -> AsyncIterator[QueryChunk]:
        """重订阅已受理的远端任务（Feat-Func-004b §7.4.1）。

        断流恢复走这条，**不重新发起**——远端已在跑，重发会让它把同一份工作跑两遍。
        唯一的重新发起是远端对首投一个事件都没回过时的传输故障重发，
        见 `resilient_stream` 模块文档「唯一的例外」一节。
        订阅返回的是远端自订阅时刻起的后续事件，已推送过的不在其中，
        「已产出的块不重发」由此天然成立（§7.4.4）。

        远端不支持订阅时由 a2a-sdk 抛出，调用方据此落到下一级——**不支持不是失败**。
        """
        from a2a.types.a2a_pb2 import SubscribeToTaskRequest  # noqa: PLC0415

        # **重连之后的帧同样要投射与贴标签**（`CL-2724da869d30`／`:39`）。
        #
        # 只做映射不做投射时，断流之前的帧带标签、之后的每一帧都不带；
        # 多跳链路上更糟——下游已经贴好的嵌套标签在重连之后被整个丢弃，
        # 父流上再也看不出那些产物来自哪一跳。
        #
        # 而断流重连在生产上是常态（`resilient_stream` 的降级链正是为它而设），
        # 这条路径一旦触发，标签体系整个失效。
        #
        # 投射轨仍属于同一次调用；任务产物则照Java subscribeToTask的新ClientTaskManager重建。
        # 首帧可能直接是状态或产物更新，不能等到Task快照出现才清掉上一条流的累积。
        self._artifacts.clear()
        self._task_metadata.clear()
        async for resp in self.client.subscribe(SubscribeToTaskRequest(id=task_id)):
            self._capture_task_id(resp)
            self._accumulate_artifact(resp)
            for chunk in self._project(resp):
                yield chunk
            result = self._map(
                resp, task_text_of=self._task_text, task_metadata=self._task_metadata
            )
            if result is not None:
                labeled = self._label(resp, result)
                if labeled is not None:
                    yield labeled

    async def fetch_final(self, task_id: str) -> Optional[QueryChunk]:
        """按远端任务标识查询终态（Feat-Func-004b §7.4 第二级）。

        订阅耗尽或不受支持后走这条。远端仍在中间态（提交、执行中）时返回 None、不抛出，是否判失败
        由调用方决定（编排语义，不在传输层）。远端已落结局的一律给出结局（待修清单 N90），照上游
        `completeTaskOutcome`、与流式映射同一套（`_unfinished_outcome`）：完成态为终答帧；失败、
        取消、拒绝为带类别的错误帧；要求输入、要求鉴权为中断帧。沿革见台账 NAR-0343。
        """
        from a2a.types.a2a_pb2 import GetTaskRequest  # noqa: PLC0415

        try:
            task = await self.client.get_task(GetTaskRequest(id=task_id))
        except Exception as exc:
            # 查终态是一次普通请求：远端回的 JSON-RPC 错误照上游带上结构化 `data`（待修清单 N43）。
            detailed = _with_error_details(exc)
            if detailed is not None:
                raise detailed from None
            raise
        return _task_outcome(task)

    async def get_task_payload(self, task_id: str) -> Optional[dict]:
        """按远端任务标识查完整结果，返回回调载荷形态的 dict（详设 §4.3 回查补齐）。

        返回 None 表示底层 `get_task` 返回 None、或已取到任务但仍在非终态；其余异常
        （含底层抛的 `TaskNotFoundError`，即任务不存在）**原样上抛，不在此转 None**——
        把「不存在」归一成 None 的是协调件（`coordinator.get_task_payload` 捕获
        `TaskNotFoundError` 返回 None）。传输层失败同样原样上抛。
        超时由调用方控制（coordinator 层套 wait_for）。
        """
        from a2a.types.a2a_pb2 import (  # noqa: PLC0415
            TASK_STATE_CANCELED,
            TASK_STATE_COMPLETED,
            TASK_STATE_FAILED,
            TASK_STATE_REJECTED,
            GetTaskRequest,
        )
        from google.protobuf.json_format import MessageToDict  # noqa: PLC0415

        task = await self.client.get_task(GetTaskRequest(id=task_id))
        if task is None:
            return None
        terminal = {
            TASK_STATE_COMPLETED, TASK_STATE_FAILED,
            TASK_STATE_CANCELED, TASK_STATE_REJECTED,
        }
        if task.status.state not in terminal:
            return None
        task_dict = MessageToDict(task, preserving_proto_field_name=False)
        return {"result": {"task": task_dict}}

    async def cancel(self) -> None:
        """尽力向远端传播取消（FEAT-004 §5.1.4）：有 remote_task_id 才发 CancelTask。"""
        if not self._remote_task_id:
            return
        from a2a.types.a2a_pb2 import CancelTaskRequest

        try:
            await self.client.cancel_task(CancelTaskRequest(id=self._remote_task_id))
        except Exception:  # noqa: BLE001  取消是尽力而为，不因远端拒绝而抛（§5：不夸大为强制中断）
            pass

    @staticmethod
    def _build_request(
        text: str,
        context_id: str,
        metadata: dict,
        *,
        session_context: Optional[dict] = None,
        parts: Sequence[MessagePart] = (),
        task_id: str = "",
        message_id: str = "",
        message_metadata: Optional[dict] = None,
    ) -> Any:
        from a2a.types.a2a_pb2 import Message, Part, Role, SendMessageRequest

        part = Part()
        part.text = text
        outbound = [part]
        # **逆映射与次序是对外契约的一部分**（Feat-Func-036b §5.2）：
        # 首位恒为文本（远端按 `parts[0].text` 解析，位置固定），非文本片段依序
        # 跟随，附加文本再排在它们之后——文件要排在尾部上下文文本之前。
        appended_texts: list[Any] = []
        for item in parts or ():
            mapped = _wire_part_of(item, text)
            if mapped is None:
                continue
            if mapped.WhichOneof("content") == "text":
                appended_texts.append(mapped)
            else:
                outbound.append(mapped)
        outbound.extend(appended_texts)
        # **出站消息体是两个片段**（Feat-Func-004b §2.3.1）：文本承载输入，
        # 数据片段承载会话上下文。下游据 `sub_task_path` 算自己的调用深度——
        # 少这个片段，下游的深度收敛就失去依据。
        if session_context is not None:
            from google.protobuf.struct_pb2 import Struct, Value

            struct = Struct()
            struct.update({"session_context": session_context})
            value = Value()
            value.struct_value.CopyFrom(struct)
            data_part = Part()
            data_part.data.CopyFrom(value)
            outbound.append(data_part)
        # role 必须显式 ROLE_USER：真实 A2A 服务端校验入站消息角色，缺省 ROLE_UNSPECIFIED 被拒
        # （InvalidParams）。远端工具调用语义上是"父 Agent 作为用户向远端发起"，故 USER。
        # 消息标识由调用方给（同一次调用的重发要逐次相同，见 `__init__`）；不给时现取。
        msg = Message(message_id=message_id or str(uuid.uuid4()), role=Role.ROLE_USER, parts=outbound)
        if context_id:
            msg.context_id = context_id
        # **续轮携带原远端任务标识**（上游 L2 `Feat-Func-019` §5.2.1（A2A Client 状态与结果契约）：「续轮携带该成员的
        # `remoteTaskId`」；上游 `A2ARemoteAgentClient` 构造出站消息时同样写 `taskId`）。
        # 不带时远端按非同 Task 新建一个，原 Task 一直挂在要求输入态。
        if task_id:
            msg.task_id = task_id
        # 消息级元数据（`params.message.metadata`）：入站归一点从这里读 `parent_run_id`（见 `message_metadata_for`）。
        if message_metadata:
            msg.metadata.update(message_metadata)
        request = SendMessageRequest(message=msg)
        if metadata:
            request.metadata.update(metadata)  # 受控转发（调用方已按白名单裁剪）
        return request

    def _accumulate_artifact(self, resp: Any) -> None:
        """把远端的产物更新累积进本次调用的任务产物，照上游 a2a-java-sdk `Utils.appendArtifactToTask`。

        更新带「追加」时：产物标识已存在即把片段接到已有产物之后、metadata 以新的覆盖旧的合并；不存在即告警并
        丢弃该片段（上游「Ignoring chunk」）。不带「追加」时整份替换已存在的产物，否则新增（保持首次出现的次序）。
        **累积的是远端原样送来的产物**：本侧投射轨贴的标签只在转发出去的帧上，不进这里——上游结果取值只跳过
        远端自己带 `agentEvent` 的产物（`A2aPartContent.extractTaskResult`），本侧贴的标签不该让远端的业务产物落选。
        """
        which = resp.WhichOneof("payload")
        if which == "task":
            # Java 每次订阅新建 ClientTaskManager；首份 Task 保存整份快照，不叠加旧流残留。
            self._artifacts = {
                str(artifact.get("artifactId", "") or ""): artifact
                for artifact in _task_as_mapping(resp.task).get("artifacts", [])
            }
            # Task 帧是整份快照：响应元数据一并重置（照上游合并 Task 的 metadata）。
            self._task_metadata = dict(_struct_metadata(resp.task))
            return
        if which == "status_update":
            # 状态事件可能带元数据更新：合并进累积的 Task 元数据（后帧覆盖同键）。
            self._task_metadata.update(_struct_metadata(resp.status_update))
            return
        if which != "artifact_update":
            return
        from google.protobuf.json_format import MessageToDict  # noqa: PLC0415

        update = resp.artifact_update
        artifact = dict(MessageToDict(update.artifact))
        artifact_id = str(artifact.get("artifactId", "") or "")
        existing = self._artifacts.get(artifact_id)
        if update.append:
            if existing is None:
                _logger.warning("远端对不存在的产物 %s 发来追加片段，照上游丢弃", artifact_id)
                return
            existing.setdefault("parts", []).extend(artifact.get("parts") or [])
            if artifact.get("metadata"):
                existing["metadata"] = {**(existing.get("metadata") or {}), **artifact["metadata"]}
            return
        self._artifacts[artifact_id] = artifact

    def _task_text(self) -> str:
        """累积产物的业务结果文本（上游完成时的 `taskText`，`A2aPartContent.extractTaskResult`）。

        只在需要业务结果的终态帧惰性计算（经 `_map` 的 `task_text_of`），照上游
        `A2ARemoteAgentClient.completeTaskOutcome`：逐事件只追加产物，避免每个事件都重新序列化全部
        累积产物（开销随事件数平方增长，且在事件循环上同步执行）。沿革见台账 NAR-0344。
        """
        return task_result_text({"artifacts": list(self._artifacts.values())}, sort_keys=True)

    @staticmethod
    def _map(
        resp: Any, *, task_text_of: Optional[Callable[[], str]] = None,
        task_metadata: Optional[dict[str, Any]] = None,
    ) -> Optional[QueryChunk]:
        from a2a.types.a2a_pb2 import (
            TASK_STATE_CANCELED,
            TASK_STATE_COMPLETED,
            TASK_STATE_FAILED,
            TASK_STATE_REJECTED,
        )
        from google.protobuf.json_format import MessageToDict

        which = resp.WhichOneof("payload")
        if which == "artifact_update":
            artifact = resp.artifact_update.artifact
            parts = artifact.parts
            # **带上游终态标记的 artifact 就是终答块**（Feat-Func-002b §4.4）。上游
            # `A2aPartContent.extractTaskResult` 取结果分两级：带 `_agentcore_terminal` 的
            # artifact 优先、状态正文回落；本客户端同法——标记在，事件名就是终答，
            # 不管帧里写的是什么（Java 服务端的终答 artifact 帧里没有我方的事件名）。
            terminal = bool(_struct_metadata(artifact).get(TERMINAL_RESULT_META_KEY))
            # 按 part 的实际种类分派，不无条件当 DataPart 解：多跳链路上中间 runtime 投出的 FEAT-027
            # 三类事件都落 TextPart（`a2a/chunk_mapper.py` 的 `_remote_output_part`）；无条件取
            # `.data` 会得到空消息，随后 `.pop` 抛 `AttributeError`，整个成员调用失败。
            # 沿革见台账 NAR-0345。
            part = parts[0] if parts else None
            # oneof 的名字是 `content` 不是 `part`：写错时 protobuf 抛 ValueError，
            # 会被上层当成毒消息。沿革见台账 NAR-0346。
            kind = part.WhichOneof("content") if part is not None else None
            if kind == "data" and part is not None:
                raw = MessageToDict(part.data) or {}
                frame = dict(raw)
                event_type = str(frame.pop("type", "") or "")
                # **数据片段取到的事件名若正好是保留的完成事件名（completed），按普通业务
                # 产物处理**——完成帧只来自 COMPLETED 状态更新、任务对象、单消息响应三种
                # 载体（详设）。业务产物里的 "type":"completed" 不触发远端首完成锁定。
                # `is_completion` 还承载本地宿主的 completed 事件，故修在数据片段映射、
                # 不改 `is_completion`。
                if event_type == QueryChunk.EVENT_COMPLETED:
                    event_type = ""
                content = str(frame.pop("content", "") or "")
                plugin = str(frame.pop("plugin", "") or "")
                if terminal:
                    event_type = QueryChunk.EVENT_FINAL_ANSWER_CHUNK
                    if "content" not in raw and raw:
                        # **Java 服务端的结构化终答**：上游 `ChunkMapper.toBusinessPart` 对
                        # 非文本的业务值产 DataPart，part 里就是业务值本身、没有 `content` 键。
                        # 上游客户端 `A2aPartContent.extract` 对这种 part 整体序列化成 JSON 串
                        # 作字符串结果契约；本客户端同法，否则终答块正文为空、结构化正文
                        # 躺在 `data` 里没人读（Feat-Func-002b §4.4.3「终答块正文必非空」）。
                        # protobuf 的 map 两侧都不保证键序，本侧按键排序让同一份值总产同一串。
                        content = json.dumps(raw, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
                return QueryChunk.of_event(
                    event_type or "remote_output", content=content,
                    data=frame, plugin=plugin,
                )
            # 文本载体：正文原样透传，不猜它的结构。
            #
            # **不静默丢弃**：丢掉等于下游那一跳的产物在上游凭空消失，
            # 而对外表现是「远端什么都没返回」。
            text = str(getattr(part, "text", "") or "") if part is not None else ""
            return QueryChunk.of_event(
                QueryChunk.EVENT_FINAL_ANSWER_CHUNK if terminal else "remote_output",
                content=text, data={},
            )
        if which == "status_update":
            state = resp.status_update.status.state
            message = _status_text(resp.status_update.status)
            if state == TASK_STATE_COMPLETED:
                # 结果文本产物优先、状态消息回落（待修清单 N94），照上游 `completeTaskOutcome` 的
                # `taskText.isBlank() ? statusText : taskText`，`taskText` 取本次调用累积的远端产物
                # （参数 task_text_of）。只在完成态与状态正文为空的失败终态惰性取，见 `_task_text`。
                # 沿革见台账 NAR-0347。
                task_text = task_text_of() if task_text_of is not None else ""
                chunk = QueryChunk.of_completion(message if is_blank_text(task_text) else task_text)
                # 元数据从累积的 Task 读（task 帧重置 + status_update 帧合并），不只读当前状态事件：
                # 上游 `extractTaskResponseMetadata(outcome.task())` 读的是合并后的 Task。
                meta = response_metadata_of(
                    task_metadata if isinstance(task_metadata, Mapping) else None,
                    completed=True,
                )
                return _with_response_meta(chunk, meta)
            # 非完成终态与中断态：与查终态一级共用同一套映射（`_unfinished_outcome`，待修清单 N90）。
            # 失败正文空白时照 Java 取原始任务产物；不能交给投射后的增量，因为投射会将业务产物排除。
            if state in (TASK_STATE_FAILED, TASK_STATE_CANCELED, TASK_STATE_REJECTED) and is_blank_text(message):
                message = task_text_of() if task_text_of is not None else message
            return _unfinished_outcome(resp.status_update.status, failure_text=message)
        if which == "task":
            # 任务对象照上游 `handleOutcomeTask` → `completeTaskOutcome` 给出结局（待修清单 N92），
            # 与查终态同一个取值（`_task_outcome`）：卡片不声明流式时远端回的就是任务对象，流式首帧
            # 也常是；提交、执行中的任务对象不产结果帧，上游同。沿革见台账 NAR-0348。
            return _task_outcome(resp.task)
        if which == "message":
            # **消息即完成**，照上游 `handleOutcomeMessage`：`COMPLETED`，结果文本为 `A2aPartContent.extract`
            # （文本原样拼接、数据片段序列化成 JSON，`business_parts_text`）。远端对简单请求直接回一条消息而不建任务，
            # 是协议允许的形态（待修清单 N92）。
            parts = MessageToDict(resp.message).get("parts")
            chunk = QueryChunk.of_completion(business_parts_text(parts, sort_keys=True))
            meta = response_metadata_of(_struct_metadata(resp.message), completed=True)
            return _with_response_meta(chunk, meta)
        return None


def _with_error_details(exc: BaseException) -> Optional[BaseException]:
    """远端 JSON-RPC 错误带结构化 `data` 时，返回消息里拼上它的同类异常；不带或不是这类错误返回 ``None``。

    照上游协议库 a2a-java-sdk 1.0.0.Final：`JSONRPCTransport.unmarshalResponse`（非流式发送、查任务、取消等
    一次性请求的应答）在错误的 details 非空时抛 `error.getMessage() + ": " + error.getDetails()`，
    上游 `RemoteInvocationBatchMapper.safeMessage` 取这条消息回灌，并据它判限流与协议错误。details 取自
    `JSONRPCUtils.processError`：`data` 是对象即取它，是非空数组且首元素是对象即取首元素，其余不取。
    流式应答（`SSEEventListener` 把 `parseResponseEvent` 抛出的错误原样交出）不拼，调用方据此只在一次性请求上调本函数。

    **拼接的写法取 JSON，不取 Java 的 `Map.toString`**（`{k=v}`）：后者是 Java 集合的调试形态，
    数字还被 Gson 读成双精度；回灌给本地智能体的文案要的是 data 的内容，JSON 是它在 wire 上的原样。

    装配注册的JSON-RPC传输在SDK构造异常时保留所有错误码的data；这里不从异常文案反解析载荷。

    新异常与原异常同类型、同 `data`，不挂原因：下游据类型判「不支持」「参数不合法」，据「没有原因」判远端自报的错误。
    """
    from a2a.utils.errors import A2AError  # noqa: PLC0415

    if not isinstance(exc, A2AError):
        return None
    data = exc.data
    details: Any = None
    if isinstance(data, dict):
        details = data
    elif isinstance(data, list) and data and isinstance(data[0], dict):
        details = data[0]
    if not details:
        return None
    rendered = json.dumps(details, ensure_ascii=False, separators=(",", ":"), default=str)
    try:
        return type(exc)(f"{exc.message}: {rendered}", data=data)
    except TypeError:  # 构造签名不同的子类：不改写，原样上抛
        return None


def _wire_part_of(part: Any, main_text: str) -> Any:
    """中立片段 → 协议库片段（Feat-Func-036b §5.2）；形状不认识返回 ``None``。

    **`raw` 直接写字节，这一层不做 base64**：协议库的 `raw` 字段类型就是字节，
    base64 是 JSON 序列化时的事。在这里先编码一遍，wire 上会得到一个被编码两次
    的字符串，而远端按一次解码，拿到的是一串 base64 文本而不是文件内容。

    **与主文本重复的文本片段跳过**：远端不该收到两份同样的正文。

    **`data` 形状不符时整条丢掉，不降级为文本**——权威的禁止项之一就是
    「`data` 不序列化为文本」，回退成文本正是它点名禁止的那种降级。
    """
    from a2a.types.a2a_pb2 import Part  # noqa: PLC0415

    kind = str(getattr(part, "kind", "") or "")
    wire = Part()
    if kind == "raw":
        wire.raw = getattr(part, "raw", b"") or b""
    elif kind == "url":
        url = str(getattr(part, "url", "") or "")
        if not url:
            return None
        wire.url = url
    elif kind == "data":
        from google.protobuf.json_format import ParseDict  # noqa: PLC0415
        from google.protobuf.struct_pb2 import Value  # noqa: PLC0415

        value = Value()
        try:
            ParseDict(getattr(part, "data", None), value)
        except Exception:  # noqa: BLE001  见函数文档：不降级为文本
            return None
        wire.data.CopyFrom(value)
    else:
        body = str(getattr(part, "text", "") or "")
        if not body or body == main_text:
            return None
        wire.text = body
    # 共享元数据与内容并列，两类文件片段都要带——丢了它们，远端拿到一段字节
    # 却不知道它是什么文件、什么类型。
    filename = str(getattr(part, "filename", "") or "")
    if filename:
        wire.filename = filename
    media_type = str(getattr(part, "media_type", "") or "")
    if media_type:
        wire.media_type = media_type
    # 片段自带的 `metadata` 随片段上 wire（待修清单 B18），四种片段都带，照上游核心
    # `A2ARemoteAgentClient.toSdkPartOrEmpty`：是映射就交给协议库片段的构造，不是映射即不带
    # （Java 扩展出站只有单个文本片段，照核心）。表达不了的元数据只丢元数据、不丢片段：为附属
    # 信息丢掉整条内容代价倒置；上面 `data` 分支表达不了的是内容本身，故整条丢。
    # 沿革见台账 NAR-0349。
    metadata = getattr(part, "metadata", None)
    if isinstance(metadata, dict) and metadata:
        from google.protobuf.json_format import ParseDict  # noqa: PLC0415
        from google.protobuf.struct_pb2 import Struct  # noqa: PLC0415

        struct = Struct()
        try:
            ParseDict(metadata, struct)
        except Exception:  # noqa: BLE001  见上：只丢元数据
            _logger.warning("出站片段的元数据无法以协议库结构体表达，只丢元数据、片段照发（键 %s）", sorted(metadata))
        else:
            wire.metadata.CopyFrom(struct)
    return wire


def _status_text(status: Any) -> str:
    """状态消息的文本：**所有文本片段依次拼接**，无分隔符，非文本片段跳过（待修清单 N77）。

    照上游 `A2ARemoteAgentClient.extractText`：远端把一段话分成几个文本片段、或首片段是数据片段时，
    回灌、中断提示与失败文案仍完整。非文本片段读 `text` 得空串，与跳过同效。沿革见台账 NAR-0350。
    """
    msg = getattr(status, "message", None)
    parts = getattr(msg, "parts", None) if msg is not None else None
    return "".join(str(getattr(part, "text", "") or "") for part in parts or ())


def _task_outcome(task: Any) -> Optional[QueryChunk]:
    """远端任务对象的结局，照上游 `A2ARemoteAgentClient.completeTaskOutcome`；中间态时为 ``None``。

    流式映射里的任务对象（上游 `handleOutcomeTask`）与查终态（`fetch_final`）共用（待修清单 N90、
    N92）。完成态产完成信号而非普通事件帧（调用方按完成信号收结果），正文取任务产物的业务结果、
    空白取状态消息文本（`_completed_text_of`）；失败、取消、拒绝、要求输入、要求鉴权交
    `_unfinished_outcome`，失败文案取状态消息文本、空白取任务产物文本（上游
    `statusText.isBlank() ? taskText : statusText`）。沿革见台账 NAR-0351。
    """
    text = _completed_text_of(task)
    if text is not None:
        chunk = QueryChunk.of_completion(text)
        meta = response_metadata_of(_struct_metadata(task), completed=True)
        return _with_response_meta(chunk, meta)
    status = getattr(task, "status", None) if task is not None else None
    failure_text = _status_text(status)
    if is_blank_text(failure_text):
        failure_text = task_result_text(_task_as_mapping(task), sort_keys=True)
    return _unfinished_outcome(status, failure_text=failure_text)


def _unfinished_outcome(status: Any, *, failure_text: str) -> Optional[QueryChunk]:
    """非完成终态与中断态的结果帧，照上游 `A2ARemoteAgentClient.completeTaskOutcome`；其余状态为 ``None``。

    流式映射（`_map`）与查终态（`fetch_final`）共用，两条路径对同一个远端状态给出同一个结局（待修清单 N90）。

    - 失败、取消、拒绝：错误帧，类别照上游 `resultCategory`（失败为 `REMOTE_BUSINESS_FAILURE`，取消、拒绝为
      `REMOTE_CANCELED`／`REMOTE_REJECTED`，待修清单 N63），正文为参数 failure_text，远端自报的失败描述整份带上
      （上游 `remoteFailure` 解码出 code、numericCode、retryable 随调用结果带回；放编码后的形态，归结规则从这里解码）；
    - 要求输入、要求鉴权：中断帧，正文为状态消息文本（上游以协议库 `TaskState.isInterrupted()` 判，两者都为真，
      类别都是 `INPUT_REQUIRED`，待修清单 N77；提示空白时取缺省文案 "Remote agent requires input"，
      照上游 `isBlank()` 判空白、本侧用 `is_blank_text`）；
    - 提交、执行中等中间态：``None``，不产结果帧。
    """
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        TASK_STATE_AUTH_REQUIRED,
        TASK_STATE_CANCELED,
        TASK_STATE_FAILED,
        TASK_STATE_INPUT_REQUIRED,
        TASK_STATE_REJECTED,
    )

    state = getattr(status, "state", None)
    if state in (TASK_STATE_FAILED, TASK_STATE_CANCELED, TASK_STATE_REJECTED):
        chunk = QueryChunk.of_error(failure_text, code=remote_result_category(_state_name(state)))
        failure = _remote_failure(status)
        if failure is not None:
            chunk.data[REMOTE_ERROR_FIELD] = failure.encode()
        return chunk
    if state in (TASK_STATE_INPUT_REQUIRED, TASK_STATE_AUTH_REQUIRED):
        prompt = _status_text(status)
        if not prompt or is_blank_text(prompt):
            prompt = "Remote agent requires input"
        return QueryChunk.of_interrupt(content=prompt)
    return None


def _remote_failure(status: Any) -> Optional[RemoteFailureDescriptor]:
    """远端失败终态里的**结构化失败描述**；没有稳定错误码就回 `None`。

    取状态消息 metadata 上的 `openjiuwen.error`，
    形状由生产侧钉定（入站 `chunk_mapper._failure_message` 与上游 `A2aErrorMetadata.encode`：
    `{schemaVersion, code, numericCode?, retryable}`，无码时写兜底码）；
    解码照上游 `A2aErrorMetadata.decodeValue`，规则集中在 `RemoteFailureDescriptor.decode`。
    必须读回且读全：不读则南向调用结果丢掉错误码；
    上游把整份描述随成员结果写进工具结果的 `remoteError`，父智能体靠可重试位决定要不要重试。
    「码为空」「全空白」与「没有这个键」同档，都当作没有结构化错误（生产侧写明的读取侧契约，
    上游 `code.isBlank()`）。沿革见台账 NAR-0352。
    """
    msg = getattr(status, "message", None)
    if msg is None:
        return None
    return RemoteFailureDescriptor.decode(_struct_metadata(msg).get(ERROR_METADATA_KEY))


#: 事件流的内容类型；协议库按它判断应答是不是事件流（`send_http_stream_request` 同一判断）。
_EVENT_STREAM_CONTENT_TYPE = "text/event-stream"


def _broke_inside_established_event_stream(exc: BaseException) -> bool:
    """失败是否发生在读一份**已建立的事件流**时：远端回了 2xx、内容类型是事件流，读正文时断开。

    协议库把传输层故障统一包成 `A2AClientError` 并以 `raise ... from e` 挂上 httpx 的原始异常，
    包装后「连接没建立」与「流建立后断开」是同一个类型、同一段文案，分不出来。能分出来的只有
    原始异常抛出的位置：httpx 读任何应答正文都经 `Response.aiter_raw`，失败发生在读正文时，
    原始异常的回溯里就有这一帧，帧上的 `self` 就是那份应答，带着状态码与响应头。
    发生在连接、发送或等响应头时（连接失败、响应头前的读超时），回溯里没有这一帧。

    只认 2xx 且内容类型为事件流的应答。非流式调用（`SendMessage`）的应答正文在发送调用里读完：
    上游协议库 a2a-java 1.0.0.Final 的 `JdkA2AHttpClient` 非流式 `post` 以同步的
    `HttpClient.send` 读正文，读失败由 `sendMessage` 同步抛出、照样进重发判定——本函数对它返回假，
    与上游同。5xx 在读正文前就已判为状态错误，也返回假。

    判不出（原因不是 httpx 的传输故障、回溯里没有那一帧、帧上取不到应答）一律返回假，
    即退回「只凭回没回过事件」判受理，与本判断加入之前相同。
    """
    import httpx  # noqa: PLC0415  与协议库同一个传输库，延迟导入同本模块的协议库导入

    cause = exc.__cause__
    if not isinstance(cause, httpx.TransportError):
        return False
    body_reader = httpx.Response.aiter_raw.__code__
    trace = cause.__traceback__
    while trace is not None:
        frame = trace.tb_frame
        if frame.f_code is body_reader:
            response = frame.f_locals.get("self")
            return (
                isinstance(response, httpx.Response)
                and response.is_success
                and _EVENT_STREAM_CONTENT_TYPE in response.headers.get("content-type", "")
            )
        trace = trace.tb_next
    return False


def _completed_text_of(task: Any) -> Optional[str]:
    """终态查询的取值：**仅完成态**才有内容，其余一律 None。

    非完成态不当结果，与存量 `remote_agent_handler._drive_sub_agent` 同，否则断流后查到一个没跑完
    的任务会被误判为成功。完成态照上游 `A2ARemoteAgentClient.completeTaskOutcome`：先取任务产物的
    业务结果（`task_result_text`，即上游 `A2aPartContent.extractTaskResult`），空白时再取状态消息的
    文本片段（上游 `extractText`）。远端是本 runtime 时与流式路径取到同一个值（终答帧取正文、过程帧
    不算结果），回灌值不因流断没断而不同。完成态但无文本时返回空串而非 None：任务确实完成了，
    与「查不到结果」是两回事。沿革见台账 NAR-0353。
    """
    from a2a.types.a2a_pb2 import TASK_STATE_COMPLETED  # noqa: PLC0415

    status = getattr(task, "status", None) if task is not None else None
    if status is None or getattr(status, "state", None) != TASK_STATE_COMPLETED:
        return None
    task_text = task_result_text(_task_as_mapping(task), sort_keys=True)
    if not is_blank_text(task_text):
        return task_text
    msg = getattr(status, "message", None)
    parts = getattr(msg, "parts", None) if msg is not None else None
    if not parts:
        return ""
    return "".join(
        str(getattr(p, "text", "") or "")
        for p in parts
        if getattr(p, "WhichOneof", lambda _: "text")("content") == "text"
    )


def _task_as_mapping(task: Any) -> dict:
    """协议库的任务对象转成协议的 JSON 形态，供 `task_result_text` 读产物；转不了时为空映射。

    **数据片段序列化时按键排序**（调用方传 `sort_keys=True`）：protobuf 的映射不保证键序，
    与本模块 `_map` 对终答数据片段的处置同法。不是 protobuf 消息的对象（测试替身）没有产物可读。
    """
    from google.protobuf.json_format import MessageToDict  # noqa: PLC0415
    from google.protobuf.message import Message  # noqa: PLC0415

    if not isinstance(task, Message):
        return {}
    return dict(MessageToDict(task))


def _state_name(state: Any) -> str:
    """取状态的枚举名。

    protobuf 的枚举值在 Python 侧是整数，名字要从描述符取——直接 `str(state)`
    得到的是数字，归一后会变成一个数字串而不是状态名。
    """
    from a2a.types.a2a_pb2 import TaskState  # noqa: PLC0415

    try:
        return str(TaskState.Name(state))
    except (ValueError, TypeError):
        return str(state)


def _struct_metadata(carrier: Any) -> dict:
    """取**产物或状态消息**的元数据映射。

    a2a-sdk 的 metadata 是 protobuf 的 Struct，逐键取值要走 `MessageToDict`；
    直接当字典用会得到 protobuf 的包装对象，`in` 判断仍成立但取出的值不是原生类型。
    """
    from google.protobuf.json_format import MessageToDict  # noqa: PLC0415

    raw = getattr(carrier, "metadata", None)
    if raw is None:
        return {}
    try:
        return dict(MessageToDict(raw))
    except (TypeError, AttributeError):
        return dict(raw) if isinstance(raw, dict) else {}


def _with_response_meta(chunk: Optional[QueryChunk], meta: Mapping[str, Any]) -> Optional[QueryChunk]:
    """把读到的响应元数据挂到完成帧的 `data["responseMetadata"]`（Feat-Func-001b §4.4）。

    完成帧由成员调用件消费的同时会被原样转发给自定义 REST，转发会把帧上剩余键平铺到
    对外帧顶层；故元数据走这个专属键，成员调用件消费前先取走并从帧上剥离（见 §4.4 转发
    边界）。空映射不挂（保持无元数据时的帧形态不变）；非完成帧（None）原样返回。
    """
    if chunk is not None and meta:
        chunk.data[REMOTE_RESPONSE_METADATA_FIELD] = dict(meta)
    return chunk
