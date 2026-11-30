# coding: utf-8

"""委派中断与影子任务（FEAT-004 §4.2/§4.4，§8 待补 ②③；纯 domain，零框架依赖）。

**委派中断** `RemoteDelegation`：LLM 调远端工具占位 → 中断轨拦截 → 转为委派中断，携
`tool_call_id` / `agent_id` / `tool_name` / `arguments`。真正的 A2A 调用由 runtime 编排层
承接，**不**在 agent-core 工具线程内同步阻塞（§4.2，对齐 Feat-Func-026 §1.1）。

**影子任务不在本层**：它是任务存储里的一条 Task 记录（根设计 §3 裁定），
其载体是协议库的任务对象加元数据快照，不是领域对象。曾有过一个同名领域类，
产品代码零使用、连它作为成员结果字段的那个位置也从未被读写；
它持有远端任务标识与等待目标——**正是「领域对象不承载需持久化状态」要排除的那类**。
远端返回等待输入时保存
`waiting_target=REMOTE_AGENT` + `remote_task_id` + `remote_context_id`（按 `tool_call_id`），
供续轮定向、查询、取消与诊断（§4.4）。父 Task **不新增状态**——影子任务是关联事实，不是状态机。

**两套标识的桥接（关键）**：runtime 的关联身份是 `tool_call_id`（贯穿中断/远端状态/结果/
用户输入/回灌，§2.1）；而 agent-core 的回灌按 **node_id** 定位（`InteractiveInput.user_inputs`
按 node_id 逐项分发进 NodeSession）。二者不是同一个标识，故 `RemoteDelegation` 同时持有
`node_id`——runtime 内部一律用 `tool_call_id` 关联，只在回灌那一刻翻译为 node_id。
把二者混为一谈会导致回灌落错节点。

**两者分开只对工作流形态成立**：推理型与深度型的委派由执行工具前的中断轨产出，框架把中断
登记在工具调用标识下、续接时也按它交回（`InteractiveInput.user_inputs` 以工具调用标识为键），
故那条路径上 `node_id` 就取工具调用标识，二者相等（与 Java 回灌表以 `toolCallId` 为键同形）。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Optional, cast

from agent_runtime.domain.message_part import MessagePart


@dataclass(frozen=True)
class SettledSibling:
    """续轮时同批其他成员已落定的结果（从批次快照还原，供续轮回灌补齐整个批次）。

    **为什么要它**：一个成员等输入、同批其他成员已完成时，续轮只重跑等输入的那一个；
    不把其余成员的结果带回来，本地智能体只拿到半个批次，已完成成员的结果丢失。
    上游 `RemoteInvocationBatchMapper` 的 `snapshot` 为非等输入成员存 `result`，`restore` 读回，
    `resolution` 遍历全部成员组结果；上游 L2 `Feat-Func-019` 的行为承诺要求只在全部成员
    可生成结果时恢复本地智能体。

    参数 value：回灌值，即该成员落定时 `MemberOutcome.to_backfill_value` 的结果。
    """

    tool_call_id: str
    node_id: str
    value: "str | dict[str, Any]"
    #: 同批已落定同伴的远端元数据（Feat-Func-001b §2.3.2）：仅完成态非空。
    #: 完成态的归一在写入侧完成（`BatchMemberEntry.to_dict` 仅完成态才写、读侧
    #: `_member_response_metadata_of` 仅完成态才读），写入侧归一后此处直接透传——
    #: 完成态的回灌值既可是远端内容字符串，也可是结构化映射，两者都不应丢元数据。
    response_metadata: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class WaitingSibling:
    """定向续轮时同批另一个仍在等输入、本轮没被定向到的成员（从批次快照还原）。

    **为什么要它**：客户端可以只回应部分等输入的成员（上游 L2 `Feat-Func-019` §6.3：
    「只命中 B 时 C 保持 `INPUT_REQUIRED`」）。本轮只重跑被定向的成员，它们落定后，
    结算必须把这些没被定向的成员一并算进屏障：只看本轮重跑的成员，屏障会判「全部落定」，
    本地智能体就以半个批次被恢复——上游 `resolveSettledBatch` 看的是整个批次的全部成员。

    参数 prompt：该成员要求输入时远端给的提示（快照字段 `inputPrompt`）；
        旧快照没有这个字段时为空，编排层按上游缺省提示补。
    参数 tool_name：该成员的工具名（快照字段 `toolName`），父 Task 公开中断的条目据它写 `toolName`
        （上游 `RemoteInvocationBatchMapper.restore` 从快照读回、`publicInterrupt` 有才写）。
    """

    tool_call_id: str
    prompt: str = ""
    tool_name: str = ""


@dataclass(frozen=True)
class RemoteDelegation:
    """一次远端委派（中断轨拦截 ToolCall 的产物）。"""

    tool_call_id: str
    agent_id: str
    tool_name: str = ""
    arguments: dict[str, Any] = field(default_factory=dict)
    node_id: str = ""  # agent-core 回灌定位用；runtime 内部关联一律用 tool_call_id
    #: 本节点的入站层级路径（Feat-Func-004b §6.3.1.1）。**南向发出时在其后追加本次目标标识**——
    #: 不追加则下游算出的深度恒为 1，整条链路的深度收敛全部失效且不报错。
    parent_path: tuple[str, ...] = ()
    #: 续轮要续接的远端 Task 标识；首轮为空。**非空即表示本次委派是在续一个远端等待点**，
    #: 调用坐标据它携带任务标识（上游 `RemoteCall.taskId`；上游 L2 `Feat-Func-019`
    #: §5.2.1（A2A Client 状态与结果契约）：「续轮携带该成员的 `remoteTaskId`」）。
    remote_task_id: str = ""
    #: 续轮时同批其他成员已落定的结果；首轮恒空。编排层据它补齐回灌，不以半个批次恢复本地智能体
    #: （见 `SettledSibling`）。
    batch_siblings: tuple[SettledSibling, ...] = ()
    #: 续轮认领标记：认领远端等待点时生成、记进执行端口的进程内认领表（不写批次快照）；首轮为空。
    #: 还回等待点时带上它，认领表里已不是它（等待点已被另一条续接认领）就不动——对应上游
    #: `RemoteInvocationCoordinatorState.removeBatch` 的两参 `remove`，只删属于自己的那一批。
    claim_token: str = ""
    #: 定向续轮时同批仍在等输入、本轮没被定向到的成员；首轮与非定向续轮恒空。
    #: 编排层据它判屏障、并在屏障未满足时把它们与本轮再次要求输入的成员一并暴露（见 `WaitingSibling`）。
    waiting_siblings: tuple[WaitingSibling, ...] = ()
    #: 本次委派要带给远端的片段（Feat-Func-036b §4.8，R-RT-3）。**元组不是列表**——
    #: 本类冻结，列表会让调用方 `append` 一下就改掉一次已产出的委派。
    #:
    #: **它不在 `arguments` 里**：成员调用把 `arguments` 整份当元数据发出去，
    #: 附件留在那里就会让文件字节从元数据这条路上 wire，而权威规定的承载面是
    #: Part 通道。故构造载荷时把附件从参数里摘出来，落到本字段。
    parts: tuple[MessagePart, ...] = ()

    @property
    def sub_task_path(self) -> tuple[str, ...]:
        """南向要写出的层级路径：父路径 + 本次目标标识。

        存量的合成规则同此（`openJiuwen/agent-runtime/applications/a2a_service/
        orchestrator/handlers/remote_agent_handler.py` 的 `_run_one_sub_agent`：
        `path = 父路径 + [本次标识]`）。元素取**被调方**的标识——
        存量智能体族追加实体标识，本版的委派以智能体标识为目标身份，语义位置相同。
        """
        return (*self.parent_path, self.agent_id)

    @property
    def query(self) -> str:
        """取委派的查询文本——委派中断轨把发往远端的消息放在 `query` 键下（§4.2）。"""
        value = self.arguments.get("query", "")
        return value if isinstance(value, str) else str(value)


#: 成员结果的类别——屏障判定用（§4.3：稳定态 = COMPLETED 或结构化失败）
OUTCOME_COMPLETED = "completed"
OUTCOME_FAILED = "failed"
OUTCOME_PENDING_INPUT = "pending_input"
#: 被**协作式取消**的成员。**与失败分开、也与宿主级撤销分开**：
#: 存量对协作式取消发的收敛落态是 `cancelled`（`.legacy-oracle/applications/
#: a2a_service/orchestrator/handlers/remote_agent_handler.py` 的 `_drive_sub_agent`，
#: 落帧后返回结果让批次继续），与 `failed`／`timeout` 并列。
#: 宿主级撤销（`asyncio.CancelledError`）不走这条——那时整条流被拆掉，
#: 帧到不了对外，成员调用对它只抛不发。
OUTCOME_CANCELED = "cancelled"

#: 调用深度超限、整批未发起。**不是失败**——没有发起过，也就没有失败可言；
#: 它对外表现为跳过清单里的一项，不进结果集（Feat-Func-004b §4.5）。
#: 并发与队列都满的委托**不归这里**，照上游判失败（见 `CATEGORY_OVERLOADED`）。
OUTCOME_SKIPPED = "skipped"


#: 远端未给出任何终止信号时的类别。不与超时混用：超时是本地判定，流静默结束是远端行为，
#: 排查方向不同。与 `OUTCOME_*` 同处领域层：它们都是成员结果的对外取值，而归结规则在应用层，
#: 不得反向依赖适配层。沿革见台账 NAR-0658。
CATEGORY_PROTOCOL_ERROR = "REMOTE_PROTOCOL_ERROR"

#: 兜底类别：既非超时、限流、拒绝，也不是业务失败。
CATEGORY_UNAVAILABLE = "REMOTE_UNAVAILABLE"
#: 远端限流类别，逐字取上游 `RemoteInvocationBatchMapper.applyOutcome` 对调用异常的归类：
#: 异常文本含 `429`、`rate limit` 或 `too many requests` 即归此类（`isRateLimited`）。
#: 与兜底类别分开：限流是远端健康但暂时拒收，父智能体该退避重试；不可用是够不着远端。
CATEGORY_RATE_LIMITED = "REMOTE_RATE_LIMITED"
#: 超时类别。**与兜底类别分开**：存量对成员超时报的落态是 `timeout`，与 `failed` 是两个值
#: （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
#: remote_agent_handler.py` 的 `_drive_workflow_va` 对超时与对其他异常两处分别发不同的 `node_end`）。
#: 归到一个类别里，对外的收敛边界就只剩一种失败，按存量词表分流的集成方分不出这两种。
CATEGORY_TIMEOUT = "REMOTE_TIMEOUT"
#: 远端以失败终态结束的类别，照上游 `A2ARemoteAgentClient.resultCategory` 对 FAILED 的取值。
#: 远端自报的错误码不进类别位：否则远端自报的 `REMOTE_TIMEOUT` 与本地调用超时撞成同一个值。
CATEGORY_REMOTE_BUSINESS_FAILURE = "REMOTE_BUSINESS_FAILURE"
#: 远端以非完成终态结束、既无状态消息文本也无产物文本时的失败文案，逐字取上游
#: `RemoteInvocationBatchMapper.applyOutcome`。推送回调路径与流式路径共用这一份。
REMOTE_TASK_DID_NOT_COMPLETE = "Remote task did not complete"

#: 上游 `TaskState` 的具名取值（去掉 `TASK_STATE_` 前缀、小写）。不在此列的写法上游解析成
#: `UNRECOGNIZED`：推送回调的成员状态按「结果可携带的非终态」判（`_member_state_of_callback`），
#: 结果类别是 `REMOTE_UNRECOGNIZED`（`remote_result_category`）。两处共用这一份、含 `unspecified`，
#: 未指定状态才会照上游判失败。沿革见台账 NAR-0659。
REMOTE_TASK_STATE_NAMES = frozenset({
    "unspecified", "submitted", "working", "completed", "failed", "canceled",
    "input_required", "rejected", "auth_required",
})


def normalized_remote_state(remote_state: object) -> str:
    """远端状态的写法归一：去掉 `TASK_STATE_` 前缀、小写、连字符改下划线，`cancelled` 按 `canceled` 认。

    兼容 `TASK_STATE_COMPLETED`、`completed`、`input-required` 几种形态；没有状态时为空串（上游状态为空）。
    """
    text = str(remote_state or "").strip().lower().replace("-", "_")
    if text.startswith("task_state_"):
        text = text[len("task_state_"):]
    return "canceled" if text == "cancelled" else text


def remote_result_category(remote_state: object) -> str:
    """远端非完成、非等输入的终态 → 本地结果类别，照上游 `RemoteInvocationBatchMapper.resultCategory`。

    没有状态为 `REMOTE_PROTOCOL_ERROR`；失败为 `REMOTE_BUSINESS_FAILURE`；其余为 `REMOTE_` 加状态名
    （如 `REMOTE_CANCELED`、`REMOTE_REJECTED`），认不出的为 `REMOTE_UNRECOGNIZED`。推送回调与流式
    两条路径共用（待修清单 N63）。沿革见台账 NAR-0660。
    """
    text = normalized_remote_state(remote_state)
    if not text:
        return CATEGORY_PROTOCOL_ERROR
    if text == "failed":
        return CATEGORY_REMOTE_BUSINESS_FAILURE
    return f"REMOTE_{text.upper()}" if text in REMOTE_TASK_STATE_NAMES else "REMOTE_UNRECOGNIZED"


#: 被本地协作式取消的成员回灌时的类别，是本地起因，不与远端取消终态 `REMOTE_CANCELED` 同值
#: （待修清单 N54），本地智能体才分得清是自己取消了委派还是远端取消了任务。取值照上游唯一一处
#: 由本地起因把成员落定为取消的地方：`RemoteInvocationDispatcher` 在宿主停机时对排队与未启动的成员
#: `fail(FAILED, "REMOTE_CANCELLED", "Hosted agent is stopping")`。本仓的协作式取消同时覆盖宿主
#: 关停排水（`bootstrap/lifespan.py` 的 `cancel_all`）与用户取消；上游用户取消不落定成员，本仓的
#: 取消态来自存量，回灌时照上游 `toolResult` 对一切非完成成员的形态结构化。沿革见台账 NAR-0661。
CATEGORY_CANCELED = "REMOTE_CANCELLED"
#: 远端自报失败描述的键名，逐字取上游 `RemoteInvocationBatchMapper.toolResult` 写进工具结果的
#: `remoteError`（批次快照成员的 `result` 就是这份工具结果，故快照里同名）。
#: 远端客户端映射失败终态时，编码后的描述也放在错误帧数据的这个键下，归结规则从那里读回。
REMOTE_ERROR_FIELD = "remoteError"
#: 远端完成态读出的元数据在**完成帧 `data` 与批次快照成员条目**里的键（Feat-Func-001b §2.3.1）。
#: 帧侧由远端客户端填、成员调用件取走并在转发前剥离；快照侧与 `result` 同命运（仅完成态且非空才写）。
REMOTE_RESPONSE_METADATA_FIELD = "responseMetadata"
#: 失败描述编码的 schema 版本，逐字取上游 `A2aErrorMetadata` 的 `SCHEMA_VERSION`。
#: **是字符串不是数字**。本常量是唯一来源：`adapters/a2a_wire.py` 的 `ERROR_SCHEMA_VERSION`
#: 从这里取值——入站写失败终态与回填面写 `remoteError` 用的是同一个编码，版本号不得各写一份。
FAILURE_SCHEMA_VERSION = "1"

#: Java `int` 的取值范围。上游数字码是 `Integer`，解码按 `Number.intValue()` 收窄。
_JAVA_INT_MIN = -(2**31)
_JAVA_INT_MAX = 2**31 - 1


def _java_int_value(number: "int | float") -> int:
    """照 Java `Number.intValue()` 把数值收窄成 `int`。**不抛**。

    整数按 `Long.intValue()` 取低 32 位；浮点按 Java 的双精度转整数规则：
    向零截断、NaN 得 0、越界饱和到两端。线上元数据是 protobuf `Struct`，数字只有双精度，
    上游读 JSON 得到的是整数——同一个线上值 `504` 在这里是 `504.0`，截断后与上游一致。
    """
    if isinstance(number, int):
        return ((number - _JAVA_INT_MIN) % 2**32) + _JAVA_INT_MIN
    if number != number:  # NaN
        return 0
    if number >= _JAVA_INT_MAX:
        return _JAVA_INT_MAX
    if number <= _JAVA_INT_MIN:
        return _JAVA_INT_MIN
    return int(number)


def _java_string_value(value: object) -> str:
    """照上游 `map.get("code") == null ? "" : String.valueOf(...)` 把错误码读成文本。

    布尔按 Java 的小写写法；整数值的浮点还原成整数文本——protobuf `Struct` 只有双精度，
    线上的整数 `7` 读回来是 `7.0`，上游从 JSON 读到的是整数 `7`，`String.valueOf` 得 `"7"`。
    """
    if value is None:
        return ""
    if isinstance(value, bool):
        return str(value).lower()
    if isinstance(value, float) and value.is_integer():
        return str(int(value))
    return str(value)


@dataclass(frozen=True)
class RemoteFailureDescriptor:
    """远端**自报**的失败描述，对应上游 `AgentFailureDescriptor(code, numericCode, isRetryable)`。

    ## 它与成员结果的类别是两件事

    成员结果的 `error_code` 是**本地**对这次调用的归类（上游 `resultCategory`）：远端以失败终态
    结束时恒为 `REMOTE_BUSINESS_FAILURE`，本地调用超时是 `REMOTE_TIMEOUT`。本对象是**远端**
    在失败终态的状态消息元数据 `openjiuwen.error` 里说的它自己为什么失败，例如
    `REMOTE_TIMEOUT`（它的下游超时了）。两者并存、不合并：合并之后本地超时与远端自报超时
    成了同一个值，本地会把一次已经结束的远端失败当成自己等超时，落盘成超时态。

    上游的承载路径：`A2ARemoteAgentClient.remoteFailure` 解码 → `RemoteCallOutcome.remoteFailure`
    → `RemoteInvocationBatchMapper.applyOutcome` 存进成员 → `toolResult` 以
    `A2aErrorMetadata.encode` 编码后写进工具结果的 `remoteError`。本对象走同一条路：
    远端客户端解码 → 归结规则放进 `MemberOutcome.remote_failure` → `to_backfill_value` 编码。

    参数 code：稳定的符号错误码，**不得为空白**（上游记录的构造器同样拒绝空白码）。
    参数 numeric_code：可选的数字码；`None` 表示远端没给，编码时整个键不写。
    参数 retryable：远端是否标记可重试。
    """

    code: str
    numeric_code: Optional[int] = None
    retryable: bool = False

    def __post_init__(self) -> None:
        """照上游构造器：`code == null || code.isBlank()` 即拒绝。"""
        if not isinstance(self.code, str) or not self.code.strip():
            raise ValueError("code must not be blank")

    def encode(self) -> dict[str, Any]:
        """编码成上游 `A2aErrorMetadata.encode` 的形态，**键序与取舍逐项照它**。

        `schemaVersion`（字符串 `"1"`）、`code`、`numericCode`（**只在非空时写**）、`retryable`（恒写）。
        """
        value: dict[str, Any] = {"schemaVersion": FAILURE_SCHEMA_VERSION, "code": self.code}
        if self.numeric_code is not None:
            value["numericCode"] = self.numeric_code
        value["retryable"] = self.retryable
        return value

    @classmethod
    def decode(cls, value: object) -> Optional["RemoteFailureDescriptor"]:
        """照上游 `A2aErrorMetadata.decodeValue` 解码；**没有稳定错误码时返回 `None`，不抛**。

        逐项规则：

        - 不是映射 → `None`（旧版对端、或该键被写成别的形态）；
        - `code` 缺失或为空值读成空串，其余按 `String.valueOf` 读成文本；**全空白即 `None`**——
          「码为空」与「没有这个键」同一档；
        - `numericCode` 只认数值（**布尔不算**：Java 的 `Boolean` 不是 `Number`，而 Python 的
          `bool` 是 `int` 的子类，不单独排除就会把 `true` 读成数字码 1），按 `intValue()` 收窄；
          其余形态当没有数字码；
        - `retryable` 只认布尔真值；字符串 `"true"`、数字 1 都不算。
        """
        if not isinstance(value, dict):
            return None
        code = _java_string_value(value.get("code"))
        if not code.strip():
            return None
        raw_numeric = value.get("numericCode")
        numeric_code = (
            _java_int_value(raw_numeric)
            if isinstance(raw_numeric, (int, float)) and not isinstance(raw_numeric, bool)
            else None
        )
        return cls(code=code, numeric_code=numeric_code, retryable=value.get("retryable") is True)


#: 过载类别：委托**没有被发起**，因为本地的远端调用配额与等待队列都用完了。
#: 取值照上游 `RemoteInvocationDispatcher` 与 `RemoteInvocationBatchMapper` 的同名结果类别，
#: 上游 L2 `Feat-Func-019` 的稳定结果类别清单与错误处理表（「并发队列已满」「排队超时」两行）
#: 同样列它。
#:
#: **两种情形共用这一个类别，靠文案区分**（下面两条文案逐字取上游）：
#: 队列已满时当场判定，排队等待超时时从队列摘出后判定。两者都不发起远端调用，
#: 成员状态都是失败，不是超时——超时类别 `CATEGORY_TIMEOUT` 指远端调用本身太慢，
#: 而这里远端从没收到请求。
#:
#: 上游还有第三处产生点：远端客户端的有界执行器拒绝提交（`RejectedExecutionException`），
#: 在 `RemoteInvocationBatchMapper` 的 `applyOutcome` 归为本类别。本仓的远端调用是协程，
#: 调用路径上没有会拒绝提交的执行器，那一处在这里没有对应的异常来源。
CATEGORY_OVERLOADED = "REMOTE_OVERLOADED"
#: 队列已满的失败文案，逐字取上游 `RemoteInvocationDispatcher` 的 `submit`。
OVERLOADED_QUEUE_FULL_MESSAGE = "Remote invocation queue is full"
#: 排队等待超时的失败文案，逐字取上游 `RemoteInvocationDispatcher` 的 `failExpired`。
OVERLOADED_QUEUE_TIMEOUT_MESSAGE = "Remote invocation queue wait timed out"
#: 本地配置错误类别：**与远端故障可分辨**（`CL-73a637c85d35`）。
#:
#: 用于「本次委派没有配置 `agentName`」这一类——权威末句禁止用 tool name
#: 回退填补 `source.agentId`，故配置缺失时不生成 delegation、不注入 outbound、
#: 不向父流投射。
#:
#: **不能归进 `CATEGORY_UNAVAILABLE`**：那是远端不可用，运维会去查远端；
#: 而这里远端好好的，坏的是本地配置。两者归一类时，排查方向从第一步就错了。
CATEGORY_LOCAL_CONFIG_ERROR = "LOCAL_CONFIG_ERROR"
#: 跳过原因：并发与队列都满。**存量**对超限项用的就是这个值。
#:
#: **本体已不再产出它**：并发与队列都满的委托照上游判失败、类别 `CATEGORY_OVERLOADED`
#: （见该常量）。按「本体跟权威、兼容差异进补丁」的裁定，存量的截断形态不再决定本体行为；
#: 该值只作存量词表留存，供存量级联结构的投射件（`adapters/outbound/remote/result_projection.py`
#: 的 `split_cascade`，尚未接入回灌路径）与差分判据对照。与存量的差异写在
#: `upgrade/UPGRADE-GUIDE.md` 的「远端委派超限：与 v0.1.1 的差异」。
SKIP_REASON_CONCURRENCY = "concurrency_limit"
#: 跳过原因：调用深度超限。
SKIP_REASON_MAX_DEPTH = "max_call_depth"

#: 跳过原因的可读文案，用于回灌给父智能体的交代。
#:
#: **原因值本身不改**——它是存量跳过清单里 `reason` 键的取值，属对外形态
#: （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/remote_agent_handler.py` 的 `_handle_multi_delegate`
#: 与 `_handle_delegate`）。此处只是给它配一句父智能体读得懂的话，不动原值。
_SKIP_REASON_TEXT = {
    SKIP_REASON_CONCURRENCY: "并发与队列预算已满，本次委派未发起",
    SKIP_REASON_MAX_DEPTH: "调用深度已达上限，本次委派未发起",
}


@dataclass(frozen=True)
class MemberOutcome:
    """批次成员的结果（按 tool_call_id 归档，并发完成任意顺序）。"""

    tool_call_id: str
    outcome: str
    content: str = ""
    error_code: str = ""
    #: 跳过原因。仅 `skipped` 态携带，其余态恒空串。
    skip_reason: str = ""
    #: 本成员的耗时（毫秒）。**未发起过的恒 0**——0 表达「没跑过，所以没耗时」
    #: （Feat-Func-004b §8.2.1，取存量对未执行项的表示）。
    elapsed_ms: int = 0
    #: 远端自报的失败描述（上游成员的 `remoteFailure`）。只在远端以失败终态结束、
    #: 且状态消息元数据带了稳定错误码时才有；本地判定的失败（超时、不可达、协议错误）恒为 `None`。
    #: **与 `error_code` 不是同一件事**，见 `RemoteFailureDescriptor` 与 `to_backfill_value`。
    remote_failure: Optional[RemoteFailureDescriptor] = None
    #: 完成成员的远端元数据（Feat-Func-001b §2.3.2）：仅完成态非空，其余态构造时归一为空；
    #: 不进回灌值 `to_backfill_value`——远端自报的元数据不自动变成本成员的结果内容。
    response_metadata: dict[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        # **非完成态归一为空**（对应上游 `Member.fail` 清空元数据）：任何构造路径显式
        # 传值也不会让非完成 outcome 带着元数据走——它与回灌值不是同一件事。
        if self.outcome != OUTCOME_COMPLETED:
            object.__setattr__(self, "response_metadata", {})

    @property
    def is_settled(self) -> bool:
        """是否达稳定态——`pending_input` 不满足屏障（父 Task 挂起等客户端输入，§4.3）。

        **跳过态算稳定**：它已有终局交代（不会再发起），屏障不必等它。
        不算稳定会让一个从未发起的成员把整个批次挂住。
        """
        return self.outcome in (
            OUTCOME_COMPLETED, OUTCOME_FAILED, OUTCOME_SKIPPED, OUTCOME_CANCELED
        )

    @property
    def is_skipped(self) -> bool:
        """是否为超限未发起项——对外进跳过清单，不进结果集。"""
        return self.outcome == OUTCOME_SKIPPED

    def to_backfill_value(self, remote_agent_id: str = "") -> "str | dict[str, Any]":
        """回灌给 agent-core 的值。

        返回类型写成两支的联合、不用 `Any`：成功项回远端内容本身（字符串），非成功项回结构化结果
        （映射），父 Agent 首先要分辨的就是这两支。失败作为工具结果回灌而非抛出，由 Agent 判断如何
        应对，父 Task 不因单成员失败自动失败（§4.5 失败二分）。

        非成功项（含协作式取消）回结构化结果：权威 `CL-1a1ec6f08169` 是 MUST，
        「同批次中部分下游调用失败、拒绝或超时时，runtime 必须保留成功项和失败项，
        并把它们作为对应 `toolCallId` 的**结构化结果**回填」；一句人类可读的话只能靠字符串匹配，
        续接时也会被当成正常答复。形状照上游 `RemoteInvocationBatchMapper.toolResult`
        的 `{ok:false, code, message, remoteAgentId}`，
        完成成员原样返回远端结果（`return self.content`）；取消态类别为
        `CATEGORY_CANCELED`（本地起因的 `REMOTE_CANCELLED`），`message` 保留成员调用给的原因文本。

        `remoteAgentId` 由调用方传入：本值对象不持有智能体标识，三个回灌取值点（批次结算的
        `build_backfill`、成员落定写快照、推送回调认领写快照）都拿得到委托或快照条目；给不出时照上游
        写空值（上游取 `member.agentName`）。

        `code` 与 `remoteError.code` 不合并：

        - `code` 是本地对这次委派怎么结束的归类，取值照上游 `resultCategory`：远端失败终态恒为
          `REMOTE_BUSINESS_FAILURE`，本地超时 `REMOTE_TIMEOUT`，够不着远端 `REMOTE_UNAVAILABLE`，
          远端送来的东西不合契约 `REMOTE_PROTOCOL_ERROR`；父智能体按它决定重试、降级还是放弃。
        - `remoteError` 是远端自报的失败原因，来自远端失败终态状态消息元数据的 `openjiuwen.error`，
          按上游 `A2aErrorMetadata.encode` 重新编码为
          `{"schemaVersion": "1", "code": ..., "numericCode": ..., "retryable": ...}`（`numericCode`
          远端没给时不写）；只有远端给了稳定错误码时才有这个键，本地判定的失败一律没有。

        于是远端自报 `REMOTE_TIMEOUT` 回灌为 `code=REMOTE_BUSINESS_FAILURE` 加
        `remoteError.code=REMOTE_TIMEOUT`，与本地超时可分辨；上游 `toolResult` 同形。框架侧
        `update(node_id: str, value: Any)` 接受任意值，无阻碍。沿革见台账 NAR-0662。
        """
        if self.outcome in (OUTCOME_FAILED, OUTCOME_CANCELED):
            default_code = CATEGORY_CANCELED if self.outcome == OUTCOME_CANCELED else "REMOTE_FAILED"
            failed: dict[str, Any] = {
                "ok": False,
                "code": self.error_code or default_code,
                "message": self.content or "Remote invocation failed",
                REMOTE_AGENT_ID_FIELD: remote_agent_id or None,
            }
            if self.remote_failure is not None:
                failed[REMOTE_ERROR_FIELD] = self.remote_failure.encode()
            return failed
        if self.outcome == OUTCOME_SKIPPED:
            # **不能回空串**。空串与「远端确实回了空」在父智能体看来一模一样，
            # 而这两件事的应对完全不同——一个该重试或降级，一个该照结果继续。
            #
            # 权威 `Technical-AF/docs/develop/02-features/`CL-c243bd034a8f``
            #「并发预算不足时，runtime 可以排队部分调用，但不得丢弃委托或**静默改写结果**」；
            # 同文的 `CL-1a1ec6f08169`（MUST）要求部分成员失败、拒绝或超时时，把成功项与失败项
            # 作为对应关联键的**结构化结果**回填。回一个空串两条都不满足。
            #
            # **今天只剩调用深度超限一种来源**：并发与队列都满的委托已照上游判失败、
            # 类别 `CATEGORY_OVERLOADED`（上游 `RemoteInvocationDispatcher` 的 `submit` 与
            # `failExpired`），走上面的失败分支，不再走到这里。调用深度收敛是存量有、
            # 上游没有的能力，它的跳过态保留存量语义（`applications/a2a_service/orchestrator/
            # handlers/remote_agent_handler.py` 的 `skipped_entities` 带 `reason`）。
            #
            # **跳过态同样结构化**，且 `code` 保留跳过原因而非并入失败码——
            # 父智能体据它分辨「没发起」的原因。
            reason = _SKIP_REASON_TEXT.get(self.skip_reason, self.skip_reason)
            return {
                "ok": False,
                "code": self.skip_reason or "REMOTE_SKIPPED",
                "message": reason or "远端调用未发起",
                REMOTE_AGENT_ID_FIELD: remote_agent_id or None,
            }
        return self.content


#: 非完成成员回灌值里的远端智能体标识，逐字取上游 `RemoteInvocationBatchMapper.toolResult`。
REMOTE_AGENT_ID_FIELD = "remoteAgentId"

#: 批次快照里成员条目的五个字段名。**字段名对齐上游的快照结构**，
#: 故用驼峰而非本仓其余处的下划线——它们是落盘形态的一部分，改名即改存储形态。
MEMBER_TOOL_CALL_ID_FIELD = "toolCallId"
MEMBER_REMOTE_TASK_ID_FIELD = "remoteTaskId"
MEMBER_SETTLED_FIELD = "settled"
MEMBER_CALLBACK_FIELD = "callback"

#: 续轮定位远端等待点所需的成员字段名，取上游快照同名键
#: （上游 `RemoteInvocationBatchMapper` 的 `snapshot`：`agentName`、`toolName`、`state`）。
#: `nodeId` 是本仓独有：回灌按它把结果交回挂起的那个工具（`RemoteBatchSettlement.build_backfill`）。
MEMBER_AGENT_NAME_FIELD = "agentName"
MEMBER_TOOL_NAME_FIELD = "toolName"
MEMBER_NODE_ID_FIELD = "nodeId"
MEMBER_STATE_FIELD = "state"
#: 成员委派带给远端的片段，取上游快照同名键（上游 `RemoteInvocationBatchMapper.snapshot` 在片段非空时写
#: `parts`，`restore` 读回，续轮 `new RemoteCall(..., member.parts)` 带回）。值是片段的载荷字典列表，
#: 形态由出站编解码件定（`adapters/outbound/delegation_codec.py` 的 `part_to_payload`），本层不解释。
MEMBER_PARTS_FIELD = "parts"
#: 非等输入成员的回灌值，取上游快照同名键（上游 `RemoteInvocationBatchMapper` 的 `snapshot`
#: 为非 `INPUT_REQUIRED` 成员存 `result`）。续轮据它补齐同批已落定成员的结果。
MEMBER_RESULT_FIELD = "result"
#: 首轮批次的轮次标识。**本仓独有**：上游一个影子快照只承载一个批次，本仓影子按父任务与智能体
#: 跨轮复用、成员条目逐轮累积，续轮要靠它分出「与等输入成员同一批」的那些条目。
MEMBER_ROUND_ID_FIELD = "roundId"
#: 要求输入的成员的提示文本，取上游快照同名键（上游 `RemoteInvocationBatchMapper` 的 `snapshot`
#: 写 `inputPrompt`、`publicInterrupt` 读它）。定向续轮只回应了部分成员时，
#: 其余仍在等输入的成员要据它再次暴露给客户端。
MEMBER_INPUT_PROMPT_FIELD = "inputPrompt"
#: 快照里没有提示文本时的缺省提示，逐字取上游 `RemoteInvocationBatchMapper` 的 `publicInterrupt`。
DEFAULT_INPUT_PROMPT = "Remote agent requires input"
#: 多个远端成员同时等输入时父 Task 中断值的 `message`（上游 `RemoteInvocationBatchMapper.publicInterrupt` 原文）。
MULTIPLE_REMOTE_INPUT_PROMPT = "Multiple remote agents require input"

#: 成员状态的六个取值，逐字对齐上游 `MemberState` 枚举名（上游 L2 `Feat-Func-019` 的 Member 字段 `state`）。
#:
#: **它参与续轮路由，不只做诊断**：上游 `RemoteInvocationBatchCoordinator` 的 `resumeWaitingBatch`
#: 按它挑出等输入的成员，本仓 `RemoteBatchRunner.waiting_member` 同样按它判三态。
#: 它仍不是结算枚举——结算看 `MemberOutcome.outcome`，两套不得混用。
#: 成员条目的**调度状态**字段名与三个时间戳字段名（Feat-Func-019 §5.2 的 Member 字段
#: `state`／`queuedAt`／`startedAt`／`completedAt`，驼峰对齐上游同结构）。
#:
#: **与 `MemberOutcome.outcome` 是两套独立枚举，绝不可合并**：`outcome`
#: （`completed`/`failed`/`pending_input`/`cancelled`/`skipped`）服务结算判定，
#: 经 `to_backfill_value` 可能回灌给上游智能体；这里的 `state` 只进 shadow 快照做
#: 运维诊断（"某个成员卡在哪一步、卡了多久"），**不参与结算判定、不上任何对外
#: wire**——Java 参考实现原文明写"两类状态不得混为一套 wire 枚举"，此处同守。
MEMBER_QUEUED_AT_FIELD = "queuedAt"
MEMBER_STARTED_AT_FIELD = "startedAt"
MEMBER_COMPLETED_AT_FIELD = "completedAt"

MEMBER_STATE_QUEUED = "QUEUED"
MEMBER_STATE_RUNNING = "RUNNING"
MEMBER_STATE_COMPLETED = "COMPLETED"
MEMBER_STATE_INPUT_REQUIRED = "INPUT_REQUIRED"
MEMBER_STATE_FAILED = "FAILED"
MEMBER_STATE_TIMED_OUT = "TIMED_OUT"


#: 续轮拒绝码。**这两个取上游 L2 `Feat-Func-019` §10（错误处理）表的原码**：
#: 「多 pending 时输入缺少 toolCallId」行、「同一父 Task 存在活动批次」行。
REMOTE_TOOL_INPUT_TARGET_REQUIRED = "REMOTE_TOOL_INPUT_TARGET_REQUIRED"
REMOTE_BATCH_ALREADY_ACTIVE = "REMOTE_BATCH_ALREADY_ACTIVE"
#: 定向续轮的三个拒绝码，同取上游 L2 `Feat-Func-019` §10 表的原码与上游实现的原码
#: （`A2AProtocolAdapter` 的 `extractText` 抛 `TARGET_MIXED`；`RemoteInvocationBatchCoordinator`
#: 的 `resumeWaitingBatch` 抛另外两个，正文为「码: 委托关联键」）：
#: 同一条消息里定向与未定向的文本片段混用；定向的成员不在批次里；定向的成员不在等输入。
REMOTE_TOOL_INPUT_TARGET_MIXED = "REMOTE_TOOL_INPUT_TARGET_MIXED"
REMOTE_TOOL_INPUT_TARGET_UNKNOWN = "REMOTE_TOOL_INPUT_TARGET_UNKNOWN"
REMOTE_TOOL_INPUT_STATE_CONFLICT = "REMOTE_TOOL_INPUT_STATE_CONFLICT"
#: 本轮带定向输入，却没有可续的远端批次（见 `RemoteBatchExecutor.waiting_member` 的判定表）。取上游实现
#: `RemoteInvocationBatchCoordinator.resume` 的原码（`IllegalArgumentException("REMOTE_BATCH_PARENT_MISMATCH")`，
#: 正文就是码本身）；上游 L2 `Feat-Func-019` §10（错误处理）表列此码，同文件 §11.2（唯一 shadow 结构）写明
#: 「请求已携带定向输入却找不到对应父 Task shadow 时，当前实现返回 `REMOTE_BATCH_PARENT_MISMATCH`，
#: 避免把跨 Task 或陈旧输入当成新一轮普通请求」。
REMOTE_BATCH_PARENT_MISMATCH = "REMOTE_BATCH_PARENT_MISMATCH"
#: 快照里等输入的成员条目不足以续发。权威文档没有定这个码，取上游实现
#: `RemoteInvocationBatchMapper` 的 `restore` 对非法成员条目抛出的原码。
REMOTE_BATCH_MEMBER_INVALID = "REMOTE_BATCH_MEMBER_INVALID"
#: 续接时读批次快照失败。**权威文档与上游实现都没有这个码，是本仓自定的**：
#: 上游读影子任务时存储异常直接上抛、不归码；本仓编排层要把它投成可区分的错误帧
#: （`CL-2a45c69a3c42`：恢复上下文不可用必须映射为可区分的标准 Task/error 表面），故需要一个码。
REMOTE_BATCH_SHADOW_UNAVAILABLE = "REMOTE_BATCH_SHADOW_UNAVAILABLE"


@dataclass(frozen=True)
class RemoteContinuationRejected:
    """续接指向远端等待点、但不能续发时的拒绝结论（`RemoteBatchRunner.waiting_member` 三态之一）。

    **它不是异常**：拒绝是一种正常的判定结果，编排层据它产出错误帧、不调本地智能体。
    做成异常会让它与存储故障混进同一条捕获路径。
    """

    code: str
    message: str

    @property
    def text(self) -> str:
        """对外正文，码在前。

        标准 A2A 出口只把正文放上 wire、码只进日志（`result_to_status_event`），
        码不写进正文，客户端就分不出是哪一种拒绝。上游抛出的异常正文同样以码开头。
        """
        return f"{self.code}: {self.message}" if self.message else self.code


@dataclass(frozen=True)
class BatchMemberEntry:
    """批次快照里的一条成员条目。

    类型化取代裸 dict 加 `.get()`：字段名写错在静态检查期即现形，不再以「认领恒假」「回调丢失」
    这类不产生错误信号的方式失效。放领域层：`pyproject.toml` 的 mypy overrides 只对
    `agent_runtime.domain.*` 与 `agent_runtime.ports.*` 开 `disallow_untyped_defs`。

    不改变落盘形态：`to_dict` 产出的键与顺序与既有落盘形态逐字一致，`from_dict` 容忍任何缺字段与
    错类型（旧数据、别的写入方的条目都要读得回来）。调度状态
    `state`／`queued_at`／`started_at`／`completed_at`（Feat-Func-019b）纯为运维诊断，默认空串，
    `to_dict` 只在非空时才写，旧快照不凭空长出这些键。沿革见台账 NAR-0663。
    """

    tool_call_id: str
    remote_task_id: str = ""
    settled: bool = False
    #: 已落定成员的回调摘要。`None` 表示「没有」，与「有一个空载荷」不同——
    #: 后者在落盘形态里是 `callback: null`，读回时仍要能分辨。
    #:
    #: **标 `object` 不标 `Any`**：写侧产出的是摘要字典
    #: （`adapters/outbound/remote/batch_runner.py` 的 `_payload_digest`），
    #: 但读侧要容纳落盘里的任意形态（旧版本、别的写入方）。`object` 表达
    #: 「不由本层解释」的同时仍禁止随意调用它的方法，`Any` 会把那道检查也抹掉。
    callback: object = None
    has_callback: bool = False
    #: 续轮定位所需的成员身份与等待态。**默认全空串**：旧快照与回调登记产出的条目没有它们。
    agent_id: str = ""
    tool_name: str = ""
    node_id: str = ""
    #: `MEMBER_STATE_*` 之一；空串表示没有写入过状态，按「不在等输入」处理。
    state: str = ""
    #: 首轮批次的轮次标识（见 `MEMBER_ROUND_ID_FIELD`）；空串表示旧快照或未经批次写入的条目。
    round_id: str = ""
    #: 已落定成员的回灌值；等输入的成员没有。`has_result` 与 `callback` 同一分辨纪律：
    #: 落盘里 `result: null` 与「没有 result 键」是两回事。
    result: object = None
    has_result: bool = False
    #: 进入 QUEUED 时的 ISO-8601 UTC 时间戳。批次刚确定受理成员、发起并发调度前
    #: 一次性写入（`RemoteBatchExecutor._seed_queued_members`）。
    queued_at: str = ""
    #: 拿到远端任务标识、进入 RUNNING 时的 ISO-8601 UTC 时间戳。
    #: **与 `MemberOutcome.elapsed_ms` 的 `time.monotonic()` 计时来源不同**——
    #: 这里是墙上时钟，只为诊断展示；`elapsed_ms` 的计时逻辑不受影响、不复用这个值。
    started_at: str = ""
    #: 落定（COMPLETED/FAILED/INPUT_REQUIRED/TIMED_OUT 任一）时的 ISO-8601 UTC 时间戳。
    completed_at: str = ""
    #: 要求输入时远端给的提示（见 `MEMBER_INPUT_PROMPT_FIELD`）；不在等输入或旧快照为空串。
    input_prompt: str = ""
    #: 成员委派带给远端的片段载荷（见 `MEMBER_PARTS_FIELD`）；没有片段或旧快照为空元组。
    #: **元组不是列表**：本类冻结，列表会让调用方就地改掉一条已读出的条目。
    parts: tuple[dict[str, object], ...] = ()
    #: 完成成员的远端元数据（Feat-Func-001b §2.3.2）：随快照持久化，与 `result` 同命运——
    #: 落盘键 `responseMetadata`，仅完成态且非空才写；还原时仅完成态且为映射才读。
    response_metadata: dict[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        # **非完成态归一为空**：使任何路径都构造不出「非完成态却带元数据」的条目
        # （对应上游 `Member.fail` 清空元数据）；`from_dict` 仅完成态读，这里是最后兜底。
        if self.state != MEMBER_STATE_COMPLETED:
            object.__setattr__(self, "response_metadata", {})

    @classmethod
    def from_dict(cls, raw: object) -> Optional["BatchMemberEntry"]:
        """从落盘的条目还原；形状不符返回 `None`。

        **不抛**：快照里可能混有别的写入方留下的东西，或旧版本的形态。
        一条读不懂的条目应当被跳过，而不是让整次认领失败。
        """
        if not isinstance(raw, dict):
            return None
        tool_call_id = raw.get(MEMBER_TOOL_CALL_ID_FIELD)
        if not isinstance(tool_call_id, str) or not tool_call_id:
            return None
        remote_task_id = raw.get(MEMBER_REMOTE_TASK_ID_FIELD)
        return cls(
            tool_call_id=tool_call_id,
            remote_task_id=str(remote_task_id) if remote_task_id is not None else "",
            settled=bool(raw.get(MEMBER_SETTLED_FIELD)),
            callback=raw.get(MEMBER_CALLBACK_FIELD),
            has_callback=MEMBER_CALLBACK_FIELD in raw,
            agent_id=str(raw.get(MEMBER_AGENT_NAME_FIELD) or ""),
            tool_name=str(raw.get(MEMBER_TOOL_NAME_FIELD) or ""),
            node_id=str(raw.get(MEMBER_NODE_ID_FIELD) or ""),
            state=str(raw.get(MEMBER_STATE_FIELD) or ""),
            round_id=str(raw.get(MEMBER_ROUND_ID_FIELD) or ""),
            result=raw.get(MEMBER_RESULT_FIELD),
            has_result=MEMBER_RESULT_FIELD in raw,
            # 四个诊断字段缺失是常态（旧快照、本次改动之前写入的条目）——
            # 缺失读回空串，不抛、不当成异常形态（与 `remote_task_id` 的容错同法）。
            queued_at=str(raw.get(MEMBER_QUEUED_AT_FIELD) or ""),
            started_at=str(raw.get(MEMBER_STARTED_AT_FIELD) or ""),
            completed_at=str(raw.get(MEMBER_COMPLETED_AT_FIELD) or ""),
            input_prompt=str(raw.get(MEMBER_INPUT_PROMPT_FIELD) or ""),
            parts=_normalized_parts(raw.get(MEMBER_PARTS_FIELD)),
            # 成员元数据同一纪律：仅完成态且为映射才读（Feat-Func-001b §2.3.2）。
            response_metadata=_member_response_metadata_of(raw),
        )

    def to_dict(self) -> dict[str, object]:
        """产出落盘形态。**键与顺序与既有落盘形态逐字一致。**

        `callback` 只在原本就有时才写，否则没有回调的成员会凭空多一个 `callback: null`。
        沿革见台账 NAR-0664。
        """
        out: dict[str, object] = {
            MEMBER_TOOL_CALL_ID_FIELD: self.tool_call_id,
            MEMBER_REMOTE_TASK_ID_FIELD: self.remote_task_id,
            MEMBER_SETTLED_FIELD: self.settled,
        }
        if self.has_callback:
            out[MEMBER_CALLBACK_FIELD] = self.callback
        # 续轮字段同一条纪律：只在有值时写，未经续轮写入点触及的条目不凭空长出这些键。
        for field_name, value in (
            (MEMBER_AGENT_NAME_FIELD, self.agent_id),
            (MEMBER_TOOL_NAME_FIELD, self.tool_name),
            (MEMBER_NODE_ID_FIELD, self.node_id),
            (MEMBER_STATE_FIELD, self.state),
            (MEMBER_ROUND_ID_FIELD, self.round_id),
        ):
            if value:
                out[field_name] = value
        if self.has_result:
            out[MEMBER_RESULT_FIELD] = self.result
        # 四个诊断字段**只在非空时才写**——与 `callback` 同一条落盘形态纪律：
        # 未经新写入点触及的条目（旧快照、或本次改动之前的产出）不应凭空长出这些键。
        # 空串是唯一的"未设置"哨兵，这四个字段没有"显式设为空"的合法业务含义，
        # 故不需要像 `callback`/`has_callback` 那样另立一个存在标志。
        if self.queued_at:
            out[MEMBER_QUEUED_AT_FIELD] = self.queued_at
        if self.started_at:
            out[MEMBER_STARTED_AT_FIELD] = self.started_at
        if self.completed_at:
            out[MEMBER_COMPLETED_AT_FIELD] = self.completed_at
        # 提示同一条纪律：只在有值时写（上游 `putIfNotBlank` 同法）。
        if self.input_prompt:
            out[MEMBER_INPUT_PROMPT_FIELD] = self.input_prompt
        # 片段只在非空时写（上游 `if (!member.parts.isEmpty())`）。
        if self.parts:
            out[MEMBER_PARTS_FIELD] = [dict(part) for part in self.parts]
        # 完成成员的元数据同一条落盘纪律（Feat-Func-001b §4.5.1）：仅完成态且非空才写，
        # 新键追加在落盘形态末尾，没有该字段的旧条目不凭空长出键。
        # 用共用 plain-copy 助手（一致性收敛：源本就是普通 dict，deepcopy 与它等价；
        # 局部 import 避免与 result.py 的 RemoteDelegation 循环依赖）。
        if self.state == MEMBER_STATE_COMPLETED and self.response_metadata:
            from agent_runtime.domain.result import response_metadata_plain_copy

            out[REMOTE_RESPONSE_METADATA_FIELD] = response_metadata_plain_copy(
                self.response_metadata
            )
        return out

    def matches_remote_task(self, remote_task_id: str) -> bool:
        """本条目是否对应给定的远端任务标识。

        **空标识不匹配任何东西**：尚未拿到远端标识的成员其字段是空串，
        用空串去匹配会认领到一个还没发出去的成员。
        """
        return bool(self.remote_task_id) and self.remote_task_id == remote_task_id


def _member_response_metadata_of(raw: dict) -> dict[str, Any]:
    """落盘条目里的成员元数据：仅完成态且为映射才读（Feat-Func-001b §2.3.2）。"""
    if raw.get(MEMBER_STATE_FIELD) != MEMBER_STATE_COMPLETED:
        return {}
    value = raw.get(REMOTE_RESPONSE_METADATA_FIELD)
    # 一致性收敛：源本就是落盘 JSON 的普通 dict，deepcopy 与 plain-copy 等价；
    # 局部 import 避免与 result.py 的 RemoteDelegation 循环依赖。
    if not isinstance(value, dict):
        return {}
    from agent_runtime.domain.result import response_metadata_plain_copy

    return cast("dict[str, Any]", response_metadata_plain_copy(value))


def _normalized_parts(raw: object) -> tuple[dict[str, object], ...]:
    """快照里的片段列表读回成元组，照上游 `RemoteInvocationBatchMapper.normalizedParts`。

    不是列表、是空列表、或有一项不是映射，一律当作没有片段（上游返回空列表）；否则逐项浅拷贝。
    """
    if not isinstance(raw, list) or not raw or not all(isinstance(item, dict) for item in raw):
        return ()
    return tuple({str(key): value for key, value in item.items()} for item in raw)
