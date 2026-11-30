# coding: utf-8

"""openJiuwen agent-core 执行 Handler（AgentHandler 实现，FEAT-002）。

对齐 Java `JiuwenCoreAgentHandler`：`execute(ctx)` → ctx 桥接为 agent-core inputs →
按 agent_id 调 Runner 的 streaming 入口产 `OutputSchema` 流 → `OutputSchemaToChunk`
→ `QueryChunk` 流。三形态独立入口、共享内部翻译件（Feat-Func-002b《本地框架适配》）。

inputs 契约（真实 agent-core，react_agent.py 的 InterruptionState、_handle_resume）：
    {"query": <文本>, "conversation_id": <会话>, "user_id": <可选>}
agent-core `Runner` 经 **duck-typed `runner` 注入**（Python 生态绑定隔离：bootstrap 接真实
Runner，测试用 stub；本模块不 import agent-core）——ReAct/DeepAgent 走 `run_agent_streaming`，
Workflow 走 `run_workflow_streaming`（runner.py 的 run_agent、run_workflow）。
"""
from __future__ import annotations

import asyncio
import inspect
import json
import logging
import time
from contextlib import aclosing
from typing import Any, AsyncGenerator, AsyncIterator, NamedTuple, Optional, cast

from agent_runtime.adapters.outbound.agentcore.response_metadata import ResponseMetadataProvider
from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk
from agent_runtime.adapters.outbound.interruptible import interruptible
from agent_runtime.application.agent_instances import AgentInstanceManager, ConversationBusyError
from agent_runtime.domain.aggregate import aggregate_response
from agent_runtime.domain.client_tool_view import ToolNameConflict
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.interrupt_anchor import (
    CLIENT_TOOL_INTERRUPT_KIND,
    MIXED_PENDING_KINDS,
    PendingItemsMalformed,
    ResultTargetMismatch,
    check_result_targets,
    is_blank_text,
)
from agent_runtime.domain.result import (
    QueryChunk,
    QueryResponse,
    ResponseMetadataRuleViolation,
    validate_response_metadata,
)
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.interrupt import InterruptReason
from agent_runtime.ports.task_agent import AgentFactory, TaskAgentRejected

_logger = logging.getLogger(__name__)

#: 空会话标识请求的内部槽位键前缀（`"\x00per-round-…"`）在日志里渲染成的可读占位。
_PER_ROUND_KEY_LABEL = "<per-round>"


#: 忙冲突的对外文案，逐字取自上游 `busyConversation`（会进 A2A 的 Task 状态消息，一个字都改不得）。
CONVERSATION_BUSY_TEXT = "Conversation busy: another task is still running for this conversation"

#: 创建失败与卡片标识不符的兜底文案（上游 `publicErrorMessage` 落到的那一句）。
AGENT_EXECUTION_FAILED_TEXT = "Agent execution failed"


class _TaskLease:
    """`prepare_task` 的返回值，也是处理器按会话键缓存的条目（详设 §2.3.2）。

    - `drained`：这个对象的框架执行是否已**确定结束（或从未开始）**，缺省真。销毁之后只有它
      为真才清回调登记——放弃路径（消费侧提前停止、取消）上生产侧可能仍在跑，此时清登记会
      撤掉在飞任务的护栏，所以那一侧永远停在假上（详设 §4.1.1「回调登记清理的判据」）。
    - 同一性用 `is` 判：外来令牌、陈旧令牌都不是缓存里的那一枚。
    """

    __slots__ = ("conversation_id", "agent", "drained")

    def __init__(self, conversation_id: str, agent: object) -> None:
        self.conversation_id = conversation_id
        self.agent = agent
        self.drained = True


def _request_envs(request: ServeRequest) -> dict[str, Any]:
    """本次请求的身份四项，写入框架的执行环境（对齐对标 `requestEnvs`）。

    这是权威 `CL-8da90dd80935`「adapter 必须消费 `tenantId`／`userId`／`conversationId`／
    `spaceId`」在本侧的落点。**执行环境在框架里是一个存在会话上的不透明字典**
    （框架只提供存取，不解释内容），集成方的工作流节点与自定义组件可从中取用身份。

    **必须如实说明它不是什么**：框架自身的执行链路**不读**租户或空间做隔离——
    查证过本框架源码，租户标识只出现在与 agent 执行无关的模块，空间标识零取用。
    故本函数提供的是**身份的可得性**，隔离由取用方（集成方组件或宿主）自行实施。
    把它描述为「隔离已生效」会让人略过真正需要做隔离的地方。

    **空白值不写键**：写一个空串等于断言「这个身份为空」，而事实是调用方没提供。
    对标同样只写非空白值。
    """
    envs: dict[str, Any] = {}
    for key, value in (
        ("conversation_id", request.conversation_id),
        ("user_id", request.user_id),
        ("space_id", request.space_id),
        ("tenant_id", request.tenant_id),
    ):
        # 照上游 `JiuwenCoreAgentHandler.putIfNotBlank`（`isBlank`，`is_blank_text`；待修清单 N136）。
        if value and not is_blank_text(str(value)):
            envs[key] = value
    return envs


#: 完整 Part 集合在 agent-core 执行入参里的键（FEAT-036 R-RT-2）。
#:
#: 权威 FEAT-036 第 6 节逐字要求「agent-core 必须通过 ServeRequest/inputs Map 保持文件信息
#: 与结构化参数完整透传到业务 Agent」——这里就是那个 inputs Map。三条取舍：
#:
#: 1. **值是 `MessagePart` 列表，永远不是字符串**。框架的推理型智能体在执行前把入参里
#:    **所有字符串值**渲染进系统提示词的同名占位符（`ReActAgent._render_system_messages`）。
#:    把 Part 序列化成字符串放进来，就同时违反权威两条禁止项：raw 解码后不得直接进入
#:    LLM 上下文、data 不序列化为文本。列表值不参与渲染。
#: 2. **不借用框架已有的 `_input_parts` 键**。那个键在框架里的语义是「几条排队输入的
#:    未拼接文本」，借用它是语义污染，框架的轨也会把文件当成文本片段处理。
#: 3. **不带非文本 Part 时不写键**——纯文本请求的入参与今天逐字节相同（`FEAT-036:33`）。
#:
#: **能透传到哪里，要如实写清**：`Runner.run_agent_streaming` 把整份入参交给
#: `agent.stream(inputs, session)`，自写智能体的业务方拿得到这个键；框架自带的推理型
#: 智能体在 `_inner_invoke` 里把入参收窄成 `InvokeInputs(query, conversation_id)`，
#: 这个键不进它的回调上下文。后者是 agent-core 的消费面，不是 runtime 能改的。
PARTS_INPUT_KEY = "parts"

#: 会话执行环境里承载请求快照的键名，逐字取自上游扩展处理器 `encodeRequestContext` 的落点。
REQUEST_CONTEXT_ENV_KEY = "runtime.request_context"

#: 快照里各键的名字：**逐字对 Java 对 `ServeRequest` 做 Jackson 序列化的属性名**（详设 §2.3.2）。
#: 本侧请求类型的字段是蛇形，对外这一段仍是驼峰——宿主组件照 Java 的名字读，改名等于改契约。
#: Java 的 `remoteResponseMetadata` 被 `@JsonIgnore` 排除，本侧请求类型没有该字段，故不出现。
REQUEST_CONTEXT_FIELDS: tuple[tuple[str, str], ...] = (
    ("conversationId", "conversation_id"),
    ("messages", "messages"),
    ("userId", "user_id"),
    ("spaceId", "space_id"),
    ("tenantId", "tenant_id"),
    ("stream", "stream"),
    ("metadata", "metadata"),
)


def _put_parts(inputs: dict[str, Any], request: ServeRequest) -> None:
    """把本轮消息携带的 Part 写进执行入参；本轮消息不带片段时不写键。

    首轮与续接轮共用这一处，不各写一份——各写一份时续接轮容易漏写。
    取值走领域方法 `last_user_parts()`，不在适配层再解析一遍 `messages`。
    **只带文本片段也写**：A2A 纯文本消息在构造期已退化、不带片段键，这里拿到的文本片段
    只来自自定义 REST 入口的表单字段；按「有没有非文本片段」判，它们到不了业务 Agent
    （FEAT-036 R-RT-4：表单字段转为片段后进入与标准入站相同的链路）。沿革见台账 NAR-0236。
    """
    parts = request.last_user_parts()
    if parts:
        inputs[PARTS_INPUT_KEY] = parts


def _tail_frame_success_terminal(interrupt_seen: bool, error_seen: bool,
                                 cancel_event: asyncio.Event) -> bool:
    """成功终态（Feat-Func-001b §4.1.1 分支表）的非提供者三条：流耗尽后未出现过
    中断帧与错误帧、取消事件未置位。提供者是否注入由调用方单独判（`provider is not None`），
    以便 mypy 在调用点收窄类型（拆出后避免 4 表达式条件触发 pylint `too-many-boolean-expressions`）。
    """
    return (
        not interrupt_seen
        and not error_seen
        and not cancel_event.is_set()
    )


class _AgentCoreRuntimeHandler(AgentHandler):
    """agent-core Handler 基类（显式继承 Protocol → mypy 校验符合性）：
    ctx→inputs→原生 OutputSchema 流→adapt→结果流。"""

    def __init__(
        self,
        agent_id: str,
        runner: Any,
        *,
        priority: int = 0,
        envs: Optional[dict] = None,
        agent_factory: Optional[AgentFactory] = None,
    ) -> None:
        self.agent_id = agent_id
        self.priority = priority
        self._runner = runner  # duck-typed：run_agent_streaming / run_workflow_streaming
        self._adapter = OutputSchemaToChunk()
        # 会话 → 在途执行的取消事件。**进程内运行态句柄，不是可外置状态**：
        # 与在途流登记表同性质，事件对象无法跨副本共享，故取消只在收到请求的副本生效。
        self._inflight: dict[str, set[asyncio.Event]] = {}
        # agent-core 执行 env（如 workflow 超时 _execute_timeout/_stream_*_timeout）——部署可为慢模型
        # 调高超时。仅非空时透传（None 时不传 envs kwarg，保持与不接受 envs 的 stub 兼容）。
        self._envs = envs
        # 远端代理工具的安装件（`remote/delegation_rail.RemoteToolInstaller`），由装配入口经
        # `set_remote_tools` 注入；不注入即不装——未配置远端的部署零行为。
        self._remote_tools: Any = None
        # 工具安全护栏的安装件（`guardrail/installer.GuardrailInstaller`），由装配入口经
        # `set_guardrail` 注入；不注入即不装——护栏未启用的部署零行为。
        self._guardrail_installer: Any = None
        # 响应元数据提供者（Feat-Func-001b §4.1）：由装配入口经 `set_response_metadata_provider`
        # 注入；不注入（None）即零差异——成功终态不取值、不发尾帧。
        self._resp_meta_provider: Optional[ResponseMetadataProvider] = None
        # 执行环境是否送进框架会话（`agentcore.request_context.enabled`，缺省假）。
        # **只在装配期由 `set_request_context` 写入，运行期只读**——它是一个进程级开关，
        # 不是请求级事实（详设 §4.2.2）。缺省假时建会话不带 `envs`，会话内容与引入前逐字相同。
        self._request_context_enabled: bool = False
        # 任务对象工厂（Feat-DFX-002b §4.1）：宿主配了就为每个任务新建一个对象，未配则本处理器
        # 与引入前完全一致（`prepare_task` 返回 `None`，各解析点仍按 `agent_id` 查资源管理器）。
        #
        # **构造期校验用 `callable(getattr(…))` 而不是 `isinstance`**：端口协议不加
        # `runtime_checkable`，且工厂可以是普通函数容器；`isinstance` 只查成员存在、不查签名，
        # 给不出额外保证（详设 §2.3.1）。缺方法即装配错误，当场抛 `TypeError`。
        if agent_factory is not None:
            missing = [
                name
                for name in ("create", "destroy")
                if not callable(getattr(agent_factory, name, None))
            ]
            if missing:
                raise TypeError(
                    "agent_factory must provide callable create() and destroy(): missing "
                    + ", ".join(missing)
                )
        self._agent_factory: Optional[AgentFactory] = agent_factory
        # 私有管理器：只在本处理器内使用，不外露；未配工厂时不构造（`prepare_task` 返回 `None`）。
        self._instances: Optional[AgentInstanceManager] = (
            AgentInstanceManager(agent_factory) if agent_factory is not None else None
        )
        # 会话 → 令牌。**进程内运行态句柄**（与 `_inflight` 同性质）：它记的是本副本上正在跑的
        # 任务对象，无法跨副本共享。
        self._task_leases: dict[str, _TaskLease] = {}
        # 托管运行器绑定点（Feat-Func-037b §4.6.4）：绑定后 `start()` 只记已启动、不触碰
        # `Runner`——`Runner` 由进程级 `SharedRunnerLifecycle` 只启动一次。None 即未绑定。
        self._hosted_runner: Any = None
        # 是否已启动（绑定点的校验依据：已启动的处理器不可再绑托管运行器）。
        self._started: bool = False

    @property
    def task_agent_factory(self) -> Optional[AgentFactory]:
        """构造形参 `agent_factory` 的值，未配为 `None`（只读）。

        装配期据此判断：技能中心代理用它拒绝包装配了工厂的处理器（详设 §4.1.1 末段），
        因为代理在 `stream_query` 之前对**登记对象**做材料移交，任务对象收不到。
        """
        return self._agent_factory

    def _has_agent_factory(self) -> bool:
        """是否配了任务对象工厂（内部快捷判断）。"""
        return self._instances is not None

    def _run_kwargs(
        self, *, session: Any = None, request: Optional[ServeRequest] = None
    ) -> dict[str, Any]:
        """组装执行入口的 kwargs：session/envs 仅非空时加入（兼容不接受它们的替身）。

        执行环境由**两层合成**，各有来源、不可混淆：

        - **部署层**（构造时注入）：超时一类的部署配置，对所有请求相同
        - **请求层**（本次请求）：会话、用户、空间、租户四项身份，逐请求不同

        请求层后合并，**同键时请求层胜**——身份是本次请求的事实，部署配置不该改写它。
        实际上两层的键不重叠，此处的顺序是防御性的。
        """
        kwargs: dict[str, Any] = {}
        if session is not None:
            kwargs["session"] = session
        if request is not None:
            envs = self._compose_envs(request)
            if envs:
                kwargs["envs"] = envs
        elif self._envs:
            kwargs["envs"] = dict(self._envs)
        return kwargs

    def _compose_envs(self, request: ServeRequest) -> dict[str, Any]:
        """本次请求的执行环境：部署层加请求层身份四项（从 `_run_kwargs` 内联合成抽出）。

        **取值与抽出来之前逐键相同**：部署层是构造形参 `envs` 的拷贝（所有请求相同），
        请求层是 `_request_envs` 的四项身份；请求层后合并，**同键时请求层胜**。
        每次调用新建字典——构造后宿主改动原字典不串到这里。
        """
        envs = dict(self._envs) if self._envs else {}
        envs.update(_request_envs(request))
        return envs

    def set_request_context(self, enabled: bool) -> None:
        """按配置打开／关闭「执行环境送进框架会话」（详设 §4.2、§6.2）。

        由装配入口（`bootstrap/agentcore_wiring.py`）在 `set_trajectory` 注入点旁调用；
        自建处理器的宿主也可直接调。**缺省关闭**，关闭时会话内容与引入前逐字相同。

        打开后有两处可观察变化，进部署交底（详设 §11）：其一，部署层执行环境里框架会读的
        键（`_execute_timeout` 一类）将**盖过**同名进程环境变量；其二，身份四键与请求快照
        `runtime.request_context` 进入会话，宿主的 Rail 与组件读得到。
        """
        self._request_context_enabled = bool(enabled)

    @staticmethod
    def _snapshot_json_default(value: Any) -> Any:
        """`json.dumps` 的 `default`：把本仓自有形态折成 Java 侧会输出的 JSON 形态。

        **为什么需要它**：本仓的请求里 `messages` 可能带 `MessagePart` 对象（FEAT-036 的
        parts 入参），REST multipart 请求的元数据里带 `bytes`／上传件。Java 侧的
        `messages` 是 `List<Map<String,Object>>`，`ObjectMapper` 对 `byte[]` 输出 base64、
        对 Map 原样展开——**Java 对这些请求有输出、不会失败**；本侧若直接 `json.dumps`
        就会抛 `TypeError`，打开开关后 FEAT-036 的 parts 请求与带文件的 multipart 请求
        会系统性失败。这与详设「与 Java 输出相等判一致」不符（§2.3.2、§4.2.1）。

        折法与 Java 对齐：

        - `bytes`／`bytearray` → base64 的 ASCII 文本（Jackson 对 `byte[]` 的缺省行为）；
        - `MessagePart` → 其字段的字典（`raw` 同上折成 base64）；
        - 其他带 `__dict__` 的数据类／对象 → 其字段的字典（Jackson 对 POJO 的行为）；
        - 其余一律照旧抛 `TypeError`，由调用方转成 `RuntimeError`——**不为「编码不出来」
          编一个假值**，那会让快照看起来完整而内容失真。

        对齐边界（如实写明）：Java 的 `ServeRequest` 只有 `List<Map<String,Object>>` 一层，
        没有本侧 `MessagePart` 这种类型；这里折出来的字段名取自本侧类型，**与 Java 在
        同一内容上的输出形状一致，但不是逐字段对某个 Java 类的序列化**。
        """
        import base64  # noqa: PLC0415
        import dataclasses  # noqa: PLC0415

        if isinstance(value, (bytes, bytearray, memoryview)):
            return base64.b64encode(bytes(value)).decode("ascii")
        if dataclasses.is_dataclass(value) and not isinstance(value, type):
            return {
                f.name: (
                    base64.b64encode(bytes(f_value)).decode("ascii")
                    if isinstance(f_value, (bytes, bytearray, memoryview))
                    else f_value
                )
                for f, f_value in ((f, getattr(value, f.name)) for f in dataclasses.fields(value))
            }
        raise TypeError(f"无法编码为 JSON 的请求字段类型：{type(value).__name__}")

    def _request_context_snapshot(self, request: ServeRequest) -> str:
        """请求快照的 JSON 文本（对应上游 `encodeRequestContext`）；编码失败抛 `RuntimeError`。

        键名逐字对 Java 的 Jackson 属性名（见 `REQUEST_CONTEXT_FIELDS`），按 JSON 解析后
        与 Java 输出相等即算一致，不要求键序与空白相同（详设 §2.3.2）。

        **序列化失败一律转成 `RuntimeError`**：上游在编码失败时抛
        `IllegalStateException("Failed to encode request context")`，请求随之失败。
        把 `TypeError`（不可序列化的元数据值）直接漏出去，调用方会以为是自己传错了参数；
        这里明确成「这份请求编码不出来」。**异常消息不带快照内容**——快照里有消息正文
        （详设 §9：日志与异常都不得记请求内容）。
        """
        payload = {
            java_name: getattr(request, python_name)
            for java_name, python_name in REQUEST_CONTEXT_FIELDS
        }
        try:
            return json.dumps(payload, ensure_ascii=False, default=self._snapshot_json_default)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("Failed to encode request context") from exc

    def _session_envs(self, request: ServeRequest) -> Optional[dict[str, Any]]:
        """建框架会话时交给 `create_agent_session` 的执行环境（开关关闭时为 `None`）。

        **关闭时必须返回 `None` 而不是空字典**：`create_agent_session` 对两者行为相同，
        但判据要靠「不带 `envs` 实参」这一事实守住「关闭时逐字不变」（V11），
        返回 `{}` 会让这条判据读到的行为看起来也可以是「带了空环境」。

        打开时在 `_compose_envs` 之上加键 `runtime.request_context`；快照为空串时不写键。
        合成结果为空字典时也取 `None`——那与「没有环境」是同一件事。
        """
        if not self._request_context_enabled:
            return None
        envs = self._compose_envs(request)
        snapshot = self._request_context_snapshot(request)
        if snapshot and snapshot.strip():
            envs[REQUEST_CONTEXT_ENV_KEY] = snapshot
        return envs or None

    def is_healthy(self) -> bool:
        return True

    @property
    def started(self) -> bool:
        """是否已启动（只读）——装配期声明校验与托管绑定点的共用判据。"""
        return self._started

    @property
    def hosted_runner(self) -> Any:
        """已绑定的托管运行器（只读）：`None` 表示未绑定（§4.6.4 装配期判定读它）。"""
        return self._hosted_runner

    def bind_hosted_runner(self, runner: Any) -> None:
        """托管运行器绑定点（Feat-Func-037b §4.6.4）。

        绑定后 `start()` 只记已启动、不调 `Runner.start()`；`Runner` 由进程级
        `SharedRunnerLifecycle` 只启动一次。重复绑定（已启动或已绑定）拒绝——
        在改动共享 `Runner` 之前抛出，供装配期校验捕获。
        """
        self.validate_hosted_runner(runner)
        self._hosted_runner = runner

    def validate_hosted_runner(self, runner: Any) -> None:
        """托管绑定前的校验（照 Java `JiuwenCoreAgentHandler.validateHostedRunner`）。

        已启动或已绑定 → 拒绝；本处理器自己的运行器与共享运行器不是同一个对象 → 拒绝
        （Java 比的是中间件与外部服务两个注册件的来源，Python 处理器持有的是运行器本身，
        比它）。只校验、不改状态：共享件先对全部处理器校验、全过再逐个绑定，任何一个
        不合格都在改动共享 `Runner` 之前抛出。
        """
        if self._started or self._hosted_runner is not None:
            raise RuntimeError("Core handler already started or bound to a hosted runtime")
        if self._runner is not None and self._runner is not runner:
            raise RuntimeError("Hosted Core handler has a different runner")

    async def start(self) -> None:
        # 对齐 Java：Handler.start() 时启动底层执行后端（如 agent-core Runner.start()）。
        self._started = True
        if self._hosted_runner is None:
            starter = getattr(self._runner, "start", None)
            if starter is not None:
                await starter()
        # 托管绑定时 `Runner` 由进程级 `SharedRunnerLifecycle` 启动一次，本处理器不触碰它；
        # 但**下面的工厂校验照做**（Feat-Func-037b T116）：提前返回会让托管实例上配了工厂的
        # 工作流登记静默通过，而校验所需的资源表此时已由共享件启动的 `Runner` 登记好。
        # **配了工厂的处理器只走智能体入口**（详设 §4.1.1）：工厂产出的是智能体对象，
        # 工作流入口不认它。`AgentCoreHandler` 同时被用作 `WorkflowAgentHandler`（只是别名），
        # 无法按类拒绝，只能在这里按运行器的登记判；判在 `start()` 而不是构造期，因为构造时
        # 运行器的资源表未必已登记。`start()` 之后才登记的工作流不在校验范围，运行期也不再探测。
        if self._has_agent_factory() and await self._is_workflow():
            raise ValueError(
                f"agent_factory is configured for agent_id={self.agent_id!r}, but it is registered "
                "as a workflow: a handler with an agent factory only serves the agent entry"
            )

    async def stop(self) -> None:
        pass

    # ── 任务作用域生命周期（Feat-DFX-002b §4.1，可选能力协议 `TaskScopedHandler`）──────

    async def prepare_task(self, request: ServeRequest) -> Optional[object]:
        """为一个即将处理的请求取一个任务对象，返回令牌；未配工厂或会话标识为空串返回 `None`。

        顺序照上游（详设 §4.1.1 步 4）：

        1. 令牌缓存里已有该会话的条目 → 忙冲突。**含销毁尚在进行的条目**：对象还没销毁完，
           同会话的新任务若放行，两个对象会并发写同一份检查点。
        2. `acquire`（占位、创建、初始化、登记）。忙冲突转**同一个** `TaskAgentRejected`；
           其余异常按创建失败分类转。
        3. 核对 `card.id`，不符则 `release` 该对象（销毁一次）再拒绝——不核对会静默丢续接：
           同会话换了卡片标识的新对象读不到上一轮对话。
        4. 存令牌并返回。**取不到对象时抛异常，不返回令牌**：返回 `None` 会让编排器当
           「这个处理器没有任务钩子」，把一次创建失败悄悄降级成「共用登记对象执行」。
        """
        if self._instances is None:
            return None
        conversation_id = request.conversation_id or ""
        if not conversation_id:
            # 空会话标识的请求本就互相独立（框架对空标识自生成唯一会话），按 `""` 互斥会让它们
            # 全部互相拒绝；上游入口层永远送不出空标识，那是不可达输入上的行为（详设 §4.1.2）。
            return None
        if conversation_id in self._task_leases:
            _logger.warning("同会话已有任务对象在跑，未取对象：会话=%s", conversation_id)
            raise TaskAgentRejected(
                CONVERSATION_BUSY_TEXT, code="CONVERSATION_BUSY", retryable=True
            )
        started = time.monotonic()
        try:
            agent = await self._instances.acquire(conversation_id)
        except ConversationBusyError as exc:
            _logger.warning("同会话已有任务对象在跑，未取对象：会话=%s", conversation_id)
            raise TaskAgentRejected(
                CONVERSATION_BUSY_TEXT, code="CONVERSATION_BUSY", retryable=True
            ) from exc
        except Exception as exc:  # noqa: BLE001  按创建失败分类转，不向编排器暴露原类型
            raise self._rejected_on_creation_failure(exc, conversation_id) from exc

        if await self._discard_if_card_id_mismatches(conversation_id, agent):
            raise TaskAgentRejected(AGENT_EXECUTION_FAILED_TEXT)

        # ② 返回到这里没有挂起点（核对失败的分支除外，它不存令牌），所以缓存与槽位登记同相。
        lease = _TaskLease(conversation_id, agent)
        self._task_leases[conversation_id] = lease
        self._log_task_agent_acquired(conversation_id, started)
        return lease

    async def complete_task(self, token: Optional[object]) -> None:
        """还给令牌对应的任务对象：先销毁并等待完成，再按 `drained` 清回调登记，最后清条目。

        - `None`、外来令牌、陈旧令牌都是空操作（后两者记警告）。
        - **销毁之后才清登记**：销毁不清回调登记是工厂的约定（详设 §2.3.1），由处理器统一清。
        - **清条目写在 `finally` 里**：销毁再慢、等待再被取消，会话都不会永久「忙」。
        - 销毁与清理抛 `Exception` 只记警告；**取消照常传播**——吞掉取消会让被取消的任务在
          销毁完成后由 CANCELED 翻成 COMPLETED（F56）。
        """
        if token is None:
            return
        if not isinstance(token, _TaskLease):
            # 日志只取类型名与随后的对话标识，**绝不打日志记录令牌本身**（§3.4 脱敏基线中
            # `token` 属敏感字样，且令牌内含任务对象引用）。
            foreign_type = type(token).__name__
            _logger.warning("complete_task 收到外来令牌，按空操作处理：%s", foreign_type)
            return
        conversation_id = token.conversation_id
        if self._task_leases.get(conversation_id) is not token:
            _logger.warning("complete_task 收到陈旧令牌，按空操作处理：会话=%s", conversation_id)
            return
        # 令牌存在必然配了工厂；不变量被破坏时明确失败。生产代码不用 `assert`（CodeCheck G.TES.01）：
        # 它会被 `-O` 整段去掉，失败形态也就随运行方式而变。
        instances = self._instances
        if instances is None:
            raise RuntimeError("任务令牌存在但未配置实例管理器（不变量被破坏）")
        try:
            await instances.release(conversation_id, token.agent)
            if token.drained:
                await self._clear_callback_registrations(token.agent, token.conversation_id)
        except Exception as exc:  # noqa: BLE001  见文档字符串
            # 只记类型名（详设 §9「禁止入日志」）：销毁与清理异常的消息不外泄。
            _logger.warning(
                "还任务对象时收尾失败（对象已从槽位移出）：会话=%s 异常=%s",
                conversation_id,
                type(exc).__name__,
            )
        finally:
            if self._task_leases.get(token.conversation_id) is token:
                del self._task_leases[token.conversation_id]

    async def _discard_if_card_id_mismatches(
        self, conversation_id: str, agent: object
    ) -> bool:
        """任务对象的卡片标识与处理器不符时销毁它并返回真（F19）。

        **两处入口共用这一份**：编排器路径（`prepare_task`）与直接路径（`stream_query`）
        各自产出错误帧／拒绝，但「发现不符、记日志、销毁」必须同一份实现——两条腿各写一遍
        时，判据与变异体只能盖住其中一条，另一条被改坏没有任何信号。

        **期望与实际只进日志**：线上文案不泄露装配细节（详设 §4.1.1 末表）。
        销毁失败只记警告：不改变「这个对象不可用」的结论。
        """
        instances = self._instances  # 有任务对象必然配了工厂，同上不用 `assert`
        if instances is None:
            raise RuntimeError("存在任务对象但未配置实例管理器（不变量被破坏）")
        card_id = getattr(getattr(agent, "card", None), "id", None)
        if card_id == self.agent_id:
            return False
        _logger.error(
            "任务对象的卡片标识与处理器不符，已销毁该对象：会话=%s 期望=%s 实际=%s",
            conversation_id,
            self.agent_id,
            card_id,
        )
        try:
            await instances.release(conversation_id, agent)
        except Exception:  # noqa: BLE001  销毁失败不改变「这个对象不可用」的结论
            _logger.warning("丢弃卡片标识不符的任务对象时销毁失败", exc_info=True)
        return True

    async def _release_direct_lease(self, lease: _TaskLease) -> None:
        """直接路径：释放临时令牌的对象，按 `drained` 决定清不清回调登记。

        与 `complete_task` 同一套规则，差别只有两点：令牌不进缓存（所以没有陈旧令牌可判）、
        `Exception` 只记警告、**取消照常传播**（先完成销毁，再由管理器保证恰好一次）。
        """
        instances = self._instances  # 有临时令牌必然配了工厂，同上不用 `assert`
        if instances is None:
            raise RuntimeError("存在临时令牌但未配置实例管理器（不变量被破坏）")
        try:
            await instances.release(lease.conversation_id, lease.agent)
            if lease.drained:
                await self._clear_callback_registrations(lease.agent, lease.conversation_id)
        except Exception as exc:  # noqa: BLE001  收尾失败不该盖住原异常
            _logger.warning(
                "直接路径还任务对象时收尾失败：会话=%s 异常=%s",
                lease.conversation_id,
                type(exc).__name__,
            )

    def _log_task_agent_acquired(self, conversation_id: str, started: float) -> None:
        """「取到对象」日志点（详设 §9）：INFO，会话标识、创建耗时毫秒、当前活跃对象数。

        **记录方是处理器**：它持有会话标识并为 `acquire` 计时；活跃对象数读管理器的只读属性
        `active_count`（不含占位符与正在销毁的对象），不在这里自己数。
        """
        active = self._instances.active_count if self._instances is not None else 0
        # **内部键不可原样进日志**：空会话标识的请求用 `"\x00per-round-…"` 当槽位键，NUL 字节
        # 在部分日志管线里会把整行截断（那一行就只剩「取到任务对象：会话=」）。渲染成占位。
        shown = _PER_ROUND_KEY_LABEL if conversation_id.startswith("\x00per-round-") else conversation_id
        _logger.info(
            "取到任务对象：会话=%s 创建耗时=%.1f ms 活跃对象数=%d",
            shown,
            (time.monotonic() - started) * 1000.0,
            active,
        )

    def _rejected_on_creation_failure(
        self, exc: BaseException, conversation_id: str = ""
    ) -> TaskAgentRejected:
        """创建失败 → `TaskAgentRejected`（分类照上游 `publicErrorMessage`，详设 §4.1.1）。

        - `ValueError`／`RuntimeError`（除去 `NotImplementedError`、`RecursionError`）且消息非空白：
          原文上线（对应上游放行的 `IllegalArgumentException`、`IllegalStateException`）。
        - 其余一律固定文案 `Agent execution failed`。
        - **流式与非流式同一规则**：固定按非流式判（`streaming=False`）。流式规则会把任意异常的
          原文放上线（`OSError("disk")` 得 `disk`），创建失败里的内部细节不该上线。
        - **不沿 `__cause__` 取框架异常的状态码**：上游创建失败不做这件事（那是运行期执行失败的
          分支），工厂里抛出的框架异常同样落兜底码。
        """
        message = _public_failure_text(exc, streaming=False)
        _logger.error(
            "任务对象创建失败：会话=%s 类型=%s 对外文案=%s",
            conversation_id,
            type(exc).__name__,
            message,
            exc_info=exc,
        )
        return TaskAgentRejected(message)

    async def _clear_callback_registrations(
        self, task_agent: object, conversation_id: str = ""
    ) -> None:
        """清任务对象上的回调登记；对象没有对应属性时静默跳过，失败记警告后吞掉。

        两处：对象自身的 `agent_callback_manager`，以及 `DeepAgent` 内层对象的同名属性
        （`react_agent`）。**不改框架全局的指标开关**——那是进程级设置，清一个任务对象的登记
        无权动它。工厂若自己清过，这里再清是空操作。
        """
        for holder in (task_agent, getattr(task_agent, "react_agent", None)):
            if holder is None:
                continue
            manager = getattr(holder, "agent_callback_manager", None)
            clear = getattr(manager, "clear", None)
            if not callable(clear):
                continue
            try:
                result = clear()
                if inspect.isawaitable(result):
                    await result
            except Exception as exc:  # noqa: BLE001  清理失败只多残留，不该让还对象失败
                # **只记类型名、不带 `exc_info`**：清理异常的消息可能带出对象内部结构，
                # 那属详设 §9「禁止入日志」一栏（销毁与清理异常只记类型）。
                _logger.warning(
                    "清回调登记失败（可能残留登记）：会话=%s 异常=%s",
                    conversation_id,
                    type(exc).__name__,
                )

    async def query(self, request: ServeRequest) -> QueryResponse:
        """非流式聚合：drain 自身 stream_query（runtime 侧不另设执行路径）。

        **聚合规则用领域层共用的那一份**（`domain/aggregate.py`）——
        只取终答时，遇到只发增量不发终答的框架会**恒返回空答案**。沿革见台账 NAR-0237。
        """
        return await aggregate_response(self.stream_query(request), request.conversation_id)

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        """唯一执行入口（权威 SPI）。续接与首轮同一入口，内部按续接标记分流。

        续接不新增 SPI 方法——application 用 `ServeRequest.for_resume` 投影续接输入，
        本实现据 `request.is_resume` 走 agent-core 原生续接路径（InteractiveInput + 会话恢复）。
        会话构造对两条路径同构（同一 session），checkpoint 才能跨首轮→续接恢复。
        """
        # **端侧工具视图先于执行绑上**（`CL-653e3ecd9129`、`CL-cea22dc93321`）。
        #
        # 上位要的不是「解析出视图」，而是视图作为执行上下文的一部分交给执行链路；
        # 在本框架里那就是实例的工具面。**顺序不可换**：模型一旦开始选工具，
        # 工具面就定了，之后再装等于这一轮白装。
        #
        # 详设 §5.3 把写序写成「先写视图、后推进 Task 状态」，其前提是视图会被持久化；
        # 本实现的视图不落存储（上位 `CL-2e8767a9227a` 明写服务端不缓存客户端长期工具视图），
        # 故同一条约束在这条链路上的形态就是这一行相对于执行入口的位置。
        #
        # **续接轮同样绑**：客户端每一轮都带当前工具面，续接轮的工具面才是那一刻的事实。
        #
        # **配了工厂时先定本次的任务对象**（详设 §4.1.1 步 6）：令牌缓存里有该会话的令牌就用
        # 令牌里的对象（编排器已在 `prepare_task` 里取好，同一次请求的每一轮都是同一个对象）；
        # 没有（不经编排器直接调处理器）则现场取一个，并用**不进缓存的临时令牌**收尾——
        # 外层 `finally` 释放它，早退路径（含下面的安装失败、重名错误帧）也罩得住。
        #
        # 收尾必须包住「现场获取之后的全部语句」：只包执行流的话，远端工具安装失败或端侧工具
        # 重名这类早退会漏释放槽位（F16、F35 判）。
        lease: Optional[_TaskLease] = None
        owns_lease = False
        if self._has_agent_factory():
            cached = self._task_leases.get(request.conversation_id or "")
            if cached is not None:
                lease = cached
            elif request.conversation_id:
                started = time.monotonic()
                try:
                    agent = await self._instances.acquire(request.conversation_id)  # type: ignore[union-attr]
                except ConversationBusyError as exc:
                    # **忙冲突转换的第三处**（F16）：直接路径没有编排器替它转，本层自己产出
                    # 与 `prepare_task` 逐项相同的错误帧。
                    _logger.warning("同会话已有任务对象在跑，未启动执行：%s", exc)
                    yield QueryChunk.of_error(
                        CONVERSATION_BUSY_TEXT, code="CONVERSATION_BUSY", retryable=True
                    )
                    return
                except Exception as exc:  # noqa: BLE001  创建失败分类同 `prepare_task`
                    rejected = self._rejected_on_creation_failure(exc, request.conversation_id)
                    yield QueryChunk.of_error(
                        rejected.message,
                        code=rejected.code,
                        numeric_code=rejected.numeric_code,
                        retryable=rejected.retryable,
                    )
                    return
                if await self._discard_if_card_id_mismatches(request.conversation_id, agent):
                    yield QueryChunk.of_error(AGENT_EXECUTION_FAILED_TEXT)
                    return
                lease = _TaskLease(request.conversation_id, agent)
                owns_lease = True
                # 直接路径与编排器路径记同一个日志点（详设 §9「取到对象」）：两条腿都会新建对象，
                # 只在其中一条记，另一条上的创建耗时与活跃对象数就无从查起。
                self._log_task_agent_acquired(request.conversation_id, started)
            else:
                # 空会话标识：不参与互斥（详设 §4.1.2），用内部唯一键按轮创建与销毁。
                internal_key = f"\x00per-round-{id(request)}-{id(self)}"
                started = time.monotonic()
                try:
                    agent = await self._instances.acquire(internal_key)  # type: ignore[union-attr]
                except Exception as exc:  # noqa: BLE001
                    rejected = self._rejected_on_creation_failure(exc, internal_key)
                    yield QueryChunk.of_error(
                        rejected.message,
                        code=rejected.code,
                        numeric_code=rejected.numeric_code,
                        retryable=rejected.retryable,
                    )
                    return
                lease = _TaskLease(internal_key, agent)
                owns_lease = True
                self._log_task_agent_acquired(internal_key, started)
        task_agent = lease.agent if lease is not None else None

        # **现场获取之后的全部语句都要罩住**（详设 §4.1.1「直接路径的收尾范围」）：
        # 只罩执行流的话，远端工具安装失败或端侧工具重名这类早退会漏释放槽位。
        try:
            # **远端代理工具先装**，次序照上游 `JiuwenCoreAgentExtHandler.installBeforeRun`
            # （先 `RemoteA2aToolInstaller.install(agent)`，再 `ClientToolRail.bind`）。安装失败照上游不吞；
            # 装在前面也使下面的重名检查把远端代理工具算作服务端工具，与上游同序同判。
            await self._install_remote_tools(task_agent)
            # **护栏安装点在永久轨之后、请求级轨之前**（详设 §4.4）：它要装到本次执行实际
            # 使用的智能体实例上，而那正是永久轨（远端代理工具）也装的那个实例；请求级轨
            # 绑的是本次请求的工具面，与实例级 Rail 链不是同一层。
            # 安装失败一律抛出、本次执行失败，不降级为「无护栏」运行（`CL-203b5f8f2bd7`）。
            await self._install_guardrail(task_agent)
            try:
                binding = await self._bind_client_tools(request, task_agent)
            except ToolNameConflict as exc:
                # 照上游 `ClientToolRail.installLocked`：客户端工具与服务端工具重名在绑定期抛出，
                # 核心执行器 `failAndDrain` 落失败终态、原文进状态消息。本侧以错误帧表达；
                # 此时轨尚未注册，无须收尾。
                _logger.warning("端侧工具与服务端工具重名，未启动执行：%s", exc)
                yield QueryChunk.of_error(str(exc))
                return
            # **轨迹绑定失败必须就地降级为空绑定**：本行在 `binding` 生效之后、
            # try/finally 之前——异常逸出会跳过 finally 里的 `binding.close()`，
            # 把端侧工具永久留在共享实例上（跨请求污染，评审二轮实证）。
            # 轨迹是增强能力，它的失败无权摧毁既有资源的收尾路径。
            try:
                trajectory_binding = await self._bind_trajectory(request, task_agent)
            except Exception:  # noqa: BLE001  轨迹绑定失败=本次执行无轨迹
                from agent_runtime.adapters.outbound.trajectory.rail_binding import (  # noqa: PLC0415
                    TrajectoryRailBinding,
                )

                _logger.warning("轨迹绑定失败（本次执行无轨迹）", exc_info=True)
                trajectory_binding = TrajectoryRailBinding(None, None)
            try:
                inner = self._stream_query(request, task_agent, lease)
                async for chunk in inner:
                    yield chunk
            finally:
                # W1：内层生成器必须在消费方任务里收尾，否则 on_request_done
                # 在另一个任务里晚一拍、ContextVar 令牌复位不了。
                try:
                    _inner_aclose = getattr(inner, "aclose", None)
                    if callable(_inner_aclose):
                        try:
                            await _inner_aclose()
                        except Exception:  # noqa: BLE001
                            _logger.debug("_stream_query aclose failed", exc_info=True)
                finally:
                    # **收尾放在 `finally` 里**：上面那句 `await` 被 `Task.cancel()` 打断时抛的是
                    # `CancelledError`（属 `BaseException`，上面的 `except Exception` 接不住），
                    # 写在它后面的关闭就会被整段跳过——端侧工具与轨迹轨永久留在实例上
                    # （跨请求污染：后续请求带着旧工具、事件重复上报）。
                    # 两个关闭各自成一层：前一个抛什么、被取消，都不挡后一个。沿革见台账 NAR-0238。
                    try:
                        await trajectory_binding.close()
                    finally:
                        await binding.close()
        finally:
            # 直接路径（临时令牌）在这里释放；编排器路径的令牌由 `complete_task` 释放，
            # 这里不得重复释放（`release` 是幂等的，但语义上不该由本层动别人的对象）。
            if owns_lease and lease is not None:
                await self._release_direct_lease(lease)

    def set_remote_tools(self, installer: Any) -> None:
        """注入远端代理工具的安装件（FEAT-004 §4.2；上游 `setRemoteA2aToolInstaller`）。

        装配入口在建好远端目录后调用（`bootstrap/remote_wiring.py` 的
        `build_remote_batch_runner_with_init`）。安装件每次执行前被调一次，增量且幂等。
        """
        self._remote_tools = installer

    def set_response_metadata_provider(
        self, provider: Optional[ResponseMetadataProvider]
    ) -> None:
        """注入响应元数据提供者（Feat-Func-001b §4.1；上游受保护钩子 `responseMetadata`）。

        装配入口按名字探测并注入，手法与 `set_trajectory`、`set_remote_tools` 相同；注入前用
        `bootstrap.contract_check.require` 核对其形参（先例 `CallbackAuthorizer`），不满足在装配期
        抛出（启动即失败）。不注入（None）时零差异：成功终态不取值、不发尾帧。

        两个可选钩子（`on_session_ready`、`on_request_done`）由处理器在运行期经 `getattr` 探测
        存在才调用；装配期的形参核对与信息级日志见 `bootstrap/a2a_app.py`。
        """
        self._resp_meta_provider = provider

    async def _install_remote_tools(self, task_agent: Optional[object] = None) -> None:
        """执行前把远端代理工具装到本处理器的智能体实例上；未注入安装件时无操作。

        **安装失败照上游不吞**：上游 `installBeforeRun` 不捕获安装异常，请求随之失败。
        吞掉的后果是模型看不到远端工具、只按本地能力作答，而调用方无从知道远端缺席。
        """
        if self._remote_tools is None:
            return
        target = await self._execution_target(task_agent, "install_remote_tools")
        await self._remote_tools.install_remote_tools(target)

    def set_guardrail(self, installer: Any) -> None:
        """注入工具安全护栏的安装件（DFX-003 §C03）；装配入口在装齐后调用。

        不注入即不装——护栏未启用的部署零行为。注入口按名字探测（`attach_guardrail`），
        装配层探测落空而护栏已配置时启动失败，不在执行期静默缺席。
        """
        self._guardrail_installer = installer

    async def _install_guardrail(self, task_agent: Optional[object] = None) -> None:
        """执行前把护栏装到本次执行实际使用的智能体实例上；未注入安装件时无操作。

        **目标只经 `_execution_target()` 取**（详设 §4.4）：安装点自己再向资源管理器要
        一次，就会装到登记对象上、而执行用的是另一个，`CL-358cd381693c` 当场失效且无
        异常、无日志。

        **取不到分两种**（详设 §4.4、判据 T88）：`resolve_skill_target()` 对「资源管理器
        缺失」「取用抛出」「登记表里没有该标识」都返回空而不抛，空值有歧义，故用
        `_is_workflow()` 区分——登记的是工作流则跳过并记警告（工作流内部的工具调用不经
        智能体 Rail，护栏对其不生效，这是对「不降级」的已知偏离，登记于 §13）；
        其余一律抛出，本次执行失败。

        **目标非空时不查工作流**：找到了智能体对象即不是工作流，多一次资源登记查询
        会让 T93 的「安装期间 `get_workflow` 查询次数为 0」不成立。

        **幂等、回滚、优先级断言都在安装件里**（`GuardrailInstaller.install`）：
        同实例重入静默返回、失败回滚记账使下一次请求可重试。
        """
        if self._guardrail_installer is None:
            return
        # 配了工厂时 `task_agent` 恒非空（为空则 `_execution_target` 先抛），所以下面的
        # 工作流跳过分支在配了工厂时不可达——配工厂的处理器只走智能体入口（`start()` 校验）。
        target = await self._execution_target(task_agent, "install_guardrail")
        if target is not None:
            await self._guardrail_installer.install(target)
            return
        if await self._is_workflow():
            _logger.warning(
                "护栏安装：登记对象是工作流，工作流内部的工具调用不经智能体 Rail，"
                "护栏对其不生效（智能体=%s）",
                self.agent_id,
            )
            return
        # 异常类型与安装件一致，使调用方只需捕获一种装配失败。
        from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (  # noqa: PLC0415
            GuardrailAssemblyError,
        )

        raise GuardrailAssemblyError(
            "护栏已启用，但取不到安装目标（资源管理器缺失、取用抛出或登记表里没有该标识）："
            f"智能体={self.agent_id}。不降级为无护栏运行。"
        )

    async def _is_workflow(self) -> bool:
        """登记对象是否工作流的缺省判定：假。

        子类 `AgentCoreHandler` 用资源管理器的 `get_workflow` 作了既有实现，覆盖本缺省；
        基类的安装点要能在不依赖子类的条件下调用它，故在此给缺省。子类行为不变。
        """
        return False

    def set_trajectory(self, assembly: Any) -> None:
        """注入轨迹装配件（DFX-001 批一）；装配入口在装齐后调用。

        不注入（None）时 `_bind_trajectory` 恒为空绑定——**默认无轨迹**。
        """
        self._trajectory = assembly

    async def _bind_trajectory(
        self, request: ServeRequest, task_agent: Optional[object] = None
    ) -> Any:
        """按请求把轨迹 rail 绑到执行实例上；未注入装配件或会话标识缺失时为空绑定。

        装配件为空时**不解析实例**（绝大多数部署未开轨迹，为它们各多一次实例解析
        是纯开销——与 `_bind_client_tools` 的空视图短路同款）。
        """
        from agent_runtime.adapters.outbound.trajectory.rail_binding import (  # noqa: PLC0415
            TrajectoryRailBinding,
        )

        assembly = getattr(self, "_trajectory", None)
        if assembly is None:
            return TrajectoryRailBinding(None, None)
        return await assembly.bind(
            await self._execution_target(task_agent, "bind_trajectory"),
            conversation_id=request.conversation_id or "",
            # task_id 随请求透传：审计的轮次归属判据——同会话多 Task 并发
            # 在途时按会话反查会把工具证据记错账（复核轮实证）。它是
            # protocol_adapter 写入 metadata 的关联事实（TASK_ID_META_KEY）。
            task_id=str((request.metadata or {}).get(ServeRequest.TASK_ID_META_KEY) or ""),
        )

    async def _bind_client_tools(
        self, request: ServeRequest, task_agent: Optional[object] = None
    ) -> Any:
        """解析本次调用携带的端侧工具视图并绑到执行实例上；没带则是无操作。

        **空视图不去解析实例**：绝大多数调用不带工具面，为它们各多一次实例解析是纯开销。
        """
        from agent_runtime.adapters.outbound.agentcore.client_tool import (  # noqa: PLC0415
            ClientToolBinding,
            bind_client_tool_view,
        )
        from agent_runtime.domain.client_tool_view import (  # noqa: PLC0415
            parse_client_tool_view,
            reject_server_tool_conflicts,
        )

        view = parse_client_tool_view(request)
        pending = request.resume_pending_calls
        if view.is_empty() and not pending:
            return ClientToolBinding(None, ())
        target = await self._execution_target(task_agent, "bind_client_tools")
        # **绑定期查与服务端工具重名**，照上游 `installLocked`：服务端工具名取自实例能力管理器的
        # `listToolInfo()`（本框架 `list_tool_info`，同一取名面，含工作流、智能体与 MCP 工具）。
        # 生产路径必须传入服务端工具名，否则重名时任务照常完成、检查形同虚设。沿革见台账 NAR-0239。
        reject_server_tool_conflicts(view, await _server_tool_names(target))
        # **待决集合与恢复锚点随请求传进轨**：轨据它们把「重复提交／错关联」与
        # 「续接轮新产生的调用」分开，并把同轮多个待决调用逐个对号。
        # 轨是请求级的，跨请求的 pending 集合在这里活不过边界，故判别依据必须
        # 来自请求本身——待决集合由入站层从存储里的 Task 找回，锚点是它缺失时的退化。
        #
        # **只有待决、没有工具面时也要绑**：上游 `ClientToolRail.bind` 只在两者都空时
        # 返回空绑定。续接轮客户端不一定重发工具面，不绑的话框架重新执行的待决调用
        # 没有人拦，落进常规执行路径后找不到执行体。
        return await bind_client_tool_view(
            target,
            view,
            conversation_id=request.conversation_id or "",
            resume_anchor=request.resume_recovery_point_id,
            pending_calls=pending,
            # 各待决项的中断种类（入站层从存储里的 Task 解析，全种类）：权限确认等别的等待机制上的
            # 调用，轨不把同一调用标识上的恢复输入当作客户端交回的工具结果（Feat-DFX-003b T90）。
            wait_kinds=request.resume_permission_pending,
        )

    async def _stream_query(
        self,
        request: ServeRequest,
        task_agent: Optional[object] = None,
        lease: Optional[_TaskLease] = None,
    ) -> AsyncIterator[QueryChunk]:
        """执行本体。与 `stream_query` 分开只为让工具面的绑定与收尾包住它整段。

        `lease` 只用于 `drained` 位：**框架流开始迭代之前置假，只在自然收尾处置真**。
        极性选「缺省真、放弃时停在假」，因为放弃路径上的生成器 `finally` 通常晚于
        `complete_task` 的读取才运行，靠放弃路径置位会读到过期的假（详设 §4.1.1）。
        """
        if request.is_resume:
            # **端侧工具结果与待决集合对不上 → 在恢复框架执行之前拒绝**（FEAT-009）。
            #
            # 权威 `FEAT-009` 能力表「runtime 恢复校验」：校验「提交结果与 pending 调用集合
            # 的对应关系」，「非法请求必须在恢复 Agent/core 前被拒绝或映射为标准错误」。
            # 规则照上游 `ClientToolRail.convertTargetedResults`：多个待决时必须按调用标识
            # 一次交齐、不多不少；上游在绑定时抛出，其 A2A 执行件把它落成**失败终态**、
            # 异常原文进状态消息（`A2AAgentExecutor.failAndDrain`）。本侧以错误帧表达，
            # 入站层据此落同一个失败终态。
            #
            # **不挂起等下一次**：上游特性说明原话「多 pending 必须一次提交完整结果集合」。
            # 只交了一部分就放行，没交的那几个调用会被当成「新调用」再投影一次——
            # 正是社区 issue #348 报的成环。
            try:
                check_result_targets(request.resume_pending_calls, request.resume_keyed_results)
            except ResultTargetMismatch as exc:
                # 对外文案只有上游原文（`str(exc)`），缺了哪些、多了哪些只在这一行日志里。
                _logger.warning("端侧工具续接的结果与待决调用对不上，未恢复执行：%s", exc.detail)
                yield QueryChunk.of_error(str(exc))
                return
        if lease is not None:
            # 框架执行即将开始：此后放弃路径上生产侧可能仍在跑，`drained` 停在假。
            lease.drained = False
        session = await self._make_session(
            request.conversation_id or None,
            envs=self._session_envs(request),
            task_agent=task_agent,
        )
        provider = self._resp_meta_provider
        session_ready_called = False
        native = None
        cancel_event = asyncio.Event()
        self._inflight.setdefault(request.conversation_id, set()).add(cancel_event)
        # **框架异常在此翻译为失败终态**（权威 `CL-18eb7230f068`：不得让框架异常绕过标准
        # 失败表面）。不拦的后果是异常穿透到协议库，由它兜底成一个通用错误——
        # 那既丢了原生错误码，也让失败终态不在本层掌控。
        # **取消不是失败、不在此翻译**，理由见下面 `except Exception` 一支。沿革见台账 NAR-0240。
        try:
            # **执行前钩子（可选）**：会话建好后、调用 runner 取原生结果流之前调（DP-5：照 Java
            # `runnerSession` 先建会话环境、再 `executeAgentStreaming`）。抛出时仍走框架异常映射，
            # 任务落失败态，runner 一次都不调用。`on_request_done` 照旧在 `finally` 里调用。
            # 详设 §4.1 + 案例 58。
            hook = getattr(provider, "on_session_ready", None) if provider is not None else None
            if callable(hook):
                session_ready_called = True
                try:
                    _ready = hook(session, request)
                    if inspect.isawaitable(_ready):
                        await _ready
                except Exception as exc:  # noqa: BLE001  包成带前缀的 ValueError 走框架异常映射
                    # 文案不带 {exc}：宿主代码的异常消息可能含内部地址或凭据，随失败状态
                    # 消息送到远端客户端就是泄漏。用 `from None` 断开成因链，
                    # 原始异常带 `exc_info` 进服务端日志（详设 001b 第 444 行分支表、第 766 行错误表）。
                    _logger.error("响应元数据提供者：执行前钩子异常", exc_info=exc)
                    raise ValueError("响应元数据提供者：执行前钩子异常") from None
            if request.is_resume:
                # 续接：ResumeInput → 载荷，形状按入口二分（`_native_resume_stream`）——
                # 工作流入口吃 agent-core InteractiveInput；通用/推理型入口吃与首轮同构的
                # dict（真实 `ReActAgent.invoke()` 的入口类型闸只收 dict/str，非替身可见，
                # 见 `_build_resume_inputs` 文档字符串，EDPA-009-ROOTCAUSE-B 现场复现坐实）。
                # 只有 `_invoke` 知道走哪个入口（`_is_workflow()` 探测的是框架的资源登记，
                # 只能在那里问），故这里只传未成形的 ResumeInput，把载荷的实际构造推迟到
                # `_native_resume_stream`。
                resume = ResumeInput(
                    user_supplement=request.resume_user_supplement,
                    recovery_point_id=request.resume_recovery_point_id,
                    keyed_results=request.resume_keyed_results,
                    pending_calls=request.resume_pending_calls,
                    # 各待决项的中断种类（Feat-DFX-003b §4.6.4）：`_build_resume_inputs` 的混杂守卫据它判
                    # 「端侧工具待决之外还有别的种类」。漏传时守卫看到的恒为空，混杂的续接被当成
                    # 普通端侧工具续接交给框架（T89）。
                    permission_pending=request.resume_permission_pending,
                )
                native = await self._native_resume_stream(resume, session, request, task_agent)
            else:
                native = await self._native_stream(
                    self._build_inputs(request), session, request, task_agent
                )
            # 取消有两条路径，缺一条即在某类场景下失效：
            #
            # 其一，**消费侧停止迭代**（决策A / 002 §2.3）：上层 break 或 aclose() 时
            # 本生成器在下一个 yield 点退出，agent-core 原生流随之被 GC/关闭。
            # 该路径的盲区是**框架迟迟不产帧**——迭代阻塞在等待下一帧，上层的取消标志
            # 位置了也走不到检查那一行。
            #
            # 其二，**中断通知契约**（``on_interrupt``）把取消意图带进那个盲区：置位本次执行的
            # 取消事件。**它不单独消除那个盲区**——置位事件本身不使阻塞等待立即结束，需原生流
            # 再产一帧或释放原生等待才会走到循环顶部的取消检查。
            # 二者叠加后，取消在两帧之间生效。沿革见台账 NAR-0241。
            interrupt_seen = False
            error_seen = False
            # **`aclosing` 包的是 `interruptible` 那层生成器**：`interruptible` 在自己的 finally
            # 里关源流；正常耗尽时那句 finally 会执行，**提前退出**时却要等终结器（GC /
            # `shutdown_asyncgens`）驱动。协作式取消正是提前退出：不包时原生清理排在下面的
            # `on_request_done` 之后，而宿主在收尾钩子里复位的请求上下文是原生清理的前置条件。
            # 包上 `aclosing` 后，这条路径的关闭在本块退出时确定发生。原生流本身的收回在下面的
            # `finally` 里无条件做。
            # `interruptible` 运行时是异步生成器（它自己的 `finally` 负责关源流），但签名声明的是
            # `AsyncIterator`，而 `aclosing` 的类型变量只认带 `aclose` 的对象。`interruptible.py`
            # 不在本层、不改它的签名，这里按运行时形态收窄类型。沿革见台账 NAR-0242。
            interruptible_stream = cast(
                AsyncGenerator[QueryChunk, None],
                interruptible(self._adapter.adapt(native), cancel_event),
            )
            async with aclosing(interruptible_stream) as stream:
                async for result in stream:
                    if result.type == QueryChunk.TYPE_INTERRUPT:
                        interrupt_seen = True
                    elif result.type == QueryChunk.TYPE_ERROR:
                        error_seen = True
                    yield result
            # **自然收尾才置真**：源流耗尽且取消事件没置位——生产侧确定已结束，销毁之后清
            # 回调登记是安全的。放弃路径（消费侧 `break`／`aclose`／取消）走不到这里，
            # 位停在假（详设 §4.1.1「回调登记清理的判据」）。放在取尾帧之前：原生流到此已走完，
            # 取尾帧里因取消提前返回也不该把它漏掉。
            if lease is not None and not cancel_event.is_set():
                lease.drained = True
            # **成功终态取值**（§4.1.1 分支表）：流耗尽、未出现过中断帧与错误帧、取消事件未置位、
            # 已注入提供者 → 取值并校验；非空映射则交出尾帧，空映射不交。提供者的异常与校验违规
            # 都包成带「响应元数据提供者」前缀的 ValueError（**断开原因链** `from None`：宿主
            # 抛出的原文可能含内部地址或凭据，只带 `exc_info` 进服务端日志，不随失败终态外发）
            # 走框架异常同一映射，
            # 非流式只放行 ValueError 与 RuntimeError 的原文，包成 ValueError 才能让这句文案到达调用方。
            if provider is not None and _tail_frame_success_terminal(
                interrupt_seen, error_seen, cancel_event
            ):
                try:
                    value = provider.response_metadata(session, request)
                    if inspect.isawaitable(value):
                        value = await value
                        # 异步提供者等待期间请求可能被取消：复查取消状态，
                        # 已取消则不交尾帧（详设 001b「失败、中断、取消的执行不导出」）。
                        if cancel_event.is_set():
                            return
                except Exception as exc:  # noqa: BLE001
                    # 提供者自己抛出（宿主代码异常）：文案不带 {exc}（宿主异常消息可能含
                    # 内部地址或凭据，随失败状态消息送到远端客户端就是泄漏）。用 `from None`
                    # 断开成因链，原始异常带 `exc_info` 进服务端日志（详设 001b 第 444 行分支表、
                    # 第 766 行错误表）。
                    _logger.error("响应元数据提供者：取值异常", exc_info=exc)
                    raise ValueError("响应元数据提供者：取值异常") from None
                try:
                    # **`None` 表示没有元数据，不交尾帧也不失败**：交给 `validate_response_metadata`
                    # 会被判成「必须是映射」的违规，故在此先行放过。沿革见台账 NAR-0243。
                    meta = None if value is None else validate_response_metadata(value)
                except ResponseMetadataRuleViolation as exc:
                    # **规则违规**（我方校验器判出）：保留违反位置（不含元数据的值），加
                    # 「响应元数据提供者」前缀后走同一映射（非流式放行 ValueError 原文，含违反位置）。
                    raise ValueError(f"响应元数据提供者：{exc}") from None
                except Exception as exc:  # noqa: BLE001
                    # **遍历宿主对象时宿主自己抛错**：校验要遍历映射，
                    # 遍历会调宿主的 `items()`／`__getitem__`，那里抛出的原文（内部地址、凭据）
                    # 不能随失败状态消息外发。与上面的规则违规分开走固定文案，原文带 `exc_info`
                    # 进服务端日志。沿革见台账 NAR-0244。
                    _logger.error("响应元数据提供者：取值异常", exc_info=exc)
                    raise ValueError("响应元数据提供者：取值异常") from None
                if meta:
                    yield QueryChunk.of_response_metadata(meta)
        except Exception as exc:  # noqa: BLE001  框架异常一律翻译，不放行
            # **取消不是失败、不在此翻译**：CancelledError/GeneratorExit 继承
            # BaseException，本 except 捕不到它们，自然上抛——取消语义经消费侧
            # 停止迭代传导，本就是预期路径；不另写显式的 except 重抛（门禁 G.ERR.13）。
            # **谁把这里改成 except BaseException，取消就会被误翻译成失败终态**——别改。
            #
            # **框架异常带结构化描述时，照上游 `JiuwenCoreAgentHandler.structuredFailure`
            # 取四项**：状态枚举名作码、数字码、可重试位、不带码前缀的消息，
            # 同一个框架异常给调用方的结构化错误与上游一致。
            # 框架异常意味着生产侧已经结束，这一支按「自然收尾」置真（详设 §4.1.1）：
            # 若不置真，销毁之后不清回调登记，残留会随异常次数线性增长。沿革见台账 NAR-0245。
            if lease is not None:
                lease.drained = True
            failure = _framework_failure(exc)
            if failure is not None:
                _logger.warning(
                    "框架执行异常已翻译为失败终态：类型=%s 码=%s 数字码=%s 可重试=%s",
                    type(exc).__name__, failure.code, failure.numeric_code,
                    failure.retryable,
                )
                yield QueryChunk.of_error(
                    failure.message,
                    code=failure.code,
                    numeric_code=failure.numeric_code,
                    retryable=failure.retryable,
                )
                return
            # 链上没有框架异常基类：上游不构造结构化描述，对外文案按流式与非流式两条路分别照上游取
            # （`_public_failure_text`，待修清单 N16）。异常与调用栈进日志。
            code = _native_error_code(exc)
            _logger.warning(
                "框架执行异常已翻译为失败终态：类型=%s 原生码=%s",
                type(exc).__name__, code or "无", exc_info=True,
            )
            # 保留框架原生错误码（权威 `:39` MUST）。取不到码时留空，
            # 不编造——空码位表达「框架没给码」，编一个会让调用方据此做错分支。
            yield QueryChunk.of_error(_public_failure_text(exc, streaming=request.stream), code=code)
        finally:
            # **每条路径都在此收回原生流**：`interruptible` 与 `aclosing` 只关适配层那层生成器，
            # `stream_adapter.adapt` 自己不透传 `aclose` 给源流，故原生流的 `finally` 靠这里驱动。
            # 只在未消费时关会让协作式取消（它把消费标志置真）的原生清理排到 `on_request_done`
            # 之后。判据：
            # `test_boundary_cooperative_cancel_closes_native_stream_before_request_done`。
            # 已耗尽的异步生成器 `aclose()` 是空操作，因此无条件关闭不改变成功路径的行为；
            # 未消费的原生迭代器若只被 GC 关闭，宿主无法及时释放在建时占的资源。
            # 沿革见台账 NAR-0246。
            try:
                _aclose = getattr(native, "aclose", None)
                if callable(_aclose):
                    try:
                        _closed = _aclose()
                        if inspect.isawaitable(_closed):
                            await _closed
                    except Exception:  # noqa: BLE001  关闭失败不掩盖主路径结果
                        _logger.warning("_stream_query: native aclose failed", exc_info=True)
            finally:
                # **收回原生流被取消时，下面的清理照做**（全量检视 3351d38e9 严重项）：
                # `await _closed` 这次等待被打断抛 `CancelledError`，`except Exception` 接不住；
                # 清理不放在 `finally` 里时，后面的在途登记注销与 `on_request_done` 会整段被跳过，
                # `_inflight` 里的桶留着不删。取消本身照旧往上抛，这里不吞。沿革见台账 NAR-0247。
                bucket = self._inflight.get(request.conversation_id)
                if bucket is not None:
                    bucket.discard(cancel_event)
                    if not bucket:
                        self._inflight.pop(request.conversation_id, None)
                # **收尾钩子（可选）**：只要 on_session_ready 已被调用就调（含它自己抛出的情形，因为宿主
                # 可能在抛出前已设置变量）。抛出的异常只记日志、不上抛，以免掩盖请求本身的结果。
                if session_ready_called:
                    done = getattr(provider, "on_request_done", None)
                    if callable(done):
                        try:
                            # **只在 finally 里调一次**（详设 2.3.1）：经聚合入口的提前关闭收尾
                            # 在调用方上下文、复位成立；消费方裸 break 且不显式关闭的仍由终结器
                            # 另起任务，跨任务复位可能失败——宿主自己容忍，运行时只负责调一次、
                            # 异常只记日志。
                            _done = done(session, request)
                            if inspect.isawaitable(_done):
                                await _done
                        except Exception:  # noqa: BLE001  收尾钩子失败不掩盖请求结果
                            _logger.warning(
                                "响应元数据提供者 on_request_done 异常（已忽略，不掩盖请求结果）",
                                exc_info=True,
                            )

    async def on_interrupt(
        self, conversation_id: str, reason: InterruptReason
    ) -> None:
        """中断通知契约：叫停该会话下在途的框架执行（权威 `CL-8617f01064a7`）。

        **不调用框架的全局停止方法**。框架那个方法不带任何参数、停的是整个 runner——
        用它响应单个会话的取消，会把本进程里所有其他会话的执行一起停掉。
        取消一个会话不该影响另一个会话，这是会话隔离的底线。

        故本方法只做本地侧的叫停：置位取消事件。注意：置位事件本身不使帧内阻塞
        的迭代立刻结束——需原生流再产一帧或释放原生等待才结束。
        **框架侧是否真的停下由框架决定**——权威 `CL-fad58bb77d74` 的协作式语义，
        强制中断不在承诺内（`CL-a70d92340d8e`），本实现不夸大为强制中断。

        实现者必须保证：不抛出、不阻塞（契约要求）。对未知会话是空操作。沿革见台账 NAR-0248。
        """
        del reason  # 各类取消原因的本地处置相同：一律叫停在途迭代
        for event in tuple(self._inflight.get(conversation_id, ())):
            event.set()

    async def clear_session(self, conversation_id: str) -> None:
        """清理该会话的框架侧状态（权威 SPI，`CL-966d805f3ec4` MUST）。

        **两步，与对标同构**（`JiuwenCoreAgentHandler.clearSession`）：

        1. **释放框架会话**——框架侧与该会话关联的资源
        2. **清理上下文**——该会话在上下文引擎里累积的对话上下文

        两步都做才算清干净：只释放会话而不清上下文，重置后的下一轮仍会看见旧对话；
        只清上下文而不释放会话，框架侧资源留到进程退出。

        **空标识直接返回**：空标识在框架侧不对应任何会话，传下去会清到非预期的位置。
        对标同样有这道守卫。

        **单步失败不阻断另一步，也不上抛**：清理是尽力而为的收尾动作，调用方
        （会话重置路径）拿它的失败没有可做的处置；让它抛出只会把一次重置变成一次报错。
        失败记日志，运维据此判断是否有资源滞留。

        全程 duck-typed 调用，不 import 框架类型——与本模块其余部分一致，
        使未安装该框架的部署不因导入失败而起不来。
        """
        if not conversation_id:
            return

        release = getattr(self._runner, "release", None)
        if release is not None:
            try:
                await release(conversation_id)
            except Exception:  # noqa: BLE001  见上：清理失败不阻断、不上抛
                _logger.warning(
                    "释放框架会话失败，可能有资源滞留：会话=%s", conversation_id,
                    exc_info=True,
                )

        engine = await self._context_engine()
        if engine is not None:
            try:
                await engine.clear_context(session_id=conversation_id)
            except Exception:  # noqa: BLE001
                _logger.warning(
                    "清理会话上下文失败，重置后可能仍看见旧对话：会话=%s", conversation_id,
                    exc_info=True,
                )

    async def resolve_skill_target(self) -> Optional[object]:
        """解析出本处理器当前的可接收 skill 实例；拿不到返回 None（`SkillTargetResolver`）。

        **本适配件按 agent 标识调用执行入口、不在构造期持有实例**，故这一层要现取。
        这也正是 Feat-Func-005b §4.1 把「取材」与「移交」切成两个时相的原因：
        取材在启动期一次做完，移交要等到拿得到实例的那一刻。

        **本方法 await 解析入口**。该入口在框架里是协程——不 await 的话拿到的是一个
        协程对象，它当然没有接收方法，于是移交会被静默判成「目标不承载 skill」，
        而每次请求还多泄漏一个未等待的协程。

        实现者必须保证：解析失败**返回空而不抛出**——拿不到实例不是错误，
        是这个部署形态下没有移交对象，请求应照常处理。
        """
        resource_mgr = getattr(self._runner, "resource_mgr", None)
        get_agent = getattr(resource_mgr, "get_agent", None) if resource_mgr else None
        if get_agent is None:
            _logger.debug("执行后端未提供实例解析入口，本次不做材料移交：%s", self.agent_id)
            return None
        try:
            agent = get_agent(self.agent_id)
            if inspect.isawaitable(agent):
                agent = await agent
        except Exception:  # noqa: BLE001  见文档字符串
            _logger.warning("取智能体实例失败，本次不做材料移交：%s", self.agent_id, exc_info=True)
            return None
        return agent

    async def _execution_target(
        self, task_agent: Optional[object] = None, point: str = ""
    ) -> Optional[object]:
        """本次执行实际使用的智能体对象；本篇恒为 `resolve_skill_target()` 的结果。

        **取这个对象的单一取法**（§C03）。安装点只能经它取目标，不得自己再向资源
        管理器要一次、也不得另造取法：`Feat-Func-*b` 的对象工厂篇要在这一处扩展
        「配了工厂时取任务对象」，绕开它就会把护栏装到登记的对象上、而实际执行的是
        另一个对象——`CL-358cd381693c`「任何工具调用不得绕过权限拦截 Rail」当场失效，
        且无异常、无日志。

        **前提**：登记的智能体提供者每次返回同一个对象。框架的 `ResourceMgr.get_agent`
        每次调用都会调一次登记的提供者，本方法每轮再取一次，因此「安装点拿到的对象」
        与「本次执行用的对象」是两次提供者调用的结果；提供者若每次新建对象，护栏会
        装在即弃实例上。仓内登记写法（`add_agent(card, lambda: agent)`）返回的都是
        稳定实例，现有永久轨安装件同此前提；该前提登记于详设 §13。

        **不得改成共享缓存**：两条取法各有其时相，缓存会把「本次执行用哪个对象」
        这个判断固化成构造期的一次快照。

        **配了工厂时 `task_agent` 必须非空**（详设 §4.1.1「执行对象的单一取法」）：为空说明
        令牌丢了，此时**回退到登记对象是错的**——那会把护栏、工具与轨迹装到一个本次根本不
        执行的对象上，最后执行的是另一个，`CL-358cd381693c` 当场失效且无异常、无日志。
        故抛 `RuntimeError` 而不是返回空。`point` 只进失败文案，用于定位是哪一处丢的。
        """
        if self._has_agent_factory():
            if task_agent is None:
                raise RuntimeError(
                    "Per-task agent binding lost at "
                    f"{point or 'unknown point'}: refusing to fall back to the registered agent"
                )
            return task_agent
        return await self.resolve_skill_target()

    async def _context_engine(self) -> Any:
        """取本处理器所属智能体的上下文引擎；取不到返回 None。

        **是协程**：实例解析入口在实际安装的框架包里是 `async def`
        （`ResourceManager.get_agent`）。同步调用且不 await 时拿到的是协程对象，
        `getattr(coroutine, "context_engine", None)` **恒为 None**，上下文清理对真实框架
        不生效，每次还多泄漏一个未等待的协程；清理不发生时无异常无告警，只是重置会话后
        用户仍看得见上一轮对话。本方法与同一条路径上的 `resolve_skill_target` 保持同一种
        解析方式。

        路径与对标一致：资源管理器 → 智能体 → 上下文引擎。任一环缺失都返回 None
        而不抛出——**不是每种智能体都配上下文引擎**，缺失是正常形态不是故障。沿革见台账 NAR-0250。
        """
        resource_mgr = getattr(self._runner, "resource_mgr", None)
        get_agent = getattr(resource_mgr, "get_agent", None) if resource_mgr else None
        if get_agent is None:
            return None
        try:
            agent = get_agent(self.agent_id)
            if inspect.isawaitable(agent):
                agent = await agent
        except Exception:  # noqa: BLE001  取不到智能体不构成清理失败
            _logger.debug("取智能体失败，跳过上下文清理：%s", self.agent_id, exc_info=True)
            return None
        engine = getattr(agent, "context_engine", None)
        if engine is not None:
            return engine
        # 深度智能体自己不挂上下文引擎，上下文在它内部的推理智能体上（照上游
        # `JiuwenCoreAgentHandler.contextEngine` 的 `DeepAgent` 分支：取 `reactAgent()` 再取其引擎）。
        # 少这一支时清会话只删了检查点，下一轮会把进程内缓存的旧对话原样写回。
        inner = getattr(agent, "react_agent", None)
        return getattr(inner, "context_engine", None) if inner is not None else None

    @staticmethod
    def _build_interactive_input(resume: ResumeInput) -> Any:
        """把续接输入译成 agent-core `InteractiveInput`。

        工作流入口把它整个作为载荷；通用/推理型入口**只在远端批次回灌时**把它放进
        载荷的 `query` 值里（外层仍是 dict，见 `_build_resume_inputs`），
        **绝不把它直接作为载荷**——那会被入口类型闸拒绝，见下文。
        工作流入口：`persistence.WorkflowStorage._process_interactive_inputs`
        认得 `InteractiveInput`（`raw_inputs`/`user_inputs` 两种形态都能正确落位），
        这是它的原生契约。

        `ReActAgent.invoke()` 的入口类型闸（`isinstance(inputs, (dict, str))`）对整份入参为
        `InteractiveInput` 的调用**必拒**（错误原文 `Input must be dict with 'query' or str`）。
        这不是某个分支的形状问题，是"通用/推理型入口不接受把 InteractiveInput 当作**整份入参**"，
        故本方法的产物整体不进通用/推理型这一档的入参路径。
        （放进 dict 的 `query` 键是另一回事，见 `_build_resume_inputs`。）沿革见台账 NAR-0251。
        """
        interactive_input_type = _interactive_input_type()

        if resume.keyed_results:
            # 批量回灌（FEAT-004 §4.3）：**一个** InteractiveInput 承载全批，单次恢复 core。
            # agent-core 按 node_id 逐项分发进 NodeSession（persistence._process_interactive_inputs）。
            interactive = interactive_input_type()
            for key, value in resume.keyed_results.items():
                interactive.update(key, _normalized_result(value))
            return interactive
        if resume.recovery_point_id:
            interactive = interactive_input_type()
            interactive.update(resume.recovery_point_id, resume.user_supplement)
            return interactive
        return interactive_input_type(resume.user_supplement)

    @staticmethod
    def _build_resume_inputs(resume: ResumeInput, request: ServeRequest) -> dict[str, Any]:
        """通用/推理型（ReAct/DeepAgent）续接的载荷：与首轮同构的 dict。

        **载荷本身不是** `InteractiveInput`（定向交回与远端批次回灌时它只出现在 `query`
        的值里，见下文）。真实框架 `ReActAgent.invoke()` 的入口类型闸只收 `dict` 或
        `str`——**裸的** `InteractiveInput`（pydantic BaseModel）两者都不是，恒被拒
        （`ValueError: Input must be dict with 'query' or str`），任何无
        `recovery_point_id` 的自由文本续接都会命中。

        客户端自由文本续接没有独立的"续接输入类型"：续接与首轮走同一入口、同一载荷形状，
        框架自己在会话上已保存的中断状态（`pending_component_id` 等）里识别
        "这是续接"，把 query 文本当补充值归位。**客户端侧的 `recovery_point_id`
        在这条入口没有落点**——那是工作流形态按 node_id 分发的概念（对标 Java
        `A2AEnabledServeOrchestrator` 的客户端续接同样只传纯文本 `Part.text`）。

        载荷恒为 dict，`query` 位按续接的来源取三种值：

        - **端侧工具按调用标识定向交回的结果**（`pending_calls` 与 `keyed_results` 都非空）→
          `query` 放 `InteractiveInput`，`user_inputs` 即 `{调用标识: 结果}`。这是上游
          核心实现的同一形态：`JiuwenCoreAgentHandler.buildInputs` 见到
          `runtime.remoteToolResults` 就构造 `InteractiveInput` 放进 query 键。框架的
          `InvokeInputs.query` 本就声明为 `str` 或 `InteractiveInput`，续接时原样转进
          `ctx.extra["_resume_user_input"]`，端侧工具轨按各自的调用标识取值——
          **同轮多个待决调用各得其所**；压成一段文本时多个待决调用无从区分。
        - **远端批次回灌**（`keyed_results` 非空、没有待决集合）→ `query` 的值同样是按工具调用
          标识分项的 `InteractiveInput`，取值经 `_build_interactive_input` 归一，不带本轮消息的
          Part。上游同一处（`buildInputs`：`runtime.remoteToolResults` 存在即
          `inputs.put(INPUT_QUERY, interactiveInput)`），也是框架自己认的续接形态——
          深度型的 `_is_resume_input` 就以「query 是 `InteractiveInput`」判续接，
          推理型把它原样交给中断轨，轨按本次调用的标识取出它那一项
          （`interrupt_base._get_user_input`）。类型闸只查外层，dict 照常通过。
          取 `keyed_results` 的首值当文本不可行：同一轮两个远端调用时，两条轨取到的是同一个值，
          第二个调用的结果被第一个顶掉；远端结果为空串时，推理型入口见到空 `query` 即抛
          「Input must contain 'query'」（`_inner_invoke` 的首个校验）。
        - **其余情形** → 文本。框架在会话上保存的中断状态里识别「这是续接」，
          把 query 文本当补充值归位。沿革见台账 NAR-0252。
        """
        #: 受理件给出的确认终局（`{调用标识: {approved|feedback|cancel: …}}`），
        #: 由编排层在剥除确认载荷时写进续接块（§4.6.5）。
        confirmations = request.resume_confirmations
        # **两类待决项与两条回灌渠道都不能同轮放行**（详设 §4.6.4/T89 的原话：待决项混杂
        # ——端侧工具项与权限确认项同轮——由本篇新增的守卫使续接失败；且 `keyed_results`
        # 与 `confirmations` 同时非空视为非法）。两个条件都判：前者挡「两类待决」，
        # 后者挡「两条渠道同时给值」——它们都经同一定向恢复输入面交给框架，无法逐条区分
        # 来源，合并放行会把一类当成另一类。
        #
        # **「两类待决」按种类判，不按两张表是否都非空判**：`permission_pending` 是入站层从存储里的
        # Task 解析出的全种类映射（`permission_pending_of` 不过滤），端侧工具等待点上它就是
        # `{调用标识: client_tool}`——只看非空，每一次端侧工具续接都会被拒。判法照上游
        # `ClientToolRail.parsePending`：有端侧工具项、又并非全是端侧工具项即混杂（没有种类标记的项
        # 也算非端侧工具项）。
        mixed_waits = bool(resume.pending_calls) and any(
            kind != CLIENT_TOOL_INTERRUPT_KIND for kind in resume.permission_pending.values()
        )
        mixed_channels = bool(resume.keyed_results and confirmations)
        if mixed_waits or mixed_channels:
            raise PendingItemsMalformed(MIXED_PENDING_KINDS)
        if confirmations:
            # **确认终局翻成框架的定向恢复输入**（§4.6.5）：框架按调用标识取自己那一项，
            # 与端侧工具结果同一形态（`InteractiveInput`）。漏掉这一步，确认应答会被当成
            # 普通续接文本交下去，框架看不到任何一个调用的终局——首轮与续接轮
            # 都停在「要求确认」，工具一次都不执行。沿革见台账 NAR-0253。
            interactive = _interactive_input_type()()
            for call_id, value in confirmations.items():
                interactive.update(call_id, value)
            confirmed: dict[str, Any] = {
                "query": interactive,
                "conversation_id": request.conversation_id or "",
            }
            _put_parts(confirmed, request)
            return confirmed
        if resume.pending_calls and resume.keyed_results:
            interactive = _interactive_input_type()()
            for call_id, value in resume.keyed_results.items():
                interactive.update(call_id, value)
            targeted: dict[str, Any] = {
                "query": interactive,
                "conversation_id": request.conversation_id or "",
            }
            _put_parts(targeted, request)
            return targeted
        if resume.keyed_results:
            # 不带本轮消息的 Part：回灌轮没有新的用户消息，Java 同处直接返回。
            return {
                "query": _AgentCoreRuntimeHandler._build_interactive_input(resume),
                "conversation_id": request.conversation_id or "",
            }
        query = resume.user_supplement
        payload: dict[str, Any] = {"query": query or "", "conversation_id": request.conversation_id or ""}
        # 续接轮本轮消息自带的 Part 与首轮同一个键、同一种取法（FEAT-036 R-RT-1／R-RT-2），
        # 见 `_build_inputs` 里 `PARTS_INPUT_KEY` 那段说明。
        _put_parts(payload, request)
        return payload

    async def _make_session(
        self,
        session_id: Any,
        envs: Optional[dict[str, Any]] = None,
        task_agent: Optional[object] = None,
    ) -> Any:
        """建 agent-core 会话（execute/resume 同构，checkpoint 可跨恢复）。

        **必须带上智能体卡片**：框架在执行前调 `session.pre_run()`，其中要用到卡片；
        不带则报「NoneType 没有 id」。**这条只在通用智能体入口上暴露**——
        工作流入口不走那段校验，只测工作流形态时看不出来。

        取不到卡片时仍建会话（不带卡片）：那是替身或裸环境，让框架自己报更清楚的错，
        好过在这里先抛一个「卡片取不到」——后者会掩盖真正的装配问题。

        agent-core 不可用（裸/stub 测试）→ None，退化为不传 session。

        **执行环境（`envs`）在两个分支上都要带**（详设 §4.2）：有卡片分支是智能体入口走的那条，
        无卡片分支正是工作流入口走的那一支——只改前者，工作流内组件读不到身份与部署层键
        （变异 m2，§12.2 表）。`envs` 为 `None` 时不传该实参，与引入前逐字相同。
        沿革见台账 NAR-0254。
        """
        try:
            from openjiuwen.core.session.agent import create_agent_session
        except Exception:  # noqa: BLE001  agent-core 未装（裸/stub）
            return None
        # **配了工厂时卡片取自任务对象**：会话的 `pre_run()` 要读卡片，而本次执行用的是任务
        # 对象，登记对象的卡片可能与它不同（同会话换对象时正是如此）。取法与其余五处同一
        # 出口（`_execution_target`），不自己再向资源管理器要一次。
        if self._has_agent_factory():
            target = await self._execution_target(task_agent, "make_session")
            card = getattr(target, "card", None)
        else:
            card = await self._agent_card()
        if card is None:
            if envs is None:
                return create_agent_session(session_id=session_id)
            return create_agent_session(session_id=session_id, envs=envs)
        if envs is None:
            return create_agent_session(session_id=session_id, card=card)
        return create_agent_session(session_id=session_id, envs=envs, card=card)

    async def _agent_card(self) -> Any:
        """取本处理器所属智能体的卡片；取不到返回 None。

        **取智能体的方法可能是协程**——真实框架的资源查询是异步的，替身多为同步。
        两种都容纳：拿到可等待对象就等它。

        任一环缺失都返回 None 而不抛出——替身与裸环境本就没有这条链。
        """
        resource_mgr = getattr(self._runner, "resource_mgr", None)
        getter = getattr(resource_mgr, "get_agent", None) if resource_mgr else None
        if getter is None:
            return None
        try:
            agent = getter(self.agent_id)
            if inspect.isawaitable(agent):
                agent = await agent
        except Exception:  # noqa: BLE001  取不到智能体不构成失败
            return None
        return getattr(agent, "card", None)

    async def _native_stream(
        self,
        inputs: dict[str, Any],
        session: Any,
        request: ServeRequest,
        task_agent: Optional[object] = None,
    ) -> AsyncIterator:
        raise NotImplementedError

    async def _native_resume_stream(
        self,
        resume: ResumeInput,
        session: Any,
        request: ServeRequest,
        task_agent: Optional[object] = None,
    ) -> AsyncIterator:
        raise NotImplementedError

    @staticmethod
    def _build_inputs(ctx: ServeRequest) -> dict[str, Any]:
        """把执行上下文映射为框架入参。

        **这里只写本框架执行链路真正读取的键**：查证结果是 `query`、`conversation_id`、
        `user_id` 三项。空间标识在本框架源码里零取用；租户标识只出现在与 agent 执行
        无关的模块；对话消息在执行入参这一层不被读取（框架的多轮上下文由它自己的会话
        与上下文引擎维持，那正是 P3 划给框架的职责）。

        **与对标的差异及理由**：对标把空间、租户、对话消息一并写进执行入参，因为它对接的是
        另一语言实现的同名框架、那一侧读这些键。本侧写进去是**死键**——不产生任何效果，
        却会让读代码的人以为身份已经生效。

        权威 `CL-8da90dd80935` MUST 要求 adapter 消费这些字段，本实现经**执行环境**
        （`_request_envs`）承载它们：框架把执行环境当作不透明字典存在会话上，
        集成方的组件可从中取用。那是本侧有效的落点，见 `_run_kwargs`。

        **空值不写键**：写空串等于断言「这个身份为空」，而事实是调用方没提供。
        """
        inputs: dict[str, Any] = {
            "query": ctx.last_user_query(),
            "conversation_id": ctx.conversation_id or "",
        }
        if ctx.user_id:
            inputs["user_id"] = ctx.user_id
        _put_parts(inputs, ctx)
        return inputs


class AgentCoreHandler(_AgentCoreRuntimeHandler):
    """openJiuwen agent-core 的**通用**适配器——不区分智能体类型。

    权威 `CL-fb200d3d7221` 明写对标的适配器「接受任意 agent，通过反射调用执行入口，
    **不区分推理型／深度型／工作流型**」；`CL-68020996f1b3` 的能力项同样把三种形态归在
    一个适配器下。

    ## 三种形态的唯一差异，以及为什么它不该是三个类

    差异只有一处：工作流形态走框架的工作流执行入口，另两种走通用智能体入口。
    **那是框架的入口分歧，不是适配器的职责分歧**——为它分出三个类，得到的是
    逐字重复的子类，以及一处调用方必须提前知道「这个智能体是什么形态」的耦合。

    本类**按框架实际提供的入口择取**：有工作流入口且该标识是工作流时用它，
    否则用通用入口。装配方只需给出标识与执行后端，不必先分类。

    ## 旧名保留为别名

    `ReActAgentHandler`／`DeepAgentHandler`／`WorkflowAgentHandler` 仍可用，
    指向本类。**不删是因为它们散在判据与部署脚本的二十余处**——一次性改名会把
    「收敛适配器」这件事和「改二十处调用」混在一起，出了问题分不清是哪一半引起的。
    沿革见台账 NAR-0255。
    """

    async def _native_stream(
        self,
        inputs: dict[str, Any],
        session: Any,
        request: ServeRequest,
        task_agent: Optional[object] = None,
    ) -> AsyncIterator:
        return await self._invoke(inputs, session, request, task_agent=task_agent)

    async def _native_resume_stream(
        self,
        resume: ResumeInput,
        session: Any,
        request: ServeRequest,
        task_agent: Optional[object] = None,
    ) -> AsyncIterator:
        # **载荷的形状要等 `is_workflow` 探测完才能选**：两条入口吃不同的类型，
        # 不是同一类型的两种取值（见 `_build_interactive_input`／`_build_resume_inputs`
        # 文档字符串）——工作流入口吃 InteractiveInput，通用/推理型入口吃 dict，
        # 传错类型在真实框架下必被入口类型闸拒绝。探测结果顺带传给 `_invoke`，
        # 避免同一次续接对框架资源登记探测两遍。
        # 配了工厂时**不探测**工作流：工厂产出的是智能体对象，配工厂的处理器只走智能体入口
        # （`start()` 校验已使工作流型处理器启动失败），探测结果恒为假、白问一次资源登记。
        is_workflow = False if self._has_agent_factory() else await self._is_workflow()
        if is_workflow:
            payload = self._build_interactive_input(resume)
        else:
            payload = self._build_resume_inputs(resume, request)
        return await self._invoke(
            payload, session, request, is_workflow=is_workflow, task_agent=task_agent
        )

    async def _invoke(
        self,
        payload: Any,
        session: Any,
        request: ServeRequest,
        *,
        is_workflow: Optional[bool] = None,
        task_agent: Optional[object] = None,
    ) -> AsyncIterator:
        """择取框架执行入口。首轮与续接**同一条路径**——两者只是载荷不同。

        **择取依据是框架的资源登记，不是调用方的声明**：问框架「这个标识是不是
        工作流」，而不是让装配方告诉我们。调用方本来就不该知道这件事——
        它换个形态重新部署时，不该同时改一行装配代码。

        **`is_workflow` 可由调用方预探测传入**（`_native_resume_stream` 因构造载荷
        已探测过一次），省去重复探测；首轮路径不传，这里自己探测。
        """
        kwargs = self._run_kwargs(session=session, request=request)
        if self._has_agent_factory():
            # **配了工厂：运行入口收任务对象，不收资源键**（详设 §4.1.1）。不再探测工作流——
            # 工厂产出的是智能体对象；探测也无意义，因为 `start()` 已使工作流型处理器启动失败。
            target = await self._execution_target(task_agent, "invoke")
            return self._runner.run_agent_streaming(target, payload, **kwargs)
        if is_workflow is None:
            is_workflow = await self._is_workflow()
        if is_workflow:
            return self._runner.run_workflow_streaming(self.agent_id, payload, **kwargs)
        return self._runner.run_agent_streaming(self.agent_id, payload, **kwargs)

    async def _is_workflow(self) -> bool:
        """本标识是否为工作流形态。

        **探测方法可能是协程**——真实框架的资源查询正是异步的，而测试替身多为同步。
        故两种都容纳：拿到可等待对象就等它。只按同步调用时，在真实框架下
        `bool(协程对象)` 恒为真，**所有智能体都会被误判为工作流**，而同步替身看不出来。

        **取不到判据时退回通用入口**：通用入口是框架的主路径，工作流是其分支；
        判不出时走主路径，最坏是框架自己报「这不是一个智能体」——那比走错分支后
        得到一个语焉不详的空流可诊断得多。沿革见台账 NAR-0256。
        """
        resource_mgr = getattr(self._runner, "resource_mgr", None)
        if resource_mgr is None:
            return False
        for probe in ("get_workflow", "has_workflow"):
            fn = getattr(resource_mgr, probe, None)
            if fn is None:
                continue
            try:
                result = fn(self.agent_id)
                if inspect.isawaitable(result):
                    result = await result
                return bool(result)
            except Exception:  # noqa: BLE001  探测失败即视为非工作流，见方法文档
                return False
        return False


#: 三种形态的旧名，指向同一个通用适配器（见 `AgentCoreHandler` 的类文档）。
#: **它们不是三种能力**——保留只为不打断既有调用方。
ReActAgentHandler = AgentCoreHandler
DeepAgentHandler = AgentCoreHandler
WorkflowAgentHandler = AgentCoreHandler


#: 框架异常没带状态枚举时的兜底码，逐字取自上游 `JiuwenCoreAgentHandler.structuredFailure`
#: （`getStatus() == null ? "AGENT_CORE_ERROR" : getStatus().name()`）。
_FRAMEWORK_FALLBACK_CODE = "AGENT_CORE_ERROR"

#: 失败终态的通用文案，逐字取自上游 `A2AAgentExecutor.publicErrorMessage`：失败消息为空白、或非流式
#: 调用里异常既不是框架异常也不属于放行的三类时对外给它（`_public_failure_text`）。
GENERIC_FAILURE_TEXT = "Agent execution failed"


def _passes_as_previously_handled(exc: BaseException) -> bool:
    """异常是否对应上游 `publicErrorMessage` 的 `isPreviouslyHandled` 三类（原文放行）。

    上游三类是 `IllegalArgumentException`、`IllegalStateException`、`NullPointerException`
    （含子类，按 `instanceof` 判）。Python 侧的对应是本侧判断，只取语义对得上的：

    - `IllegalArgumentException` ↔ `ValueError`（含子类）：Python 文档对它的定义是「参数类型对、
      取值不合适」，与 Java 同一含义
    - `IllegalStateException` ↔ `RuntimeError`（含子类，**除去** `NotImplementedError` 与
      `RecursionError`）：CPython 自己在「调用时机不对」时抛它（迭代中改字典、事件循环已关、
      协程重复等待），Java 此时抛的正是 `IllegalStateException`。两个除外的子类语义另有对应：
      `NotImplementedError` 对应 `UnsupportedOperationException`，`RecursionError` 对应
      `StackOverflowError`（`Error`，上游不经 `publicErrorMessage`），均不在放行之列
    - `NullPointerException`：**不映射**。Python 没有空引用异常，对 `None` 取属性抛
      `AttributeError`、调用或下标抛 `TypeError`，两者都远宽于空引用；`AttributeError.obj`
      在手工构造时同样为 `None`，也分不出来
    """
    if isinstance(exc, (NotImplementedError, RecursionError)):
        return False
    return isinstance(exc, (ValueError, RuntimeError))


def _java_message(exc: BaseException) -> Optional[str]:
    """异常在 Java 语义下的 `getMessage()`（虚方法，子类可覆写）；为 null 时返回 None。

    - 唯一参数是 `None`（`ValueError(None)`）：null。它的 `str` 是 `"None"`，不能当消息原文
    - 构造时不带参数：取 `str(exc)`，为空串才是 null。**不以「没带参数」判 null**：靠覆写 `__str__` 给出
      消息的异常（pydantic `ValidationError` 等）构造后 `args` 为空，消息只在 `str` 里——对应 Java 子类覆写
      `getMessage()`
    - 其余取 `str(exc)`（带了空串参数时照样是空串，不是 null）
    - 取 `str(exc)` 本身出错（覆写的 `__str__` 抛异常）：null，不让失败文案的生成把失败态吞掉
    """
    if len(exc.args) == 1 and exc.args[0] is None:
        return None
    try:
        text = str(exc)
    except Exception:  # noqa: BLE001 覆写的 __str__ 自身出错：当作取不到消息，任务照常落失败态
        return None
    if not exc.args and not text:
        return None
    return text


def _stream_error_text(exc: BaseException) -> str:
    """上游流式错误事件的 `error` 位（`JiuwenCoreAgentHandler.errorEvent`）：
    `ex.getMessage() != null ? ex.getMessage() : ex.toString()`。

    消息为 null（`_java_message`）时 `toString()` 只剩类名：本侧取 `模块.类名`，内建异常只写类名、不带
    `builtins.`（本侧取舍：上游恒为全名，如 `java.lang.IllegalStateException`）。
    """
    message = _java_message(exc)
    if message is not None:
        return message
    cls = type(exc)
    return cls.__qualname__ if cls.__module__ == "builtins" else f"{cls.__module__}.{cls.__qualname__}"


def _public_failure_text(exc: BaseException, *, streaming: bool) -> str:
    """链上没有框架异常时对外的失败文案，照上游分流式与非流式两条路（待修清单 N16）。

    - **流式**（`message/stream`）：上游适配件 `JiuwenCoreAgentHandler.streamQuery` 捕获后发错误事件
      `{type: error, error: <消息>}`；执行件 `handleStreamingChunk` 经 `streamChunkFailure` 取它
      （`AgentCoreEnvelopeText.businessText` 对这种事件取不到业务文本，落到 `error` 键），包成
      `IllegalStateException` 交 `failAndDrain`，`publicErrorMessage` 对这一类非空白消息原样放行。
      故异常原文上 wire，空白时给通用文案
    - **非流式**（`message/send`）：异常从 `query` 抛出，执行件 `failAndDrain` 直接拿到原异常，
      `publicErrorMessage` 只对 `isPreviouslyHandled` 三类且消息非 null、非空白时放行
      （`_passes_as_previously_handled`、`_java_message`），其余给通用文案

    空白按 Java `isBlank` 判（`is_blank_text`）。
    """
    if streaming:
        text = _stream_error_text(exc)
    elif _passes_as_previously_handled(exc) and _java_message(exc) is not None:
        text = str(exc)
    else:
        return GENERIC_FAILURE_TEXT
    return GENERIC_FAILURE_TEXT if is_blank_text(text) else text


async def _server_tool_names(target: Any) -> tuple[str, ...]:
    """实例能力管理器上已注册的工具名（上游 `getAbilityManager().listToolInfo()` 的名字面）。

    实例解析失败（`None`）或实例不带能力管理器时为空：那时本就没有可被遮蔽的服务端工具，
    `bind_client_tool_view` 对同一形态也是降级不绑。取名本身出错不吞——吞掉等于把重名检查
    换个形态关掉。
    """
    manager = getattr(target, "ability_manager", None)
    if manager is None:
        return ()
    infos = manager.list_tool_info()
    if inspect.isawaitable(infos):
        infos = await infos
    return tuple(name for name in (getattr(info, "name", None) for info in infos or ()) if name)


class _FrameworkFailure(NamedTuple):
    """从框架异常取出的结构化失败描述，四项对应上游 `AgentFailureDescriptor` 加消息。"""

    code: str
    numeric_code: Optional[int]
    retryable: bool
    message: str


def _framework_failure(exc: BaseException) -> Optional[_FrameworkFailure]:
    """沿异常及其 `__cause__` 链找第一个框架异常基类实例，取出结构化失败描述。

    照上游 `JiuwenCoreAgentHandler.structuredFailure`：从捕获到的异常本身开始沿成因链
    逐个看，**第一个**是框架 `BaseError` 的即取——外层框架异常包着内层框架异常时，
    取外层那个。取值四项：

    | 项 | 取自 | 上游 |
    |---|---|---|
    | 码 | 状态枚举名；枚举缺失时为 `AGENT_CORE_ERROR` | `getStatus().name()` |
    | 数字码 | 数字码属性；不是整数时不给 | `getCode()` |
    | 可重试位 | 可恢复属性，只认布尔真值 | `isRecoverable()` |
    | 消息 | 消息属性，**不带 `[码] ` 前缀**；为空时使用固定文案 `Agent execution failed` | `getMessage()` |

    **判定用框架的异常基类本身**，与上游的 `instanceof BaseError` 同一判据；不按属性名
    猜——带 `status`／`code` 属性的异常在各类库里很常见，按名字猜会把别家异常认成
    框架异常。框架未安装时导入失败，按「链上没有框架异常」处理，返回 None。

    **沿 `__cause__` 走，不沿 `__context__`**：前者是显式成因（`raise … from …`、框架
    基类构造时的 `cause` 参数），对应上游的 `getCause()`；后者是「处理一个异常时恰好又
    抛了另一个」，不是成因关系。成因链理论上可以成环，走过的节点不再走。

    **消息为空时给通用文案**：照上游 `A2AAgentExecutor.publicErrorMessage`，结构化失败的消息
    `isBlank` 时对外给 `Agent execution failed`，不退回带 `[码] ` 前缀的异常字符串形态。
    空白按 Java `isBlank` 判（`is_blank_text`）：只由不换行空格组成的消息
    在上游不算空白、原样对外。沿革见台账 NAR-0257。
    """
    try:
        from openjiuwen.core.common.exception.errors import (  # noqa: PLC0415
            BaseError as _FrameworkBaseError,
        )
    except ImportError:
        return None
    seen: set[int] = set()
    current: Optional[BaseException] = exc
    while current is not None and id(current) not in seen:
        if isinstance(current, _FrameworkBaseError):
            return _describe_framework_error(current)
        seen.add(id(current))
        current = current.__cause__
    return None


def _describe_framework_error(error: BaseException) -> _FrameworkFailure:
    """把一个框架异常基类实例折成结构化失败描述（取值规则见 `_framework_failure`）。"""
    name = getattr(getattr(error, "status", None), "name", None)
    code = name if isinstance(name, str) and name.strip() else _FRAMEWORK_FALLBACK_CODE
    raw_numeric = getattr(error, "code", None)
    numeric_code = (
        raw_numeric
        if isinstance(raw_numeric, int) and not isinstance(raw_numeric, bool)
        else None
    )
    message = getattr(error, "message", None)
    text = message if isinstance(message, str) and not is_blank_text(message) else GENERIC_FAILURE_TEXT
    return _FrameworkFailure(
        code=code,
        numeric_code=numeric_code,
        retryable=getattr(error, "recoverable", False) is True,
        message=text,
    )


def _interactive_input_type() -> Any:
    """框架的续接输入类型 `InteractiveInput`。

    **延迟导入，且全模块只此一处**：本模块不在导入期绑定框架（模块文档首段），
    而工作流与推理型两条续接各要构造一次——在两个方法里各导一次同一个名字，
    上游 CodeCheck 判重复导入（`client_tool_rail._set_tool_msg` 同一理由）。
    """
    from openjiuwen.core.session.interaction.interactive_input import (  # noqa: PLC0415
        InteractiveInput,
    )

    return InteractiveInput


def _native_error_code(exc: BaseException) -> str:
    """从框架异常提取原生错误码（权威 `:39` MUST：错误块必须保留原生错误码）。

    **只在成因链上没有框架异常基类时用**（见 `_framework_failure`）——那时没有状态枚举
    可取，退回按属性名找码。

    框架的异常类型不统一，码可能挂在几个不同属性上。逐个试，取到即用。
    **取不到返回空串而非编造**——空码位表达「框架没给码」，而编一个码会让调用方
    据此做错误分支，那比没有码更糟。
    """
    for attr in ("code", "error_code", "errno", "status_code"):
        value = getattr(exc, attr, None)
        if value not in (None, ""):
            return str(value)
    return ""


def _normalized_result(value: Any) -> Any:
    """把端侧工具结果归一成框架能吃下的形态，**分类不丢**。

    框架的续接输入按字符串处理传入值。直接把带分类的结构化结果递进去，
    分类被字符串化后无从辨认——**一次拒绝在 Agent 看来是一次成功，
    且无任何信号**（Feat-Func-009b §13 登记的缺口）。

    **复用 `ClientToolOutcome.as_tool_result()` 而不另造一套**：那是本仓对
    「非成功分类如何呈现给 Agent」的唯一定义（非成功加 `[分类]` 前缀、
    成功不加）。另造一套会让同一件事在两处各有写法，改一处漏一处。

    非结构化的值原样传——宿主传字符串时不该被加工。
    """
    normalize = getattr(value, "as_tool_result", None)
    return normalize() if callable(normalize) else value
