# coding: utf-8

"""远端委派批次的执行（Feat-Func-004b §4.3–§4.5，实现 `RemoteBatchRunner` 端口）。

落在适配层：它发起远端调用、读写影子任务快照、管理批次的跨轮生命周期，都是 I/O；
application 只留结算规则（总体设计领域层边界表的裁定；上游协调器同在应用装配层）。

**批次跨轮快照**不新增批次存储 SPI，复用注入的任务存储（上游《并行下游智能体任务生成与交接》
详设）：快照以影子任务 `shadow:{智能体标识}:{父任务标识}` 为载体，不新增 Redis 使用方与键前缀，
继承统一过期时间。批次标识存在快照里、跨轮一致，只用于批次与成员结果关联；成员远端会话标识
按 `父会话-sub-目标标识` 派生（`RemoteBatchAdmission.member_context_id`），与批次标识无关。

**成员调度状态是诊断维度，不是第二套结算枚举**（Feat-Func-019b，§5.2）：`BatchMemberEntry.state`
六态对齐 Java Member state，另有 `queued_at`/`started_at`/`completed_at` 三个时间戳。写入点：

| 写入点 | 写什么 | 门槛 |
|---|---|---|
| `_seed_queued_members` | 批次发起并发调度前一次性写 QUEUED | `member_count > 1` |
| `_mark_running` | 成员真正发起时由 QUEUED 转 RUNNING、写开始时间（上游 `RemoteInvocationDispatcher.reserve`） | 播种过的首轮批次 |
| `_record_wait_state` | 成员的落态（六态之一，本地超时即 TIMED_OUT）与回灌值、要求输入时的提示 | 每个被发起的成员 |
| `_finalize_local_timeout` | 本地超时的成员在原条目上补落定标志与完成时间（见下） | `member_count > 1` |

- `_record_wait_state` 单成员批次也写（上游 `resolveSettledBatch` 不分成员数 `saveShadow`），
  否则本地续跑失败后的重试找不到落定的批次；首轮单成员批次只不写 QUEUED、RUNNING 两笔诊断态。
- 续轮认领只记在进程内、不写快照（照上游 `resumeWaitingBatch`）；登记远端标识
  （`_register_member_locked`）不改已有成员的状态（照上游 `captureRemoteTaskId`），成员还没有
  条目时才新建一条取 RUNNING。
- 同一轮可有多个委派（判据：`test_two_remote_calls_in_one_turn_each_get_their_own_result`）；
  其他入口是否受框架「首个中断之后取消其余并发轨」限制，未核实（见 `application/remote_batch.py`）。

**终态的两条写入路径**：推送回调经 `claim_callback`（只从 `bootstrap/a2a_app.py` 的推送接收端
进来，喂的是远端原始 payload），同步/流式结果经 `run_one` 的 `_record_wait_state`；两者都写回灌值
与要求输入时的提示。相遇时照上游先后：首轮同步结果为完成时以它为准，否则留回调定下的状态
（`_callback_outlives_sync`、`_replay_callback_over_sync`），并补齐条目上还空着的身份字段；续轮一律
以续轮同步结果为准。回调一侧照上游 `recoverShadow` 只跳过已完成的成员，迟到的失败回调只改状态、
保留已有的结构化结果。

**TIMED_OUT 只来自本地**：`REMOTE_TIMEOUT` 只在 `member_caller.py` 捕获本地超时时赋给
`MemberOutcome.error_code`，远端不会回传它，回调路径没有按错误码判 TIMED_OUT 的分支。
沿革见台账 NAR-0298。
"""
from __future__ import annotations

import asyncio
import json
import logging
import time
import uuid
import weakref
from collections import OrderedDict
from dataclasses import replace
from datetime import datetime, timezone
from typing import Any, Iterable, Mapping, Optional, TypeGuard

from agent_runtime.adapters.a2a_wire import ERROR_METADATA_KEY, response_metadata_of
from agent_runtime.adapters.call_context import (
    list_all_request,
    system_call_context,
)
from agent_runtime.adapters.outbound.delegation_codec import part_from_payload, part_to_payload
from agent_runtime.adapters.outbound.remote.batch_context import (
    current_batch_context,
    reset_batch_context,
    set_batch_context,
)
from agent_runtime.adapters.outbound.remote.part_content import task_result_text
from agent_runtime.adapters.shadow import SHADOW_PREFIX, shadow_task_id
from agent_runtime.application.hosted_budget import (
    RemoteBudgetOwnerCancelled,
    RemoteBudgetQueueFull,
    RemoteBudgetQueueWaitTimedOut,
)
from agent_runtime.application.remote_batch import RemoteBatchAdmission
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.message_part import MessagePart
from agent_runtime.domain.remote.delegation import (
    CATEGORY_CANCELED,
    CATEGORY_TIMEOUT,
    DEFAULT_INPUT_PROMPT,
    MEMBER_STATE_COMPLETED,
    MEMBER_STATE_FAILED,
    MEMBER_STATE_FIELD,
    MEMBER_STATE_INPUT_REQUIRED,
    MEMBER_STATE_QUEUED,
    MEMBER_STATE_RUNNING,
    MEMBER_STATE_TIMED_OUT,
    OUTCOME_CANCELED,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    REMOTE_AGENT_ID_FIELD,
    REMOTE_BATCH_ALREADY_ACTIVE,
    REMOTE_BATCH_MEMBER_INVALID,
    REMOTE_BATCH_PARENT_MISMATCH,
    REMOTE_RESPONSE_METADATA_FIELD,
    REMOTE_TASK_DID_NOT_COMPLETE,
    REMOTE_TASK_STATE_NAMES,
    REMOTE_TOOL_INPUT_STATE_CONFLICT,
    REMOTE_TOOL_INPUT_TARGET_REQUIRED,
    REMOTE_TOOL_INPUT_TARGET_UNKNOWN,
    BatchMemberEntry,
    MemberOutcome,
    RemoteContinuationRejected,
    RemoteDelegation,
    RemoteFailureDescriptor,
    SettledSibling,
    WaitingSibling,
    normalized_remote_state,
    remote_result_category,
)
from agent_runtime.domain.result import ResponseMetadataCyclicError
from agent_runtime.ports.callback import TaskContinuation
from agent_runtime.ports.remote import CancellationSignal
from agent_runtime.ports.remote_batch import ReadyBatchResume

#: 影子任务翻页的条数上限。**不是分页大小**，是「翻到这么多还没完就停」的止损：
#: 存储里任务极多时无限翻页会把一次回调拖成长任务。停时留告警，不静默。
_MAX_SHADOW_SCAN = 5000

#: 批次上下文（父任务与目标标识）用协程上下文变量、且取自共享模块 `batch_context`：实例字段会被
#: 同进程并发的批次覆盖；本件另立一份时，成员调用件建投射轨（`member_caller.build_event_rail_for`）
#: 读的是另一个变量，投射轨取不到父任务标识，一帧都不产生。
#: 判据：`TestBatchContextSharedModule`。沿革见台账 NAR-0299。

_logger = logging.getLogger(__name__)

#: 快照在影子任务 `metadata` 中的字段名（数据架构视图 §1.2）。
_BATCH_FIELD = "_remote_batch"

#: 快照内批次标识的字段名。对齐上游 `_remote_batch.batchId`。
_BATCH_ID_KEY = "batchId"

#: 快照内成员列表的字段名。成员条目承载认领所需的远端任务标识（§4.8.1）。
_MEMBERS_KEY = "members"

#: 结果性终态：成员带回灌值的三种落定状态（要求输入不在其中）。
_RESULT_STATES = frozenset({MEMBER_STATE_COMPLETED, MEMBER_STATE_FAILED, MEMBER_STATE_TIMED_OUT})

#: 成员条目内两个字段：远端任务标识（认领的匹配键）、委托关联键（回填的归位键）。
_REMOTE_TASK_ID_KEY = "remoteTaskId"
_TOOL_CALL_ID_KEY = "toolCallId"

#: 早到回调表的条数上限。超出后按写入顺序逐出最旧者（§5.1 的容量与逐出）。
#:
#: **为什么必须有上限**：永不被认领的早到回调（远端投递了本地从未发起的调用）
#: 会让表只进不出。取 256 是因为它远大于单进程同时在途的批次数，
#: 又小到即使全是大载荷也不构成内存压力。
_EARLY_CALLBACK_CAPACITY = 256

#: 等待队列上限的默认值，取上游 `A2AProperties.RemoteInvocationProperties` 的
#: `maxQueueSize = 256`（权威属性 `openjiuwen.service.a2a.remote-invocation.max-queue-size`，
#: 上游 L2 `Feat-Func-019` 与 `Feat-Func-004` 的配置表同为 256）。
#: 装配工厂未传值且配置段没有值时取它；未显式传参由独立哨兵判定。
DEFAULT_QUEUE_LIMIT = 256

#: 远端调用并发预算的默认值，取上游 `A2AProperties.RemoteInvocationProperties` 的
#: `maxConcurrency = 16`（权威属性 `openjiuwen.service.a2a.remote-invocation.max-concurrency`）。
#: 照 Java 取值出自用户裁定（待修清单 B29）；存量 v0.1.1 的 3 如何保留见
#: `upgrade/UPGRADE-GUIDE.md`。装配工厂未传值且配置段没有值时取它；显式给出此值仍优先于
#: 配置段。沿革见台账 NAR-0300。
DEFAULT_CONCURRENCY = 16

#: 排队等待超时的默认秒数，取上游同一处的 `queueTimeoutSeconds = 30L`
#: （权威属性 `openjiuwen.service.a2a.remote-invocation.queue-timeout-seconds`）。
DEFAULT_QUEUE_TIMEOUT_S = 30.0


#: 批次影子里存原请求的键（上游 `RemoteInvocationBatchMapper.snapshot` 的 `request`）。
_REQUEST_FIELD = "request"

#: 原请求存进影子时不带的元数据键：续接与批次的保留键（上游 `RESERVED_RESUME_METADATA`：`_interrupt`、
#: `runtime.parentTaskId`、`runtime.remoteToolInputs`、`runtime.remoteBatchId`、`runtime.remoteToolResults`），
#: 加本侧承载同类内容的键（续接投影 `_resume`、定向续轮输入 `remote_tool_inputs`、任务标识 `task_id`——
#: 恢复时以父任务标识重写，照上游 `recoverShadow` 重写 `runtime.parentTaskId`）。
_RESERVED_REQUEST_METADATA = frozenset({
    "_interrupt", "runtime.parentTaskId", "runtime.remoteToolInputs", "runtime.remoteBatchId",
    "runtime.remoteToolResults", ServeRequest.RESUME_META_KEY, ServeRequest.REMOTE_TOOL_INPUTS_META_KEY,
    ServeRequest.TASK_ID_META_KEY,
})

#: `_json_value` 丢弃一项时的标记（值无法写进影子的 JSON）。
_UNSTORABLE = object()


def _json_value(value: Any) -> Any:
    """值 → 可写进影子 JSON 的形态：映射与序列逐层复制（照上游 `copyMetadataValue`），片段按
    `part_to_payload` 编码后同样逐层过滤（片段的 `data` 与 `metadata` 可以带任意值）；其余无法写进 JSON 的值
    返回 `_UNSTORABLE`，由调用方丢掉该项。"""
    if value is None or isinstance(value, (str, bool, int, float)):
        return value
    if isinstance(value, MessagePart):
        return _json_value(part_to_payload(value))
    if isinstance(value, Mapping):
        copied = {str(key): _json_value(item) for key, item in value.items()}
        return {key: item for key, item in copied.items() if item is not _UNSTORABLE}
    if isinstance(value, (list, tuple)):
        return [item for item in (_json_value(entry) for entry in value) if item is not _UNSTORABLE]
    return _UNSTORABLE


def _request_snapshot(request: ServeRequest) -> dict[str, Any]:
    """执行请求 → 影子里存的原请求，照上游 `RemoteInvocationBatchMapper.requestSnapshot`：会话标识、流式标记、
    非空白的用户／空间／租户、消息、去掉保留键的元数据（`cleanRequestMetadata`）。"""
    snapshot: dict[str, Any] = {
        "conversationId": request.conversation_id,
        "stream": bool(request.stream),
    }
    for key, value in (("userId", request.user_id), ("spaceId", request.space_id), ("tenantId", request.tenant_id)):
        if not is_blank_text(value or ""):
            snapshot[key] = value
    snapshot["messages"] = [
        message for message in (_json_value(dict(item)) for item in request.messages if isinstance(item, Mapping))
        if message is not _UNSTORABLE
    ]
    snapshot["metadata"] = _json_value(
        {key: value for key, value in request.metadata.items() if key not in _RESERVED_REQUEST_METADATA}
    )
    return snapshot


def _continuation_request(raw: Any, parent_task_id: str) -> Optional[ServeRequest]:
    """影子里存的原请求 → 自动续跑的执行请求，照上游 `RemoteInvocationBatchMapper.continuationRequest`。

    影子里没存原请求（旧形态的影子）时为 `None`。流式标记缺省为真；用户、空间、租户空白即留空；
    片段按 `part_from_payload` 还原；元数据去掉保留键后以父任务标识写回任务标识（上游
    `recoverShadow` 写回 `runtime.parentTaskId`）。沿革见台账 NAR-0301。
    """
    if not isinstance(raw, Mapping):
        return None
    messages: list[dict[str, Any]] = []
    for item in raw.get("messages") or ():
        if not isinstance(item, Mapping):
            continue
        message = dict(item)
        parts = message.get(ServeRequest.MESSAGE_PARTS_KEY)
        if isinstance(parts, list):
            message[ServeRequest.MESSAGE_PARTS_KEY] = list(_decoded_parts(p for p in parts if isinstance(p, dict)))
        messages.append(message)
    stored = raw.get("metadata")
    metadata = {
        str(key): value for key, value in (stored.items() if isinstance(stored, Mapping) else ())
        if str(key) not in _RESERVED_REQUEST_METADATA
    }
    metadata[ServeRequest.TASK_ID_META_KEY] = parent_task_id

    def text(key: str) -> str:
        value = raw.get(key)
        return value if isinstance(value, str) and not is_blank_text(value) else ""

    stream = raw.get("stream")
    return ServeRequest(
        conversation_id=str(raw.get("conversationId") or ""),
        user_id=text("userId"),
        space_id=text("spaceId"),
        tenant_id=text("tenantId"),
        messages=messages,
        stream=stream if isinstance(stream, bool) else True,
        metadata=metadata,
    )


class RemoteBatchSnapshotWriteFailed(RuntimeError):
    """成员落态写不进批次快照：整批失败（上游 `finishBatchIfSettled` 的 `completeExceptionally`）。

    **单列一个类型**：`run_batch` 要把它与成员自己的失败分开——后者按成员失败隔离、落定为该成员的
    失败结果；前者不是哪个成员的失败，而是这一批的结果无法完整留存，续轮再补齐就会缺成员。
    原始的存储异常挂在 `__cause__` 上。
    """


class _ShadowReadFailed(RuntimeError):
    """回调认领拿锁后重读快照失败。原始的存储异常挂在 `__cause__` 上。

    **只在本模块内传递**，两个调用方各按「本次不认领、状态与尝试之前相同」处置：推送回调入口
    （`claim_callback`）答未认领、不进早到表，接收端随之释放幂等占位、投递方可以重投；登记时反查
    早到表那一次把回调放回早到表。**不写回列表时读到的那份副本**：那份副本读于拿锁之前，写回去会覆盖
    这期间别的读改写落下的内容。
    """


def _now_iso() -> str:
    """当前时刻的 ISO-8601 UTC 时间戳，供诊断字段使用。

    独立成函数**只为让判据能替换它**——诊断时间戳要能在测试里钉死一个可预期的值，
    否则「时间戳已填」这类判定只能靠比对系统时钟。**带时区**：不带时区的 `datetime`
    会被当成本地时间，同一时刻在不同时区部署下会序列化出不同的 wire 值
    （同一理由见 `adapters/inbound/a2a/chunk_mapper.py` 的同名心思）。

    **与 `elapsed_ms` 的 `time.monotonic()` 是两条互不相关的计时**：monotonic 只用于
    算耗时这一既有逻辑，不受本次改动影响；这里的墙上时钟只用于诊断展示的时间点，
    两者不得混用、不得互相替代。
    """
    return datetime.now(timezone.utc).isoformat()


def _member_state_of_callback(remote_state: object, *, has_text: bool = False) -> str:
    """回调里的远端状态 → 成员状态（`MEMBER_STATE_*`）。**总有返回值，不返回空串。**

    照上游 `RemoteInvocationBatchMapper` 的 `callbackOutcome` 与 `applyOutcome`
    （上游 `recoverShadow` 以回调结果调它们）：

    - **结果可携带的非终态且带文本 → 完成**。上游 `isResultBearingNonTerminalState` 的集合是
      状态为空、无法识别、提交中、处理中四种——**不含未指定**：`TASK_STATE_UNSPECIFIED` 是具名取值，
      带文本也不提升，落到末支判失败。任务产物或状态消息里有非空文本即提升为完成。
    - 要求输入、要求鉴权 → 等输入；完成 → 完成；**其余一律失败**（上游 `applyOutcome` 的末支）。

    参数 has_text：回调载荷里任务产物或状态消息是否带非空文本（`_callback_has_text`）。
    """
    text = normalized_remote_state(remote_state)
    result_bearing = text in ("", "submitted", "working") or text not in REMOTE_TASK_STATE_NAMES
    if result_bearing and has_text:
        return MEMBER_STATE_COMPLETED
    if text in ("input_required", "auth_required"):
        return MEMBER_STATE_INPUT_REQUIRED
    if text == "completed":
        return MEMBER_STATE_COMPLETED
    return MEMBER_STATE_FAILED


def _callback_has_text(payload: Any) -> bool:
    """回调载荷是否带结果文本，照上游 `callbackOutcome` 的 `!taskText.isBlank() || !statusText.isBlank()`。

    `taskText` 取任务产物的业务结果（`task_result_text`，即上游 `A2aPartContent.extractTaskResult`，
    跳过投射产物），`statusText` 取状态消息的文本片段。与取结果文本用同一个函数，否则只带投射产物的
    处理中回调会被判完成、回灌空串，而上游判失败。下钻规则与 `_payload_digest` 相同，顶层
    `content` 字符串一并认作文本。沿革见台账 NAR-0302。
    """
    if not isinstance(payload, dict):
        return False
    scope = _callback_task_scope(payload)
    if task_result_text(scope).strip() or _callback_status_text(scope).strip():
        return True
    content = scope.get("content") or payload.get("content")
    return isinstance(content, str) and bool(content.strip())


def _payload_digest(payload: Any) -> dict:
    """从回调载荷提取写进快照的**摘要**，不是原样存整个载荷。

    快照随影子任务落 Redis，而回调载荷可能含完整的远端产物（长文本、结构化结果）。
    整份存进去会让快照膨胀到不可控——它本是一份索引，不是结果仓库。

    只取三项：远端终态、错误码、内容长度。前两项是结算判定要用的，第三项供诊断
    「结果到了但内容为空」这类问题。**摘要里不存内容**：回调带来的成员结果另按上游快照形态
    写进成员条目的 `result`（完成为结果文本，失败为结构化失败并带远端自报的失败描述），
    续轮从那里补齐同批结果（见 `_callback_outcome` 与 `RemoteBatchExecutor._callback_result_fields`）。
    """
    if not isinstance(payload, dict):
        return {"state": ""}

    # 先下钻到任务对象：线级载荷是 `{"jsonrpc":..., "result": {"task": {...}}}`，状态在任务之下。
    # 退化形态（结果直给任务、顶层直给状态）一并容纳，但不是契约。沿革见台账 NAR-0303。
    scope: dict = payload
    result = payload.get("result")
    if isinstance(result, dict):
        task = result.get("task")
        scope = task if isinstance(task, dict) else result

    status = scope.get("status")
    state = ""
    if isinstance(status, dict):
        state = str(status.get("state") or "")
    if not state:
        state = str(scope.get("state") or payload.get("state") or "")
    digest: dict = {"state": state}
    code = scope.get("code") or scope.get("errorCode") or payload.get("code")
    if code:
        digest["code"] = str(code)
    content = scope.get("content") or payload.get("content")
    if isinstance(content, str):
        digest["contentLength"] = len(content)
    return digest


#: 协议里的四个终态状态名。判收缩形态与校回查载荷**必须用同一个集合**，
#: 两处各写一埠就会出现「判形说是终态、校验收是非终态」的分叉。
_TERMINAL_TASK_STATE_NAMES = frozenset({
    "TASK_STATE_COMPLETED", "TASK_STATE_FAILED",
    "TASK_STATE_CANCELED", "TASK_STATE_REJECTED",
})


def _task_payload_is_terminal(payload: Any) -> bool:
    """回查回来的载荷是否终态任务载荷（详设 §4.3 与案例 54：「返回非终态」按回查失败处理）。

    状态名取自任务对象的 `status.state`，下钻规则与 `_callback_task_scope` 一致；
    非字符串的状态名一律判非终态（集合成员判断不能吃列表）。
    """
    status = _callback_task_scope(payload).get("status")
    if not isinstance(status, dict):
        return False
    state = status.get("state")
    return isinstance(state, str) and state in _TERMINAL_TASK_STATE_NAMES


def _callback_task_scope(payload: Any) -> dict:
    """回调载荷里的任务对象。下钻规则与 `_payload_digest` 相同；载荷不是映射时为空映射。"""
    if not isinstance(payload, dict):
        return {}
    result = payload.get("result")
    if isinstance(result, dict):
        task = result.get("task")
        return task if isinstance(task, dict) else result
    return payload


def _parts_text(parts: object) -> str:
    """片段列表里全部文本片段直接拼接，不加分隔符（上游 `RemoteInvocationBatchMapper.extractText`）。

    **只取文本片段，只用于状态消息**：上游对状态消息用这个私有的 `extractText`，数据片段不参与；
    任务产物用的是另一个函数（`A2aPartContent.extract`，数据片段序列化成 JSON），见 `task_result_text`。
    """
    if not isinstance(parts, list):
        return ""
    return "".join(
        part["text"] for part in parts if isinstance(part, dict) and isinstance(part.get("text"), str)
    )


def _callback_status_text(scope: dict) -> str:
    """回调任务对象里状态消息的文本（上游 `callbackOutcome` 的 `statusText`）；没有状态消息时为空串。"""
    status = scope.get("status")
    message = status.get("message") if isinstance(status, dict) else None
    return _parts_text(message.get("parts")) if isinstance(message, dict) else ""


def _callback_outcome(tool_call_id: str, payload: Any, member_state: str) -> MemberOutcome:
    """回调载荷 → 该成员的结果，照上游 `RemoteInvocationBatchMapper.callbackOutcome` 与 `applyOutcome`。

    参数 member_state：`_member_state_of_callback` 已判出的成员状态，三支各取各的文本：

    - 等输入：提示取状态消息文本，空白时取上游缺省提示；
    - 完成：结果取任务产物的业务结果（`task_result_text`，数据片段序列化成 JSON；本 runtime 的内容帧除外，
      终答帧取正文、过程帧不算结果），空白时取状态消息文本（再空时取载荷顶层的 `content`，退化形态）；
    - 其余（失败）：文案取状态消息文本，空白时取任务产物文本，再空白时取上游缺省文案；
      类别照上游 `resultCategory`；远端自报的失败描述从状态消息元数据 `openjiuwen.error` 解码
      （上游 `A2aErrorMetadata.decode(status.message().metadata())`），没有状态消息时为空。
    """
    scope = _callback_task_scope(payload)
    status = scope.get("status")
    message = status.get("message") if isinstance(status, dict) else None
    message = message if isinstance(message, dict) else None
    status_text = _parts_text(message.get("parts")) if message is not None else ""
    task_text = task_result_text(scope)
    if member_state == MEMBER_STATE_INPUT_REQUIRED:
        return MemberOutcome(
            tool_call_id=tool_call_id,
            outcome=OUTCOME_PENDING_INPUT,
            content=status_text if status_text.strip() else DEFAULT_INPUT_PROMPT,
        )
    if member_state == MEMBER_STATE_COMPLETED:
        text = task_text if task_text.strip() else status_text
        if not text.strip():
            content = scope.get("content") or (payload.get("content") if isinstance(payload, dict) else None)
            text = content if isinstance(content, str) else text
        # 完成态的响应元数据从载荷作用域的 metadata 读（Feat-Func-001b §4.4：Java 形与本仓形
        # 的 `result.task.metadata` 都可读；非映射按空）。
        # **只在远端 Task 原始状态为完成时读**（上游 `extractTaskResponseMetadata`：WORKING
        # 等非完成态返回空映射，即使成员态因「带文本的处理中」判为完成）。
        remote_state = normalized_remote_state(_payload_digest(payload).get("state"))
        scope_meta = scope.get("metadata")
        meta = response_metadata_of(
            scope_meta
            if (isinstance(scope_meta, Mapping) and remote_state == "completed")
            else None,
            completed=True,
        )
        return MemberOutcome(
            tool_call_id=tool_call_id, outcome=OUTCOME_COMPLETED, content=text, response_metadata=meta
        )
    text = status_text if status_text.strip() else task_text
    metadata = message.get("metadata") if message is not None else None
    return MemberOutcome(
        tool_call_id=tool_call_id,
        outcome=OUTCOME_FAILED,
        content=text if text.strip() else REMOTE_TASK_DID_NOT_COMPLETE,
        error_code=remote_result_category(_payload_digest(payload).get("state")),
        remote_failure=(
            RemoteFailureDescriptor.decode(metadata.get(ERROR_METADATA_KEY))
            if isinstance(metadata, dict) else None
        ),
    )


#: 成员会话标识的派生规则**在 application**（`RemoteBatchAdmission.member_context_id`）：
#: 它是纯函数、不碰外部世界，按总体设计 `L2-overview.md` 的 `§3.2` 的切口标准落在内层。
#: 此处只作转发，保留本模块既有的导出名——它被本包内多处按名引用。
member_context_id = RemoteBatchAdmission.member_context_id


def _encoded_parts(delegation: RemoteDelegation) -> tuple[dict[str, object], ...]:
    """委派带的片段 → 快照成员条目里的载荷字典（`delegation_codec.part_to_payload`，raw 编成 base64）。

    **与存原请求的片段同一道可存性过滤**（`_json_value`）：片段的 `data` 与 `metadata` 可以带任意值，
    写不进 JSON 的丢掉，否则 `_write_snapshot` 整份写不进、这一批委派全部失败。"""
    return tuple(_json_value(part) for part in delegation.parts)


def _decoded_parts(payloads: Iterable[dict[str, object]]) -> tuple[MessagePart, ...]:
    """快照成员条目里的载荷字典 → 片段；读不懂的一条跳过（`delegation_codec.part_from_payload` 的纪律）。"""
    decoded = (part_from_payload(payload) for payload in payloads)
    return tuple(part for part in decoded if part is not None)


def _lifecycle_start_chunk(delegation):  # noqa: ANN001, ANN201
    """成员的发起边界帧。

    **走与过程输出同一条钩子**：编排层的转发点识别它、按生命周期帧投射
    （`agent_runtime/application/serve.py` 的 `_remote_frame_of` 与 `_forward`）。
    键集照存量 `.legacy-oracle/applications/a2a_service/orchestrator/
    handlers/remote_agent_handler.py` 的 `{"event": "node_start", "entity_name": …}`。
    """
    from agent_runtime.domain.result import QueryChunk  # noqa: PLC0415

    return QueryChunk.of_event(
        "node_start", content="", data={"entity_name": delegation.agent_id}
    )


class RemoteBatchExecutor:
    """批次执行器。实现 `RemoteBatchRunner` 端口。

    构造参数 caller：单成员调用器，收一个委托与它应使用的远端会话标识、产该成员结果。
    构造参数 concurrency：并发预算，默认 16（`DEFAULT_CONCURRENCY`，取上游），必须为正数，
        零与负数拒收（上游 `RemoteInvocationBatchCoordinator.createDispatcher` 同此）。
    构造参数 queue_limit：等待队列上限，默认 256（`DEFAULT_QUEUE_LIMIT`，取上游，裁定见
        `ISSUE-LEDGER.md` 的 P2-04b）。超出「并发预算 + 队列上限」的委托当场判失败、类别
        `REMOTE_OVERLOADED`、不发起（§4.5；上游 `RemoteInvocationDispatcher.submit`）。
        配 0 即不排队；负数拒收。
    构造参数 queue_timeout_s：排队等待超时秒数，默认 30（`DEFAULT_QUEUE_TIMEOUT_S`，取上游），
        必须为正数。入队后超时仍未发起即摘出、判失败、类别 `REMOTE_OVERLOADED`（上游
        `failExpired`）。
    构造参数 task_store：任务存储，需提供 `get(task_id, context)` 与 `save(task, context)`，且必须是
        未经对外视图包装的原始存储（对外视图拒绝影子任务读取）。不传则批次标识无法跨轮保持，
        多成员批次的续接会断（记告警）。
    构造参数 task_factory：产一个空任务对象的工厂，供首次建立影子任务时使用。

    配额与队列的作用域是本执行器、所有批次共享（待修清单 B29），照上游 `RemoteInvocationDispatcher`
    （进程级许可与 FIFO 队列，由 `HostedRuntimeAutoConfiguration.hostedRemoteDispatcher` 建一个）；
    装配根每个应用建一个执行器，对参考宿主即进程级。沿革见台账 NAR-0304。
    """

    def __init__(
        self,
        caller: Any,
        *,
        concurrency: int = DEFAULT_CONCURRENCY,   # 取上游（用户 2026-09-24 裁定，待修清单 B29）
        queue_limit: int = DEFAULT_QUEUE_LIMIT,   # 取上游（§6.2），裁定见 P2-04b
        queue_timeout_s: float = DEFAULT_QUEUE_TIMEOUT_S,   # 取上游（§6.2）
        max_call_depth: int = 3,   # 对齐存量默认值（§6.3.1）
        task_store: Any = None,
        task_factory: Any = None,
        # 进程级共享远端委派预算（Feat-Func-037b §4.7.2）。给了则并发许可、在途计数、
        # 队列上限、排队超时四项改经它（全进程一份，不乘实例数），本实例按属主
        # `budget_owner` 登记等待者、实例停止时 `cancel_owner` 只撤自己的排队项。
        # 不传时一切沿旧（私有信号量与在途计数，既有判据直接读 `_in_flight`）。
        remote_budget: Any = None,
        budget_owner: Any = None,
        # 后台操作使用的调用上下文。**默认未认证形态，开了认证的宿主须注入自己的**——
        # 协议库的存储按上下文解析出的属主分区，不一致时后台操作看不到请求链路写入的任务。
        call_context: Any = None,
        # 收缩回调载荷的回查补齐（详设 §4.3）：认领到成员后，载荷若是收缩形态，
        # 用该成员远端客户端的 GetTask 取完整结果。签名 (agent_id, task_id) → 回调载荷 dict。
        # 抛异常表示回查失败（连接失败、超时、任务不存在、非终态）。
        fetch_task_payload: Optional[Any] = None,
    ) -> None:
        self._caller = caller
        self._injected_context = call_context
        self._fetch_task_payload = fetch_task_payload
        # 影子任务快照的读改写互斥，按影子任务标识分锁：读与写之间有 `await`，
        # 同批成员并发登记远端任务标识时后写的会整份覆盖先写的，被抹掉的成员此后认领不到回调，
        # 且无错误信号。上游 `RemoteInvocationCoordinatorState.captureRemoteTaskId`
        # 以 `synchronized` 只改内存批次，快照由 `resolveSettledBatch` 整份单点写入；
        # 我方拆成每成员一次读改写，故按上游的保证级别补每进程内互斥，
        # 跨副本一致性依赖部署实例亲和（根设计 §8.2）。锁不承载权威数据，重启即重建。
        #: 影子任务读改写的按键锁。弱引用表：锁只在有人持有或等待时存活，表不随影子任务数只增不减。
        #: 不按容量逐出（待修清单 N70）：逐出正被持有的锁会让同键再取时新建一把，
        #: 两条读改写同时进入，续接认领检查可能双双通过；持有者与等待者都引用着锁，
        #: 弱引用表在它们都放手后才回收。沿革见台账 NAR-0305。
        self._snapshot_locks: "weakref.WeakValueDictionary[str, asyncio.Lock]" = (
            weakref.WeakValueDictionary()
        )
        if concurrency <= 0:
            raise ValueError(f"远端调用的并发预算必须为正数，实得 {concurrency}")
        self._budget = concurrency
        #: 进程级共享远端委派预算（§4.7.2）；None 即未传、沿用本执行器私有的槽与计数。
        self._budget_obj = remote_budget
        self._budget_owner = budget_owner
        #: 本执行器所有批次共享的并发槽（上游 `RemoteInvocationDispatcher` 的 `running` 上限）。
        #: 与下面的在途计数一样是**进程内运行态**：不承载权威数据，重启即清空，上游同为实例字段。
        self._slots = asyncio.Semaphore(concurrency)
        #: 在途成员数（本执行器私有计数，未传共享预算时）：已受理、尚未结束（运行中与排队中之和），
        #: 上游 `running.size() + queue.size()`。准入按它判队列满，跨批次共享；每个受理的成员恰好减一次
        #: （见 `run_batch`）：取得并发槽的成员在运行结束时减，批次失败收尾时仍在排队的成员当场减，
        #: 不等其协程结束。传了共享预算时 `_in_flight` 读共享计数（见下方属性）。
        self._local_in_flight = 0
        # 取值校验照上游 `RemoteInvocationBatchCoordinator.createDispatcher`：拒收负的队列上限与
        # 非正的排队超时，不静默夹到合法值——夹成 0 会让配错的值悄悄变成「不排队」。
        # 沿革见台账 NAR-0306。
        if queue_limit < 0:
            raise ValueError(f"队列上限不能为负数，实得 {queue_limit}（0 表示不排队）")
        if not queue_timeout_s > 0:
            raise ValueError(f"排队等待超时必须为正数，实得 {queue_timeout_s}")
        # 队列上限。**配 0 即不排队**：超出并发上限的委托当场判过载失败（§4.5）。
        self._queue_limit = queue_limit
        # 排队等待超时（秒）。只约束「入队到拿到配额」这一段，不含远端调用本身——
        # 上游同此：远端调用的超时从拿到配额、真正发起时才开始计。
        self._queue_timeout_s = float(queue_timeout_s)
        # 调用深度上限（§6.3.1，默认 3）：存量支持多层下游调用并以此收敛，强于上游的「仅单层」，
        # 兼容取存量。超限时不发起、不产生生命周期事件、记入跳过清单。非正数拒收，不夹到 1。
        # 沿革见台账 NAR-0307。
        if max_call_depth <= 0:
            raise ValueError(f"远端调用的深度上限必须为正数，实得 {max_call_depth}")
        self._max_call_depth = max_call_depth
        self._store = task_store
        self._task_factory = task_factory
        #: 调用器支不支持中间输出转发；`attach_caller` 时判定一次。
        self._caller_forwards = False
        # 早到回调表：远端任务标识 → 载荷。**进程内运行态，不外置**——
        # 上游 physical.md §4.2（`:211`）与根设计 L2-overview.md §9 把这类状态列为不得迁入 Redis。
        # 代价（多副本下只在收到它的副本可认领）已在详设 §13 登记。
        self._early_callbacks: "OrderedDict[str, Any]" = OrderedDict()
        #: 续轮认领表：影子任务标识 → （被认领成员的委托关联键元组, 认领标记）。定向续轮一次认领多个
        #: 成员时它们共用这一条，释放也按整条释放（上游 `removeBatch` 移除的是整个活动批次）。
        #: **进程内运行态，不外置**，
        #: 照上游 `RemoteInvocationCoordinatorState` 的 `activeByParent` 与 `coreResumeClaims`
        #: ——两者都是实例字段，进程重启即清空。
        #:
        #: **为什么不写进快照**：写进去就没有人能在进程崩溃后清掉它。续发途中进程一死，
        #: 快照上留着「正被推进」，新进程对这个等待点的每一次续接都判「已被另一条续接推进」，
        #: 等待点从此续不上；而认领记在内存里，重启即释放，新进程从快照上仍是等输入的成员续起。
        #: 代价与上游同档：多副本之间不互斥，靠既定的部署实例亲和（根设计 §8.2 的横切不变量）。
        #:
        #: **只增不漏**：`waiting_member` 命中时写入；`run_batch` 收尾（成员落定、抛错、被撤销）
        #: 与 `release_wait_point`（占住后没有真正续发）两处按认领标记删除。
        self._resume_claims: dict[str, tuple[tuple[str, ...], str]] = {}
        #: 父任务续跑入口（待修清单 N62）：推送回调把批次最后一个成员落定时，以父任务标识调它重入父任务。
        #: 宿主经 `attach_continuation` 装配；没有时影子留着，等客户端再发一轮（见 `_submit_continuation`）。
        self._continuation: Optional[TaskContinuation] = None
        #: 只调度不等待的续跑任务的引用：事件循环对任务只持弱引用，没人引用的任务可能在跑完前被回收。
        self._continuations_in_flight: "set[asyncio.Future]" = set()
        # 批次上下文是同名 property（getter/setter 透传到协程上下文变量），构造期不得给它赋值：
        # `= {}` 会调用 setter、清空当前执行流的上下文，外层批次正在执行时其父任务标识当场丢失，
        # 此后的成员登记静默不发生。标识观察者签名为
        # `(tool_call_id, remote_task_id, *, member_agent_id="")`，其余字段从上下文取，装配点不必
        # 为每个成员建闭包。属性保留为兼容面，供既有判据与部署级探针赋值模拟批次执行期。
        # 沿革见台账 NAR-0308。

    @property
    def _in_flight(self) -> int:
        """在途成员数：传共享预算时读共享计数（全进程一份，§4.7.2），否则本执行器私有计数。"""
        if self._budget_obj is not None:
            return self._budget_obj.in_flight
        return self._local_in_flight

    @_in_flight.setter
    def _in_flight(self, value: int) -> None:
        # 只旧路径（未传共享预算）写；传预算时在途计数归共享预算，不写本地字段。
        self._local_in_flight = value

    def attach_continuation(self, continuation: Optional[TaskContinuation]) -> None:
        """挂上（或以 `None` 摘掉）父任务续跑入口（`ContinuationSource`，待修清单 N62）。

        装配期由组合根调用：续跑入口要重入父任务，只有标准协议入口的组合根拿得到任务执行链路。
        """
        self._continuation = continuation

    def replace_task_store(self, task_store: Any) -> None:
        """装配期替换影子任务存储（公开入口）。

        唯一的正当调用方是组合根：批二执行树装饰要求「先装饰、装饰后的同一实例
        双喂」，而本执行器可能在 `create_a2a_app` 之前由宿主建出（持有的是
        未装饰存储）——组合根在装配批二时经本方法对齐，不碰私有字段
        （`bootstrap/a2a_app.py` 的装配顺序约束注释）。
        """
        self._store = task_store

    @staticmethod
    def _budget_refusal(refusal: Exception, delegation: RemoteDelegation) -> MemberOutcome:
        """共享预算拒绝一个成员时的日志与结果：队列满、排队超时判过载失败，属主撤销判取消。"""
        if isinstance(refusal, RemoteBudgetQueueFull):
            _logger.warning(
                "远端调用队列已满（共享预算），判过载失败：tool_call_id=%s agent=%s",
                delegation.tool_call_id, delegation.agent_id,
            )
            return RemoteBatchAdmission.overloaded_for_queue_full(
                [delegation]
            )[delegation.tool_call_id]
        if isinstance(refusal, RemoteBudgetQueueWaitTimedOut):
            _logger.warning(
                "远端调用排队等待超时（共享预算），判过载失败：tool_call_id=%s agent=%s",
                delegation.tool_call_id, delegation.agent_id,
            )
            return RemoteBatchAdmission.overloaded_for_queue_timeout(delegation)
        # 实例停止只撤本属主的排队项（§4.7.2）
        _logger.info(
            "远端调用排队项被撤销（实例停止）：tool_call_id=%s agent=%s",
            delegation.tool_call_id, delegation.agent_id,
        )
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_CANCELED,
            content="Hosted agent is stopping",
            error_code=CATEGORY_CANCELED,
        )

    async def _invoke_member(
        self,
        delegation: RemoteDelegation,
        member_ctx: str,
        on_member_output: Optional[Any],
        cancel_signal: Optional[CancellationSignal],
    ) -> MemberOutcome:
        """发起一个已拿到配额的成员并计时；成员失败隔离成失败结果，不牵连同批。"""
        started = time.monotonic()
        try:
            # **`cancel_signal` 无条件传，与 `on_output` 相反**：
            # 后者是可选能力（缺了只少几帧过程输出），按签名判一次再决定传不传；
            # 前者是正确性的一部分——探测落空即静默失能，而失能的表现是把
            # 取消归结成完成、半截内容当完整答复上对外面。端口
            # `agent_runtime/ports/remote_batch.py` 的必须保证清单亦明禁
            # 对它做探测。调用器不接受该参数时当场以类型错误失败，
            # 那正是应有的信号：它没实现现行契约。
            outcome = (
                await self._caller(
                    delegation,
                    member_ctx,
                    on_output=on_member_output,
                    cancel_signal=cancel_signal,
                )
                if self._caller_forwards and on_member_output is not None
                else await self._caller(
                    delegation, member_ctx, cancel_signal=cancel_signal
                )
            )
            return replace(
                outcome,
                elapsed_ms=int((time.monotonic() - started) * 1000),
            )
        except Exception as exc:  # noqa: BLE001  成员失败隔离，不牵连同批
            _logger.error(
                "远端委派成员失败：tool_call_id=%s agent=%s（%s: %s）",
                delegation.tool_call_id, delegation.agent_id,
                type(exc).__name__, exc,
            )
            # **续轮调用抛错即落定为失败，不还回等待点**：这个失败结果随后照常回灌
            # 本地智能体（`FEAT-008` §5.6（失败语义）「远端续接失败」行：按远端调用失败语义
            # 回灌本地 Task；上游 `finishInvocation` 以异常 `applyOutcome` 同样落失败）。
            # 还回等待点而本地智能体又已被恢复，快照里就留下一个没人再等的等待点，
            # 下一次本地续接会被它自动定向到远端。
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content=str(exc),
                error_code="REMOTE_ERROR",
                # 失败也发起过，故有真实耗时
                elapsed_ms=int((time.monotonic() - started) * 1000),
            )
        # **写快照在成员失败隔离之外**：写失败不是这个成员的失败——远端已经给出了
        # 结果，把它改判成 `REMOTE_ERROR` 会让本地智能体拿到一个远端从没给过的失败。
        # 写失败记下，由批次收尾时整批失败（见 `write_failures`）。

    async def run_batch(
        self,
        delegations: Iterable[RemoteDelegation],
        *,
        parent_context_id: str = "",
        parent_task_id: str = "",
        #: **本轮**的链路标识（需求九）：南向会话上下文取本轮值、不取首跳快照，
        #: 否则第二轮起南向带的还是首轮那个值，两侧链路对不上。沿革见台账 NAR-0309。
        parent_trace_id: str = "",
        agent_id: str = "",
        call_depth: int = 0,
        on_member_output: Optional[Any] = None,
        cancel_signal: Optional[CancellationSignal] = None,
        parent_request: Optional[ServeRequest] = None,
    ) -> dict[str, MemberOutcome]:
        """并发执行批次，按委托关联键归档；返回全部成员结果（含未稳定态）。

        参数 parent_request：本轮的执行请求。随批次上下文走，本批次每次写影子都按上游 `requestSnapshot` 的形态
            存进快照的 `request`（`_write_snapshot`），批次全部落定后自动续跑据它恢复原请求（待修清单 N134）。

        参数 call_depth：本次批次所处的调用深度，取自南向会话上下文的层级路径长度。
            **达到上限即整批不发起**（§6.3.1）——深度是批次级属性，不是成员级。
        参数 cancel_signal：本批次的协作式取消标志，原样透传给每个成员调用。
            **批次级而非成员级**：取消的发起面是一条会话流，它一置位，该流下在途的
            全部成员一并归结为取消态——与存量同形（存量按会话键取一个 `cancel_event`
            发给该轮全部子调用，`.legacy-oracle/applications/a2a_service/
            orchestrator/handlers/remote_agent_handler.py` 的 `_handle_multi_delegate`）。
        """
        members = list(delegations)
        if not members:
            return {}
        #: 首轮多成员批次的轮次标识，写进每个成员条目，续轮据它找回同批已落定成员的结果。
        #: **续轮不生成新值**：续轮成员沿用首轮条目里的轮次，否则它与同批其他成员就分属两轮。
        #: **单成员批次不生成**：没有同批成员可补齐；它落定的条目照写（见 `_record_wait_state`），
        #: 续接按「最后一个条目」圈定它（见 `_ready_batch`）。
        round_id = (
            uuid.uuid4().hex
            if len(members) > 1 and not any(d.remote_task_id for d in members)
            else ""
        )

        #: 本批次受理后尚未归还在途计数的成员（按受理序号记）。归还幂等，照上游
        #: `RemoteInvocationDispatcher.finish` 以 `running.remove(invocation)` 的返回值判是否归还；
        #: 按个数一次扣掉余数会在成员协程异常逃出后重复扣减，在途计数变负，准入随之放进超限的成员。
        #: 沿革见台账 NAR-0310。
        unreleased: set[int] = set()
        #: 已取得并发槽的成员。协程已启动但仍在排队不算运行，失败收尾立即归还其排队名额。
        running_slots: set[int] = set()
        #: 批次已收尾（正常结束、异常或被撤销）。还在排队的成员拿到名额后见它即不发起，照上游
        #: `removeBatch` 把失败批次仍在队列里的调用摘掉、`nextDispatch` 跳过已结束批次的调用。
        closed = False

        def release_admission(slot: int) -> None:
            if slot in unreleased:
                unreleased.discard(slot)
                # 传共享预算时在途计数归预算（由 `acquire`/`release` 维护），不扣本地。
                if self._budget_obj is None:
                    self._in_flight -= 1

        # 置入协程上下文：本批次的后续调用（含它派生的任务）都能看到自己的这一份，
        # 而并发的另一个批次看到的是它自己的。
        token = set_batch_context({
            "parent_task_id": parent_task_id,
            "agent_id": agent_id,
            # 父会话标识随流走，成员调用器据它读共享会话缓存（南向 `session_context`）：调用器是
            # 装配期建的，构造期写死的值读不到运行期批次的会话（G-01）。沿革见台账 NAR-0311。
            "parent_context_id": parent_context_id,
            # 本轮链路标识也随流走：成员调用件据它填南向 `trace_id`，
            # 而不是从首跳快照里取一个上一轮的值（需求九）。
            "turn_trace_id": parent_trace_id,
            # 原请求也随流走：本批次写影子时一并存下（`_write_snapshot`），供自动续跑恢复（待修清单 N134）。
            _REQUEST_FIELD: _request_snapshot(parent_request) if parent_request is not None else None,
        })
        # **保存 token 并在 finally 复位**：`set()` 不复位时，本批次的值会留在
        # 调用方的上下文里。批次成员经 `asyncio.gather` 跑（Task 复制上下文），
        # 故成员之间不受影响；受影响的是**直接 await 本方法的那个执行流**——
        # 它之后的任何读取都会看到一个已经结束的批次。当前编排层经
        # `asyncio.ensure_future` 驱动本方法，恰好绕开了该形态，但那是装配方式的
        # 副产物，不是这里的保证：装配一改，残留立刻回来。
        # **深度判定与批次标识都在 try 里**：续轮成员带着进程内认领进来，本方法从哪条路退出，
        # 认领都要在 finally 里释放，提前返回与抛错也不例外（见 `_resume_claims`）。
        try:
            # **深度收敛先于并发判定**：超深的委托根本不该进入调度。
            # 反过来先判并发会让超深项占用预算，且产生生命周期事件——存量对超深项不产事件。
            if RemoteBatchAdmission.depth_exceeded(
                call_depth, max_call_depth=self._max_call_depth
            ):
                _logger.info(
                    "调用深度已达上限，整批不发起：深度 %d、上限 %d、成员 %d 个",
                    call_depth, self._max_call_depth, len(members),
                )
                return RemoteBatchAdmission.skipped_for_depth(members)
            member_count = len(members)
            # 多成员沿用批次身份预写；单成员的身份随登记/落态原有写入一并持久化。
            if member_count > 1:
                await self._resolve_batch_id(parent_task_id, agent_id)
            if self._budget_obj is not None:
                # 共享预算（§4.7.2）：并发许可、队列上限、排队超时全经共享预算（全进程一份，
                # 不乘实例数）。「队列已满」按属主在逐成员 `acquire` 时判定（抛
                # `RemoteBudgetQueueFull`），不做批量切分——全部成员都进 run_one 由其分流。
                accepted = list(members)
                overflow = []
                unreleased.update(range(len(accepted)))
            else:
                # 三级准入判定**在 application**（§4.5 的规则，`RemoteBatchAdmission.admit`）——
                # 它是纯算术、不碰外部世界。本层只负责按判定结果去真的发起调用。
                # 准入按本执行器的在途数判（跨批次共享，上游 `RemoteInvocationDispatcher.submit`）；
                # 判定与计数之间没有 `await`，并发的批次不会同时看到同一个在途数。
                accepted, overflow = RemoteBatchAdmission.admit(
                    members, budget=self._budget, queue_limit=self._queue_limit,
                    in_flight=self._in_flight,
                )
                self._in_flight += len(accepted)
                unreleased.update(range(len(accepted)))
                if overflow:
                    _logger.warning(
                        "远端调用队列已满：受理 %d 个、%d 个判过载失败（并发预算 %d + 队列上限 %d，受理前在途 %d）",
                        len(accepted), len(overflow), self._budget, self._queue_limit,
                        self._in_flight - len(accepted),
                    )

            # **诊断快照的唯一批量写入点**：在真的发起并发调度之前，把全部 accepted
            # 成员一次性标 QUEUED（Feat-Func-019b §5.2 六态之一）。**队列已满的不在其中**——
            # 它们从没进过队列（上游 `submit` 对它们直接 `fail`，不置 `QUEUED`），
            # 也不产生命周期事件。
            #
            # 单成员批次同样持久化批次标识，但不为它多做一次纯诊断的读改写。
            # 它落定的状态与回灌值仍由 `_record_wait_state` 写入（上游 `resolveSettledBatch`
            # 不分成员数写快照），判据 `test_single_member_batch_writes_only_its_settled_state` 钉住这条。
            seeded = self._store is not None and member_count > 1 and bool(accepted)
            if seeded:
                task_id = shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id)
                async with self._snapshot_lock(task_id):
                    await self._seed_queued_members(task_id, parent_task_id, accepted)

            # 并发槽取本执行器共享的那一份（待修清单 B29），不按批次新建。沿革见台账 NAR-0312。
            semaphore = self._slots
            #: 本批次里写不进快照的成员落态。**不在成员自己的协程里抛**：上游是全部成员落定后
            #: 才整批写快照、写失败让整批 `completeExceptionally`（`finishBatchIfSettled`）；
            #: 在成员协程里抛，`gather` 会当场把异常交出去，而同批其他成员仍在后台跑、
            #: 继续写快照。故先记下，全部成员落定之后再让整批失败。
            write_failures: list[RemoteBatchSnapshotWriteFailed] = []

            async def record(delegation: RemoteDelegation, outcome: MemberOutcome) -> None:
                """把成员落态写进快照；写失败记进 `write_failures`，由批次收尾时整批失败。"""
                try:
                    await self._record_wait_state(
                        parent_task_id, agent_id, delegation, outcome, round_id=round_id
                    )
                except RemoteBatchSnapshotWriteFailed as failure:
                    write_failures.append(failure)

            def removed_from_queue(slot: int, delegation: RemoteDelegation) -> MemberOutcome:
                """批次已收尾时还没发起的成员：归还在途、不发起、不写快照（上游 `removeBatch`）。

                返回值无人读取——批次已经把结论交出去了；给一个取消态只为不让成员协程以异常结束。
                """
                release_admission(slot)
                return MemberOutcome(
                    tool_call_id=delegation.tool_call_id, outcome=OUTCOME_CANCELED,
                    content="", error_code=CATEGORY_CANCELED,
                )

            async def run_one(slot: int, delegation: RemoteDelegation) -> MemberOutcome:
                if closed:
                    return removed_from_queue(slot, delegation)
                member_ctx = member_context_id(parent_context_id, delegation.agent_id)
                # **排队等配额，等不到就判过载**（上游 `RemoteInvocationDispatcher`：
                # 入队时记时刻，`expireQueued` 到点摘出、`nextDispatch` 出队时再核一次，
                # 两处都走 `failExpired`）。配额够用的成员这一步当场拿到，计时不起作用。
                #
                # **超时的成员不占配额、不发帧、不写运行中**：它从没被发起，
                # 上游对它也不 `reserve`。取消落在等待上时协程库的信号量会把
                # 已分给它的配额转给下一个等待者，不会漏掉一个配额。
                if self._budget_obj is not None:
                    # 共享预算路径（§4.7.2）：并发许可、队列上限、排队超时全经进程级共享预算；
                    # 「队列已满」按属主在 acquire 时判定（RemoteBudgetQueueFull）；实例停止只撤本属主排队项。
                    try:
                        await self._budget_obj.acquire(self._budget_owner)
                    except (
                        RemoteBudgetQueueFull, RemoteBudgetQueueWaitTimedOut, RemoteBudgetOwnerCancelled,
                    ) as refusal:
                        if closed:
                            return removed_from_queue(slot, delegation)
                        release_admission(slot)   # 未入队或已出队、不占在途
                        refused = self._budget_refusal(refusal, delegation)
                        await record(delegation, refused)
                        return refused
                    except asyncio.CancelledError:
                        # 排队时被撤销（宿主撤销批次，`gather` 撤下各成员）：预算已摘除本属主项，照常上抛。
                        release_admission(slot)
                        raise
                    if closed:
                        # 排队期间批次已收尾：拿到的许可让给下一个，本成员不发起。
                        self._budget_obj.release()
                        return removed_from_queue(slot, delegation)
                    running_slots.add(slot)
                else:
                    try:
                        await asyncio.wait_for(semaphore.acquire(), timeout=self._queue_timeout_s)
                    except TimeoutError:
                        if closed:
                            return removed_from_queue(slot, delegation)
                        _logger.warning(
                            "远端调用排队等待超时，判过载失败：tool_call_id=%s agent=%s（排队上限 %.3f 秒）",
                            delegation.tool_call_id, delegation.agent_id, self._queue_timeout_s,
                        )
                        release_admission(slot)   # 从队列摘出（上游 `expireQueued`），不再在途
                        expired = RemoteBatchAdmission.overloaded_for_queue_timeout(delegation)
                        await record(delegation, expired)
                        return expired
                    except BaseException:
                        # 排队时被撤销（宿主撤销批次，`gather` 撤下各成员）：从队列摘出，归还在途后照常上抛。
                        release_admission(slot)
                        raise
                    if closed:
                        # 排队期间批次已收尾（同批别的成员异常逃出）：拿到的名额让给下一个，本成员不发起。
                        semaphore.release()
                        return removed_from_queue(slot, delegation)
                    running_slots.add(slot)
                try:  # 已拿到配额：发起、计时、落定，结束时无论如何归还配额
                    # 成员的发起边界在这里发、不在批次入口发：深度超限、队列已满、
                    # 排队超时的成员都没有发起，
                    # 不该产生生命周期事件（`remote_batch.depth_exceeded` 同此，存量亦然）。
                    # 沿革见台账 NAR-0313。
                    if on_member_output is not None:
                        on_member_output(delegation, _lifecycle_start_chunk(delegation))
                    if seeded:
                        # 照上游 `RemoteInvocationDispatcher.reserve`：每个成员**真正发起时**
                        # 写 `startedAt` 与 `RUNNING`。首轮多成员批次在上面播种为排队，在这里转运行中；
                        # 单成员首轮批次没有快照，不写。**续轮成员不写**：它在快照上保持等输入直到落定
                        # （上游 `resumeWaitingBatch` 的排队、`reserve` 的运行中都只在内存批次对象上），
                        # 写成运行中，进程在续发途中一崩溃，新进程就看不到这个等待点。
                        await self._mark_running(
                            parent_task_id, agent_id, delegation.tool_call_id
                        )
                    # **计时用单调时钟**（§8.2.1）：墙上时钟受系统对时影响，
                    # 跨对时的一次调用可能算出负值或异常大的值。
                    final_outcome = await self._invoke_member(
                        delegation, member_ctx, on_member_output, cancel_signal
                    )
                    await record(delegation, final_outcome)
                    if (
                        final_outcome.error_code == CATEGORY_TIMEOUT
                        and self._store is not None
                        and member_count > 1
                    ):
                        # **本地超时补落定标志**：TIMED_OUT 状态与回灌值已由上面那次写入落盘
                        # （`_member_state_of` 把本地超时映射为 TIMED_OUT，续轮的单成员批次同样写到），
                        # 这里只在同一条目上补 `settled` 与完成时间，让之后的重登记不把它复活
                        # （见 `_finalize_local_timeout` 方法文档）。门槛 `member_count > 1`。
                        await self._finalize_local_timeout(
                            shadow_task_id(
                                parent_task_id=parent_task_id, agent_id=agent_id
                            ),
                            parent_task_id,
                            delegation.tool_call_id,
                        )
                    return final_outcome
                finally:
                    running_slots.discard(slot)
                    if self._budget_obj is not None:
                        self._budget_obj.release()
                    else:
                        semaphore.release()
                    release_admission(slot)   # 上游 `finish`：运行结束，归还在途

            # 续轮被掐断（宿主撤销或批次自身异常）时没有结果到达本地 Task：快照上的等待点从未被改写，
            # 仍是等输入，只需在 finally 里释放进程内认领，重试即可续上。
            member_tasks = {
                slot: asyncio.ensure_future(run_one(slot, d)) for slot, d in enumerate(accepted)
            }
            try:
                results = await asyncio.gather(*member_tasks.values())
            except BaseException:
                # **批次异常退出时撤销仍在排队的成员**（C32；照上游 `failBatch` 清掉该批次的排队项）：
                # `gather` 只把第一个异常抛上来、不撤销其余协程，排队等许可的成员会一直占着共享队列，
                # 直到排队超时，别的实例在此期间被误判为队列已满。已在运行的远端调用不撤销。
                waiting = [t for slot, t in member_tasks.items() if slot not in running_slots and not t.done()]
                for task in waiting:
                    task.cancel()
                await asyncio.gather(*waiting, return_exceptions=True)
                raise
            archived = {outcome.tool_call_id: outcome for outcome in results}
            # 队列已满的成员归档为**过载失败**（上游 `submit` 当场 `fail`），不是跳过：
            # 它作为该委托的结构化结果回灌本地智能体，参与屏障判定，不静默丢弃
            # （`CL-c243bd034a8f`：不得丢弃委托或静默改写结果）。
            overloaded = RemoteBatchAdmission.overloaded_for_queue_full(overflow)
            archived.update(overloaded)
            # **过载成员同样写进快照**：它的回灌值也是批次结果的一部分，
            # 同批有成员等输入时，续轮要把它和其他已落定成员一起回灌。
            for delegation in overflow:
                await record(delegation, overloaded[delegation.tool_call_id])
            if write_failures:
                # 全部成员落定后，有成员落态没写进快照即整批失败，照上游
                # `finishBatchIfSettled`（`resolveSettledBatch` 写快照抛出即
                # `completeExceptionally`）：继续回灌会留下缺成员的快照，
                # 下一次续接以半个批次恢复本地智能体。沿革见台账 NAR-0314。
                raise write_failures[0]
            return archived
        finally:
            # 只保留已取得并发槽、仍在运行的名额；尚未启动或仍在排队的在这里立即归还，照上游 removeBatch。
            # 排队协程之后拿到槽、超时或被撤销时仍会走自己的出口，幂等归还避免重复扣减。
            closed = True
            for slot in sorted(unreleased - running_slots):
                release_admission(slot)
            # 续轮认领随批次收尾释放（上游 `finishBatchIfSettled` 的 `removeBatch` 与 `failBatch`）。
            # 按认领标记删：认领已被还回、又被另一条续接重新认领时不动它。
            self._release_claims(parent_task_id, agent_id, members)
            # 复位到调用方进来时的那一份，不是置空——嵌套批次时置空会让外层丢上下文。
            reset_batch_context(token)

    # ── 批次跨轮快照 ────────────────────────────────────────────────

    async def _resolve_batch_id(self, parent_task_id: str, agent_id: str) -> str:
        """定出本轮批次标识：续轮取回、首轮生成并存下。

        多成员发起前调用；单成员在 `_write_snapshot` 随第一次既有写入生成并持久化。
        """
        if self._store is None:
            _logger.warning(
                "批次未注入任务存储：批次标识无法跨轮保持，"
                "续轮将重新派生成员会话标识、远端会话对不上（父任务=%s）",
                parent_task_id,
            )
            return uuid.uuid4().hex
        existing = await self._load_batch_id(parent_task_id, agent_id)
        if existing:
            return existing
        fresh = uuid.uuid4().hex
        await self._save_batch_id(parent_task_id, agent_id, fresh)
        return fresh

    async def _seed_queued_members(
        self,
        task_id: str,
        parent_task_id: str,
        delegations: list[RemoteDelegation],
    ) -> None:
        """一次性把本轮 accepted 成员标为 QUEUED（Feat-Func-019b §5.2）。

        **调用方必须已持有 `task_id` 的快照锁**——本方法自身不加锁，是一次读改写，
        与 `register_member`/`claim_callback` 争用同一份快照。

        **已推进过的既有条目不倒退成 QUEUED**：跨轮重跑同一批成员时（例如
        `test_batch_id_survives_across_rounds` 的两轮同成员场景），已经拿到远端标识
        进入 RUNNING、或已经落定的条目必须原样保留——本次批量写只负责把"这一轮
        还没被任何调度写入触及过"的成员置成 QUEUED，不做别的判断。判据是
        `settled` 或既有 `state` 非空，二者任一为真即视为已推进、跳过。
        """
        # **读失败不当成「没有影子」**：那样会新建一个空影子保存回去，覆盖原快照里的批次标识、
        # 其他成员条目与等待点。这一次写入纯属诊断，读失败与下面的写失败同样处置：记日志、
        # 跳过本次写入、原快照不动、批次调度照常进行。
        try:
            task = await self._store.get(task_id, self._call_context())
        except Exception:  # noqa: BLE001  诊断写入读不到快照：跳过，不覆盖原快照
            _logger.error(
                "QUEUED 批量写入读快照失败，跳过本次诊断写入、原快照不动，批次调度照常进行：%s",
                task_id, exc_info=True,
            )
            return
        if task is None:
            task = self._new_shadow(task_id)
            if task is None:
                return
        snapshot = dict(self._snapshot_of(task))
        entries = self._member_entries(snapshot)
        by_call = {entry.tool_call_id: entry for entry in entries}
        touched = {d.tool_call_id for d in delegations}
        now = _now_iso()

        updated: list[BatchMemberEntry] = []
        for entry in entries:
            if entry.tool_call_id in touched and not (entry.settled or entry.state):
                updated.append(replace(entry, state=MEMBER_STATE_QUEUED, queued_at=now))
            else:
                updated.append(entry)
        for delegation in delegations:
            if delegation.tool_call_id not in by_call:
                updated.append(
                    BatchMemberEntry(
                        tool_call_id=delegation.tool_call_id,
                        agent_id=delegation.agent_id,
                        state=MEMBER_STATE_QUEUED,
                        queued_at=now,
                    )
                )

        snapshot[_MEMBERS_KEY] = [e.to_dict() for e in updated]
        snapshot.setdefault("parentTaskId", parent_task_id)
        self._write_snapshot(task, snapshot)
        # **瞬时存储故障不应打断整批调度**：这是发起并发调度**之前**的最后一步，
        # 异常原样抛出会让 `run_batch` 在任何成员被真的发起之前整体失败——
        # 而这一次写入纯属诊断（QUEUED 只供运维排查，不参与结算），
        # 不该用它来决定"这批还发不发得起来"——读失败同样处置（见上）。
        try:
            await self._store.save(task, self._call_context())
        except Exception:  # noqa: BLE001  诊断写入失败不应打断批次调度
            _logger.warning(
                "QUEUED 批量写入落盘失败，跳过本次诊断快照、批次调度照常进行：%s",
                task_id, exc_info=True,
            )

    async def _finalize_local_timeout(
        self, task_id: str, parent_task_id: str, tool_call_id: str
    ) -> None:
        """本地判定超时的成员：在原条目上补落定标志、TIMED_OUT 与完成时间。

        TIMED_OUT 的落态与回灌值已由调用方 `run_one` 经 `_record_wait_state` 写下；本方法补
        `settled`，`_register_member_locked` 据它不让已落定的成员因重登记而复活。本地超时只来自
        `member_caller.py` 捕获的本地超时，回调路径没有按错误码判超时的分支（照上游 Java）。

        不覆盖已落定的条目：迟到的 `claim_callback` 或别的并发路径先落定时，先到者定局。
        在原条目上改：目标、工具名、节点标识、轮次标识与回灌值都要留着，续轮靠它补齐同批结果
        （上游 `applyOutcome` 记 `TIMED_OUT` 与 `REMOTE_TIMEOUT`，快照照 `toolResult` 存结果）；
        取不到既有条目（快照写入失败）时才新建只带标识的条目。只处理本地超时这一种。
        沿革见台账 NAR-0315。
        """
        async with self._snapshot_lock(task_id):
            # 读失败不当成「没有影子」（同 `_seed_queued_members`）：诊断写入，与下面的写失败同样处置，
            # 记日志、跳过、原快照不动——超时的落态与回灌值已由 `_record_wait_state` 写下。
            try:
                task = await self._store.get(task_id, self._call_context())
            except Exception:  # noqa: BLE001  诊断写入读不到快照：跳过，不覆盖原快照
                _logger.error(
                    "本地超时补落定读快照失败，跳过、原快照不动：任务=%s 委托=%s",
                    task_id, tool_call_id, exc_info=True,
                )
                return
            if task is None:
                task = self._new_shadow(task_id)
                if task is None:
                    return
            snapshot = dict(self._snapshot_of(task))
            entries = self._member_entries(snapshot)
            previous = next(
                (e for e in entries if e.tool_call_id == tool_call_id), None
            )
            if previous is not None and previous.settled:
                return  # 已被别的路径落定，不覆盖（先到者定局）
            entries = [e for e in entries if e.tool_call_id != tool_call_id]
            # 在原条目上改、不重建：重建会丢掉轮次标识与刚写下的回灌值，续轮补不齐同批结果。
            # 沿革见台账 NAR-0316。
            base = previous or BatchMemberEntry(tool_call_id=tool_call_id)
            entries.append(
                replace(
                    base,
                    settled=True,
                    state=MEMBER_STATE_TIMED_OUT,
                    completed_at=_now_iso(),
                )
            )
            snapshot[_MEMBERS_KEY] = [e.to_dict() for e in entries]
            snapshot.setdefault("parentTaskId", parent_task_id)
            self._write_snapshot(task, snapshot)
            # 同 `_seed_queued_members`：诊断落盘失败不应让一次已经算出的、
            # 真实发生过的超时结果因为存储的瞬时故障而抛出异常。
            try:
                await self._store.save(task, self._call_context())
            except Exception:  # noqa: BLE001  诊断写入失败不应打断成员结果的返回
                _logger.warning(
                    "本地超时诊断落盘失败：任务=%s 委托=%s", task_id, tool_call_id,
                    exc_info=True,
                )

    @staticmethod
    def _accepts_output_hook(caller: Any) -> bool:
        """调用器的调用形态是否接受中间输出转发钩子。

        按签名判，不靠试调再捕异常——试调的异常会与成员真实失败混在一起。
        """
        import inspect  # noqa: PLC0415

        try:
            parameters = inspect.signature(caller).parameters
        except (TypeError, ValueError):  # 取不到签名就当不支持，转发静默关闭
            return False
        if "on_output" in parameters:
            return True
        return any(p.kind is p.VAR_KEYWORD for p in parameters.values())

    @staticmethod
    def _accepts_cancel_signal(caller: Any) -> bool:
        """调用器的调用形态是否接受协作式取消标志。

        与 `_accepts_output_hook` 同法按签名判，但**用途相反**：那个判出来是决定
        传不传（可选能力），这个判出来是决定装不装得上（必需契约）。

        取不到签名时**判为不接受**。这一条与转发钩子的处理相反——那里取不到签名
        就关掉可选能力、继续跑；这里取不到签名说明无从确认必需契约，
        放行等于把校验退化成「只拦得住签名读得出来的那些」。
        """
        import inspect  # noqa: PLC0415

        try:
            parameters = inspect.signature(caller).parameters
        except (TypeError, ValueError):
            return False
        # 只认显式声明，`**kwargs` 不算，与 `_accepts_output_hook` 相反：可选能力宽松的代价只是
        # 少几帧过程输出；必需契约宽松等于放行无法证明自己处理了取消的实现，取消会静默失效、
        # 对外落成 `done` 加半截文本。`**kwargs` 只说明不会因多一个参数而抛，不说明会看它。
        # 沿革见台账 NAR-0317。
        return "cancel_signal" in parameters

    @property
    def member_caller(self) -> Any:
        """装配层读取已回填的成员调用器（批二挂载传播副索引/轮次查询的公开入口）。

        门禁 G.CLS.11：装配层不再经 `_caller` 私有面访问。
        """
        return self._caller

    def attach_caller(self, caller: Any) -> None:
        """回填单成员调用器。

        调用器与本执行器互相引用，故装配分两步：先建本执行器，再建调用器并回填。只在装配期调用，
        运行期换调用器会让在途批次的两半来自不同实现。

        装配期按签名判两件事，判法相同、处置相反：

        | | 是什么 | 判出「不支持」时 |
        |---|---|---|
        | `on_output` | 可选能力（中间输出转发） | 关掉它、记日志、继续跑 |
        | `cancel_signal` | 必需契约（协作式取消） | **当场抛**，装配失败 |

        转发钩子缺了只少几帧过程输出；取消标志缺了，取消的成员会被归结为完成、半截内容当完整答复
        送出。可选能力不无条件传：那会让既有调用器以类型错误失败、被成员失败隔离吞成笼统的失败；
        必需契约正因运行期失败会被这道兜底吞掉，才在装配期拦下。沿革见台账 NAR-0318。
        """
        # **必需契约在装配期校验，不留到运行期**：`cancel_signal` 不是可选能力，
        # 调用器不接受它时每个成员都会以 `TypeError` 失败，而那个异常会被下方的
        # 「成员失败隔离」吞成一个笼统的失败结果——宿主看到的是「某个成员失败了」，
        # 不是「装配错了」。装配期抛出，错误落在真正的原因上。
        if not self._accepts_cancel_signal(caller):
            raise TypeError(
                f"单成员调用器 {type(caller).__name__} 不接受 `cancel_signal` 参数："
                "它是端口 `agent_runtime/ports/remote_batch.py` 必须保证清单里的必需项，"
                "缺失会让协作式取消静默失能——取消的成员被归结为完成态，"
                "半截内容当完整答复上对外面。"
            )
        self._caller_forwards = self._accepts_output_hook(caller)
        if not self._caller_forwards:
            _logger.info(
                "单成员调用器不接受中间输出转发钩子（%s）：远端成员的过程输出不会上抛父流。"
                "这是可选能力，其余功能不受影响。",
                type(caller).__name__,
            )
        self._caller = caller

    async def on_member_remote_id(self, tool_call_id: str, remote_task_id: str, *, member_agent_id: str = "") -> None:
        """标识观察者的落点：把成员登记进当前批次的快照（§3.4.3）。

        父任务标识从批次上下文取，目标标识由关键字 `member_agent_id` 传入。
        上下文为空说明没有经过 `run_batch`，此时不登记，避免建出无主的快照。经 `run_batch`
        的单成员批次上下文不为空，本方法照样登记：条目直接是 `state=RUNNING`、`queued_at`
        为空（单成员批次只跳过 `_seed_queued_members` 的 QUEUED 批量写入）；
        落定时的状态与回灌值由 `_record_wait_state` 写入。沿革见台账 NAR-0319。
        """
        context = current_batch_context()
        parent_task_id = context.get("parent_task_id", "")
        agent_id = context.get("agent_id", "")
        if not parent_task_id:
            return
        await self.register_member(
            parent_task_id=parent_task_id,
            agent_id=agent_id,
            tool_call_id=tool_call_id,
            remote_task_id=remote_task_id,
            member_agent_id=member_agent_id,
        )

    async def register_member(
        self,
        *,
        parent_task_id: str,
        agent_id: str,
        tool_call_id: str,
        remote_task_id: str,
        started_at: str = "",
        member_agent_id: str = "",
    ) -> Optional[Any]:
        """把一个成员的远端任务标识登记进批次快照，并**反查早到回调表**。

        返回：命中的早到回调载荷；无命中返回 None。

        **这是认领链路的起点**：远端任务标识不落进快照，`claim_callback` 永远匹配不到。
        标识由远端在受理时分配，故本方法在调用发起后、拿到标识时调用。

        **登记即反查**（§4.8.2）：回调可能早于本次登记到达。不查，早到表就只进不出，
        而那个回调对应的成员会一直等到调用超时。

        参数 `started_at`：本次登记对应的 RUNNING 墙上时钟时间戳（诊断字段，
        Feat-Func-019b §5.2）。**不传则本方法在锁内取当下时刻**——这是对既定实现方案的
        一处偏离，理由见下方「为什么时间戳在这里取，不由调用方传入」。

        ## 为什么时间戳在这里取，不由调用方传入

        原方案设想在 `run_one` 里紧邻 `started = time.monotonic()` 取一个墙上时钟戳，
        经调用链传给本方法。但 `run_one` 并不直接调用 `register_member`——真正的调用方
        是 `RemoteMemberCaller` 经 `on_remote_task_id` 回调（`bootstrap/remote_wiring.py`
        的 `_register`），那个观察者的签名**刻意保持两参加一个仅限关键字参数**
        `(tool_call_id, remote_task_id, *, member_agent_id="")`（见 `_batch_context` 属性
        上方的注释：追加仅限关键字参数，装配点才不必为每个成员各建一个闭包），
        这里不是它的调用点，不要为了时间戳去改这个签名。
        改这个签名去多传一个时间戳，等于改单成员调用器的既有契约——这与本次改动
        「格外保守、不碰结算与既有调用契约」的前提冲突。用协程上下文变量传也不行：
        `test_agent_event_wiring.py` 的 `TestBatchContextSharedModule` 明确钉住
        「本文件不得出现自定义 `contextvars.ContextVar`」。

        故改为：登记本身就是"拿到远端标识"这件事的信号，而"拿到远端标识"与"远端
        已受理、进入 RUNNING"在语义上是同一时刻——直接在锁内取当下时刻，语义等价，
        且不改变任何既有签名。`started_at` 形参保留给判据按需注入固定值。
        """
        if not remote_task_id or not tool_call_id:
            return None
        if self._store is None:
            _logger.warning(
                "未注入任务存储，成员的远端任务标识无法落盘：回调将无法认领"
                "（父任务=%s 委托=%s）", parent_task_id, tool_call_id,
            )
            return None

        task_id = shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id)
        # **读改写必须在同一把锁内**：读与写之间有 await，不加锁则同批成员互相覆盖。
        async with self._snapshot_lock(task_id):
            await self._register_member_locked(
                task_id, parent_task_id, tool_call_id, remote_task_id,
                started_at=started_at or _now_iso(),
                member_agent_id=member_agent_id,
            )
        # 早到回调的认领在锁外：它要对同一份快照再做读改写，`asyncio.Lock` 不可重入，放在锁内会
        # 死锁；认领自己重新取锁并重读快照，看到的必是本次登记之后的状态。沿革见台账 NAR-0320。
        early = self.take_early_callback(remote_task_id)
        if early is not None:
            _logger.info(
                "登记成员时命中早到回调，立刻认领：远端任务=%s 委托=%s",
                remote_task_id, tool_call_id,
            )
            try:
                claimed = await self._claim_from_shadows(remote_task_id, early)
            except _ShadowReadFailed:
                # 认领时重读快照失败：快照没动，把回调放回早到表，状态与尝试认领之前相同。
                self._remember_early(remote_task_id, early)
                _logger.error(
                    "认领早到回调时读快照失败，回调放回早到表、快照不动：远端任务=%s 委托=%s",
                    remote_task_id, tool_call_id, exc_info=True,
                )
            else:
                if not claimed:
                    # 补拉失败（如 GetTask 瞬时错误）：放回早到表，后续登记可重放。
                    self._remember_early(remote_task_id, early)
                    _logger.warning(
                        "认领早到回调未成功，回调放回早到表：远端任务=%s 委托=%s",
                        remote_task_id, tool_call_id,
                    )
        return early

    async def _register_member_locked(
        self,
        task_id: str,
        parent_task_id: str,
        tool_call_id: str,
        remote_task_id: str,
        *,
        started_at: str = "",
        member_agent_id: str = "",
    ) -> Optional[Any]:
        # **读失败原样上抛，不当成「没有影子」**：那样会新建一个空影子保存回去，覆盖原快照里的
        # 批次标识、其他成员条目与仍在等的等待点。与下面的写失败同样处置——单成员调用件的
        # `_notify_remote_task_id` 记告警、调用照常，原快照不动。
        task = await self._store.get(task_id, self._call_context())
        if task is None:
            task = self._new_shadow(task_id)
            if task is None:
                return None
        snapshot = dict(self._snapshot_of(task))
        entries = self._member_entries(snapshot)
        # 按委托关联键去重：同一成员重试时更新其远端标识，不追加第二条
        previous = next((e for e in entries if e.tool_call_id == tool_call_id), None)
        entries = [e for e in entries if e.tool_call_id != tool_call_id]
        entry = BatchMemberEntry(
            tool_call_id=tool_call_id,
            agent_id=previous.agent_id if previous is not None else member_agent_id,
            remote_task_id=remote_task_id,
            # 进入 RUNNING（Feat-Func-019b §5.2）。**继承 `previous.queued_at`**——
            # 它是批量 QUEUED 写入（`_seed_queued_members`）留下的，这里重建整条
            # `BatchMemberEntry` 时不带上就会被这次读改写抹掉。
            state=MEMBER_STATE_RUNNING,
            started_at=started_at or _now_iso(),
            queued_at=previous.queued_at if previous is not None else "",
        )
        if previous is not None:
            # 重登记继承续轮所需的身份与状态：目标、工具名、节点标识用于下一次续接重建委派；
            # 调度状态继承（登记不是状态转移的写入点，续轮重登记时成员在快照上仍是等输入，
            # 改成运行中则进程在续发途中崩溃后等待点续不上）；轮次标识继承（续轮据它补齐同批结果）；
            # 要求输入时的提示继承（续发被撤销后等待点仍在，提示不应退回上游缺省提示；
            # 上游 `captureRemoteTaskId` 只改内存里的远端标识，快照上的 `inputPrompt`
            # 直到落定才重写）。沿革见台账 NAR-0321。
            entry = replace(
                entry,
                tool_name=previous.tool_name,
                node_id=previous.node_id,
                state=previous.state,
                round_id=previous.round_id,
                input_prompt=previous.input_prompt,
                # **片段同样继承**：续轮投递据它带回首轮委派的片段（待修清单 N60），重登记抹掉它，
                # 这一轮之后的续轮就不带片段了。
                parts=previous.parts,
            )
        if previous is not None and previous.settled:
            # 已落定的成员不因重登记而复活：置回未落定会让远端重投的不同终态改写已结算的结果。
            # 调度状态与三个时间戳同样继承，终态不退回 RUNNING；旧格式条目（`settled=True`
            # 而无 `state`）按「不确定归失败」处理。已知边界：这类条目的 `completed_at` 为空、
            # 归 FAILED 后照样为空，任一新写入路径触及时整条替换，不在此回填。
            # 结局三字段的保留见下方 `state != RUNNING` 块。沿革见台账 NAR-0322。
            entry = replace(
                entry,
                settled=True,
                callback=previous.callback,
                has_callback=previous.has_callback,
                state=previous.state or MEMBER_STATE_FAILED,
                started_at=previous.started_at or entry.started_at,
                completed_at=previous.completed_at,
            )
        if previous is not None and previous.state != MEMBER_STATE_RUNNING:
            # 凡非运行态（含同步完成而未置 settled 的），重登记都保留结局三字段，照 Java
            # `captureRemoteTaskId` 只在「批次未落定且成员 RUNNING」时改 `remoteTaskId`；条件不看
            # settled。构造器对非 COMPLETED 会把 response_metadata 归一为空，继承安全。
            # 沿革见台账 NAR-0323。
            entry = replace(
                entry,
                result=previous.result,
                has_result=previous.has_result,
                response_metadata=previous.response_metadata,
            )
        entries.append(entry)
        snapshot[_MEMBERS_KEY] = [e.to_dict() for e in entries]
        snapshot.setdefault("parentTaskId", parent_task_id)
        self._write_snapshot(task, snapshot)
        await self._store.save(task, self._call_context())
        return None

    # ── 续轮：续接远端等待点 ────────────────────────────────────────

    async def waiting_member(
        self,
        *,
        parent_task_id: str,
        agent_id: str,
        tool_call_id: str,
        targeted_inputs: Optional[Mapping[str, str]] = None,
    ) -> "tuple[RemoteDelegation, ...] | ReadyBatchResume | RemoteContinuationRejected | None":
        """判本轮续接是否指向远端等待点，或指向一个已全部落定、影子还在的批次（端口 `waiting_member` 的四种答复）。

        读 `_record_wait_state` 写进快照的成员条目，对齐上游 `RemoteInvocationBatchCoordinator` 的
        `resume` 与 `resumeWaitingBatch`：无定向输入时等输入的成员恰好一个就自动定向、否则拒绝；
        有定向输入时逐个核对目标（不在批次里、不在等输入各拒），全部通过才登记进进程内活动表，
        冲突即拒绝。

        没有成员在等输入时，看影子里最近写入的批次是否已全部落定（上游 `resume` 前两支与
        `resumeReadyBatch`）：

        | 情形 | 本轮不带定向输入 | 本轮带定向输入 |
        |---|---|---|
        | 没有影子任务（或缺父任务标识、未注入存储） | `None`，交本地 | `REMOTE_BATCH_PARENT_MISMATCH` |
        | 批次已全部落定，目标都是批次成员 | 锚点为空或是批次成员：`ReadyBatchResume`；否则 `None`，交本地 | `ReadyBatchResume` |
        | 批次已全部落定，某个目标不是批次成员 | 同上 | `REMOTE_TOOL_INPUT_TARGET_UNKNOWN: <委托关联键>` |
        | 批次还有成员在排队或运行中 | `None`，交本地 | 目标不是批次成员即 `TARGET_UNKNOWN`，否则 `REMOTE_BATCH_PARENT_MISMATCH` |

        - 第一行照上游（`Feat-Func-019` §11.2：不把跨 Task 或陈旧输入当新一轮普通请求）；
          `complete_resume` 删影子后，带定向输入的续接一律落进这一行。
        - 第二、三行即上游 `READY_TO_RESUME` 的 `resumeReadyBatch`：不调远端成员，
          编排层以快照里同一份结果重新恢复本地智能体（`Feat-Func-019`「不重新调用已完成的远端成
          员」），本轮文本不用。不带定向输入时另看锚点：锚点是本地智能体自己的中断时交本地，
          因本仓的快照可能活过一个新轮次。
        - 第四行没有上游对应（上游影子只有等输入与待恢复两态）。
        - 答拒绝码或 `ReadyBatchResume` 的情形不交本地，
          否则客户端回应远端的输入会被当成本地续接输入。
        - 端侧工具的续接不到这里：编排层先分流（上游 `tryResumePending` 先问
          `isClientToolResume`），否则会按上表被错拒为 `REMOTE_BATCH_PARENT_MISMATCH`。

        与上游的形态差异：影子没有「等输入」「待恢复」两态，按成员条目判；在途认领先于目标核对，
        一律报 `REMOTE_BATCH_ALREADY_ACTIVE`（先核对目标会让被回调改掉等输入态的成员落进「没有等输
        入」那几行），两种次序都不推进成员，差别只在拒绝码。

        认领只记在进程内、不改写快照（照上游 `resumeWaitingBatch` 只改内存批次，`activeByParent` 为
        实例字段）：进程崩溃后认领消失，新进程照常续上；同进程的第二条续接由 `_resume_claims` 拦下；
        一次选中多个成员时共用一条认领与一个认领标记。返回的委派不带调用输入，由编排层填入。
        沿革见台账 NAR-0324。
        """
        targets = dict(targeted_inputs or {})
        if not parent_task_id or self._store is None:
            return self._no_batch_to_resume(targets)
        task_id = shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id)
        async with self._snapshot_lock(task_id):
            held = self._resume_claims.get(task_id)
            if held is not None:
                # **先认进程内认领，与锚点无关**：锚点为空、指向别处，或被占着的成员已被回调改掉
                # 等输入态时一样拒——只要同批有成员正被续接推进，第二条续接就不得推进这个批次
                # （`CL-c9a64a25cfd9`：同一等待点只被一条合法续接推进一次）。定向续轮只回应了部分成员、
                # 其余成员仍在等输入时同样拒：再认领它们就是同一父任务上的第二个活动批次
                # （上游 `registerBatch` 同拒）。
                # 对外正文照上游 `registerBatch` 的异常原文 `REMOTE_BATCH_ALREADY_ACTIVE: <父任务标识>`，
                # 哪个等待点被占着只进日志。
                _logger.warning(
                    "等待点 %s 正被另一条续接推进，本条续接拒绝：父任务=%s",
                    "、".join(held[0]), parent_task_id,
                )
                return RemoteContinuationRejected(code=REMOTE_BATCH_ALREADY_ACTIVE, message=parent_task_id)
            # **读失败原样上抛，不当成「没有影子」**：在这里当成没有影子，就是把续接静默交给
            # 本地智能体。异常由编排层投成可区分的错误帧。
            task = await self._store.get(task_id, self._call_context())
            if task is None:
                return self._no_batch_to_resume(targets)
            snapshot = self._snapshot_of(task)
            entries = self._member_entries(snapshot)
            waiting = [e for e in entries if e.state == MEMBER_STATE_INPUT_REQUIRED]
            if not waiting:
                # 锚点指向的成员在快照上停在排队或运行中：本层早先的版本把续轮认领写进快照，
                # 这一支只为那种快照保留；当前版本的续轮认领不改写快照，走不到这里。
                anchor = next(
                    (e for e in entries if tool_call_id and e.tool_call_id == tool_call_id), None
                )
                if anchor is not None and anchor.state in (MEMBER_STATE_RUNNING, MEMBER_STATE_QUEUED):
                    _logger.warning(
                        "等待点 %s 已被另一条续接推进，本条续接拒绝：父任务=%s", tool_call_id, parent_task_id
                    )
                    return RemoteContinuationRejected(
                        code=REMOTE_BATCH_ALREADY_ACTIVE, message=parent_task_id
                    )
                ready = self._ready_batch(entries)
                if ready and self._ready_covers_request(ready, targets, tool_call_id):
                    if all(target in {e.tool_call_id for e in ready} for target in targets):
                        _logger.info(
                            "批次成员已全部落定、影子还在，以快照里的结果重新恢复本地智能体，不调远端：父任务=%s 成员=%s",
                            parent_task_id, "、".join(e.tool_call_id for e in ready),
                        )
                        return ReadyBatchResume(
                            results=tuple(self._settled_result(e) for e in ready),
                            # 影子里存的原请求（上游 `continuationRequest`）：自动续跑据它恢复身份、流式标记与消息。
                            request=_continuation_request(snapshot.get(_REQUEST_FIELD), parent_task_id),
                        )
                    return self._settled_batch_rejection(ready, targets)
                return self._settled_batch_rejection(entries, targets)
            selection = self._select_members(entries, waiting, targets)
            if isinstance(selection, RemoteContinuationRejected):
                return selection
            invalid = next((m for m in selection if not m.remote_task_id or not m.agent_id), None)
            if invalid is not None:
                return RemoteContinuationRejected(
                    code=REMOTE_BATCH_MEMBER_INVALID,
                    message=f"等输入的成员 {invalid.tool_call_id} 缺远端任务标识或目标智能体，无法续发",
                )
            selected_ids = {m.tool_call_id for m in selection}
            claim_token = uuid.uuid4().hex
            self._resume_claims[task_id] = (tuple(m.tool_call_id for m in selection), claim_token)
        siblings = self._settled_siblings(entries, selected_ids)
        still_waiting = self._waiting_siblings(entries, selected_ids)
        return tuple(
            RemoteDelegation(
                tool_call_id=member.tool_call_id,
                agent_id=member.agent_id,
                tool_name=member.tool_name,
                node_id=member.node_id,
                remote_task_id=member.remote_task_id,
                batch_siblings=siblings,
                claim_token=claim_token,
                waiting_siblings=still_waiting,
                # **续轮投递带回首轮委派的片段**（待修清单 N60）：上游 `restore` 从快照读回成员的
                # `parts`，续轮 `new RemoteCall(..., member.parts)` 原样带给远端；只带文本会丢失
                # 文件片段。沿革见台账 NAR-0325。
                parts=_decoded_parts(member.parts),
            )
            for member in selection
        )

    @staticmethod
    def _no_batch_to_resume(targets: Mapping[str, str]) -> Optional[RemoteContinuationRejected]:
        """没有可续的远端批次：不带定向输入即交本地（`None`），带了即拒（见 `waiting_member` 的判定表）。

        正文为空，对外正文就是码本身——上游 `IllegalArgumentException("REMOTE_BATCH_PARENT_MISMATCH")`。
        """
        if not targets:
            return None
        return RemoteContinuationRejected(code=REMOTE_BATCH_PARENT_MISMATCH, message="")

    @staticmethod
    def _ready_covers_request(
        ready: list[BatchMemberEntry], targets: Mapping[str, str], tool_call_id: str
    ) -> bool:
        """已落定的批次是否对得上本轮续接：带定向输入、没给锚点，或锚点就在这个批次里。"""
        return bool(targets) or not tool_call_id or any(e.tool_call_id == tool_call_id for e in ready)

    @staticmethod
    def _ready_batch(entries: list[BatchMemberEntry]) -> list[BatchMemberEntry]:
        """影子里最近写入的那个批次，它的成员已全部落定时返回这些成员，否则返回空列表。

        **「最近写入的那个批次」按最后一个条目的轮次标识圈定**：成员条目每次落态写入都挪到末尾，
        最后一个条目属于最近跑过的批次；轮次标识为空（单成员批次）时就是它自己。影子按父任务与智能体
        定位，本地智能体续跑被取消、抛错或产出错误帧后又开了新批次时，早先批次的条目会留在同一份影子里，不圈定会把
        它们的结果一并回灌（与 `_settled_siblings` 同一个理由）。**落定**：完成、失败或超时态且带回灌值
        （上游 `READY_TO_RESUME` 的影子里每个成员都有 `result`）；有成员在排队、运行中或缺回灌值都不算。
        """
        if not entries:
            return []
        last = entries[-1]
        batch = [e for e in entries if e.round_id == last.round_id] if last.round_id else [last]
        settled = all(
            e.has_result and e.state in (MEMBER_STATE_COMPLETED, MEMBER_STATE_FAILED, MEMBER_STATE_TIMED_OUT)
            for e in batch
        )
        return batch if settled else []

    @staticmethod
    def _settled_result(entry: BatchMemberEntry) -> SettledSibling:
        """已落定成员在快照里的回灌值，形态与续轮补齐同批结果时相同（见 `_settled_siblings`）。"""
        value = entry.result if isinstance(entry.result, (str, dict)) else str(entry.result)
        # Feat-Func-001b §4.5.1：显式取自条目的元数据；条目非完成态时其元数据构造期已归一为空，
        # 元数据从条目直接取，无额外归一步骤（`SettledSibling` 透传条目的 response_metadata）。
        return SettledSibling(
            tool_call_id=entry.tool_call_id,
            node_id=entry.node_id,
            value=value,
            response_metadata=entry.response_metadata,
        )

    @classmethod
    def _settled_batch_rejection(
        cls, entries: list[BatchMemberEntry], targets: Mapping[str, str]
    ) -> Optional[RemoteContinuationRejected]:
        """有影子而没有成员在等输入、又不以批次结果恢复本地智能体时的判定（`waiting_member` 判定表）。

        按定向输入的顺序找第一个不是批次成员的目标，照上游 `resumeReadyBatch` 拒
        `REMOTE_TOOL_INPUT_TARGET_UNKNOWN`，正文为该目标的委托关联键；目标都是批次成员时
        拒 `REMOTE_BATCH_PARENT_MISMATCH`（批次还有成员在排队或运行中，没有可续的远端等待点、也不能以
        批次结果恢复本地智能体）。不带定向输入时交本地。
        """
        if not targets:
            return None
        members = {entry.tool_call_id for entry in entries}
        unknown = next((target for target in targets if target not in members), None)
        if unknown is not None:
            return RemoteContinuationRejected(code=REMOTE_TOOL_INPUT_TARGET_UNKNOWN, message=unknown)
        return cls._no_batch_to_resume(targets)

    @staticmethod
    def _select_members(
        entries: list[BatchMemberEntry],
        waiting: list[BatchMemberEntry],
        targets: dict[str, str],
    ) -> "list[BatchMemberEntry] | RemoteContinuationRejected":
        """按上游 `resumeWaitingBatch` 挑出本轮续发的成员；不能续发时给拒绝结论。

        - 没有定向输入：等输入的成员恰好一个即选它，否则拒（`REMOTE_TOOL_INPUT_TARGET_REQUIRED`，
          正文就是码本身，上游原文；几个成员在等只进日志）——屏障只看得到被续发的那一个，
          会以半个批次恢复本地智能体；
        - 有定向输入：按定向输入的顺序逐个核对，目标不在批次里拒 `REMOTE_TOOL_INPUT_TARGET_UNKNOWN`、
          目标不在等输入拒 `REMOTE_TOOL_INPUT_STATE_CONFLICT`，正文为「码: 委托关联键」（上游原文）。
          **第一个不合法的目标即拒绝整条续接，一个都不选**：上游核对全部目标之后才改成员状态。

        选中的成员按定向输入的顺序排列——上游 L2 `Feat-Func-019` §6.3 第 6 条：
        定向续轮按各委托关联键首次出现的顺序进入本轮调度。
        """
        if not targets:
            if len(waiting) != 1:
                _logger.warning("%d 个远端成员在等输入，续轮未指明回应哪一个，本条续接拒绝", len(waiting))
                return RemoteContinuationRejected(code=REMOTE_TOOL_INPUT_TARGET_REQUIRED, message="")
            return [waiting[0]]
        by_id = {entry.tool_call_id: entry for entry in entries}
        selected: list[BatchMemberEntry] = []
        for target in targets:
            member = by_id.get(target)
            if member is None:
                return RemoteContinuationRejected(code=REMOTE_TOOL_INPUT_TARGET_UNKNOWN, message=target)
            if member.state != MEMBER_STATE_INPUT_REQUIRED:
                return RemoteContinuationRejected(code=REMOTE_TOOL_INPUT_STATE_CONFLICT, message=target)
            selected.append(member)
        return selected

    async def _mark_running(
        self, parent_task_id: str, agent_id: str, tool_call_id: str
    ) -> None:
        """成员真正发起时由排队转运行中，并写开始时间（上游 `RemoteInvocationDispatcher.reserve`）。

        **只动排队的那一条**：已被还回、已落定或已在运行中时不动。写失败记错误日志不抛——
        它只是诊断状态的推进，不能因为存储故障阻断一次真实的远端调用；但读者会看到成员
        停在排队，故写明后果。
        """
        if not parent_task_id or self._store is None:
            return
        task_id = shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id)
        try:
            async with self._snapshot_lock(task_id):
                task = await self._store.get(task_id, self._call_context())
                if task is None:
                    return
                snapshot = dict(self._snapshot_of(task))
                entries = self._member_entries(snapshot)
                target = next((e for e in entries if e.tool_call_id == tool_call_id), None)
                if target is None or target.state != MEMBER_STATE_QUEUED:
                    return
                snapshot[_MEMBERS_KEY] = [
                    (replace(e, state=MEMBER_STATE_RUNNING, started_at=_now_iso())
                     if e is target else e).to_dict()
                    for e in entries
                ]
                self._write_snapshot(task, snapshot)
                await self._store.save(task, self._call_context())
        except Exception:  # noqa: BLE001  见方法文档：诊断推进不阻断调用
            _logger.error(
                "成员转运行中写入失败，快照里该成员将停在排队：任务=%s 委托=%s",
                task_id, tool_call_id, exc_info=True,
            )

    @staticmethod
    def _batch_rounds(entries: list[BatchMemberEntry], selected_ids: set[str]) -> set[str]:
        """本轮续发的成员所属的首轮批次（轮次标识）。条目没有轮次标识（旧快照）时为空集。"""
        return {e.round_id for e in entries if e.tool_call_id in selected_ids and e.round_id}

    @classmethod
    def _settled_siblings(
        cls, entries: list[BatchMemberEntry], selected_ids: set[str]
    ) -> tuple[SettledSibling, ...]:
        """同一首轮批次里、除本轮续发的成员外已落定且带回灌值的成员。

        按轮次标识圈定「同批」：影子在本地续跑未正常结束时不删，后续批次的条目会累积进同一份影子，
        不圈定会带进更早批次的结果。条目没有轮次标识（旧快照）时不补齐。沿革见台账 NAR-0326。
        """
        rounds = cls._batch_rounds(entries, selected_ids)
        siblings: list[SettledSibling] = []
        for entry in entries:
            if entry.tool_call_id in selected_ids or entry.round_id not in rounds:
                continue
            if not entry.has_result or entry.state in (
                MEMBER_STATE_INPUT_REQUIRED, MEMBER_STATE_RUNNING, MEMBER_STATE_QUEUED
            ):
                continue
            siblings.append(cls._settled_result(entry))
        return tuple(siblings)

    @classmethod
    def _waiting_siblings(
        cls, entries: list[BatchMemberEntry], selected_ids: set[str]
    ) -> tuple[WaitingSibling, ...]:
        """同一首轮批次里仍在等输入、本轮没被定向到的成员（见 `WaitingSibling`）。

        上游 `resolveSettledBatch` 按整个批次判「还有没有成员在等输入」，本轮只重跑被定向的成员，
        编排层要靠它才看得到其余成员。圈定「同批」的办法与 `_settled_siblings` 相同。
        """
        rounds = cls._batch_rounds(entries, selected_ids)
        siblings: list[WaitingSibling] = []
        for entry in entries:
            if entry.tool_call_id in selected_ids or entry.round_id not in rounds:
                continue
            if entry.state != MEMBER_STATE_INPUT_REQUIRED:
                continue
            siblings.append(
                WaitingSibling(tool_call_id=entry.tool_call_id, prompt=entry.input_prompt, tool_name=entry.tool_name)
            )
        return tuple(siblings)

    async def release_wait_point(
        self,
        *,
        parent_task_id: str,
        agent_id: str,
        tool_call_id: str,
        claim: str = "",
    ) -> None:
        """释放被 `waiting_member` 占住、却没有真正续发的等待点（端口文档）。

        认领只记在进程内、快照上的成员从未被改写（见 `waiting_member`），故这里只删认领、不碰存储；
        调用方正处在取消或关闭流的收尾路径上，本方法不抛。
        """
        if not parent_task_id or not tool_call_id:
            return
        self._release_claim(
            shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id),
            token=claim,
            tool_call_id=tool_call_id,
        )

    async def complete_resume(
        self,
        *,
        parent_task_id: str,
        agent_id: str,
        tool_call_ids: tuple[str, ...],
    ) -> None:
        """本地智能体以批次结果续跑完成：删掉装着这个批次的影子任务（端口文档）。

        照上游 `RemoteInvocationBatchCoordinator.completeResume`：读影子，确认装的是这个批次才删。
        上游比的是 `batchId`；本仓完成通知携带委托关联键，按成员条目确认——影子里有本批次
        任一成员的条目即是。批次标识另外供自动续跑去重使用。

        删完之后迟到回调认领不到任何成员，`claim_callback` 返回假、记进早到回调表，
        与上游 `recoverCallback` 找不到影子时同形。

        **与快照读改写互斥**：删除与回调认领、成员登记争的是同一份影子，拿同一把锁。
        **不抛**：本地智能体的输出已交给客户端，删除失败只记错误日志（上游 `deleteShadow`
        删失败同样只记告警），并写明后果。
        """
        wanted = {call for call in tool_call_ids if call}
        if not parent_task_id or not wanted or self._store is None:
            return
        task_id = shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id)
        try:
            async with self._snapshot_lock(task_id):
                task = await self._store.get(task_id, self._call_context())
                if task is None:
                    return
                entries = self._member_entries(self._snapshot_of(task))
                if not any(entry.tool_call_id in wanted for entry in entries):
                    return
                await self._store.delete(task_id, self._call_context())
        except Exception:  # noqa: BLE001  见方法文档：续跑已完成，删除失败不改判
            _logger.error(
                "本地智能体续跑已完成，删除批次影子失败：迟到回调仍可能改写其中非完成的成员、"
                "重新提供等待点（任务=%s）", task_id, exc_info=True,
            )

    def _release_claims(
        self, parent_task_id: str, agent_id: str, delegations: Iterable[RemoteDelegation]
    ) -> None:
        """批次收尾时释放其中续轮成员带来的进程内认领（见 `run_batch` 的 finally）。"""
        for delegation in delegations:
            if delegation.claim_token:
                self._release_claim(
                    shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id),
                    token=delegation.claim_token,
                )

    def _release_claim(self, task_id: str, *, token: str = "", tool_call_id: str = "") -> None:
        """删一条进程内认领。**两参删除**：只删仍属于调用方的那一条。

        带认领标记时标记相同才删——等待点已被还回、又被另一条续接重新认领时，迟到的释放不动它
        （上游 `RemoteInvocationCoordinatorState` 的 `removeBatch` 与 `releaseCoreResumeClaim`
        都是两参 `remove`）。
        不带标记时按被认领成员的委托关联键删（点名的是这条认领里的任一成员即删），供不经认领的调用方使用。
        """
        held = self._resume_claims.get(task_id)
        if held is None:
            return
        held_calls, held_token = held
        owned = held_token == token if token else tool_call_id in held_calls
        if owned:
            del self._resume_claims[task_id]

    async def _record_wait_state(
        self,
        parent_task_id: str,
        agent_id: str,
        delegation: RemoteDelegation,
        outcome: MemberOutcome,
        *,
        round_id: str = "",
    ) -> None:
        """把成员的落态写进批次快照，供续轮定位远端等待点、并补齐同批已落定成员的结果。

        对齐上游 `RemoteInvocationBatchMapper.snapshot`：条目带目标、工具名与状态，非等输入的成员
        还带回灌值。每个被发起的成员都写、单成员批次也写（上游 `resolveSettledBatch` 不分成员数），
        否则续轮或续跑失败后的重试补不齐同批结果。

        参数 round_id：首轮批次的轮次标识（见 `MEMBER_ROUND_ID_FIELD`）；续轮成员传空，
        沿用条目里的值。

        写失败抛 `RemoteBatchSnapshotWriteFailed`（要求输入与已落定的成员相同），由 `run_batch`
        在全部成员落定后让整批失败，照上游 `finishBatchIfSettled`；不改判这个成员的结果。
        沿革见台账 NAR-0327。
        """
        waiting = outcome.outcome == OUTCOME_PENDING_INPUT
        # 单成员批次落定同样写：本地续跑被取消、抛错或产出错误帧时影子保留，下一次续接靠它以同一份
        # 结果恢复（`waiting_member` 答 `ReadyBatchResume`）；早退会让客户端原文被当作续接输入。
        # 上游 `resolveSettledBatch` 不分成员数 `saveShadow(READY_TO_RESUME)`。沿革见台账 NAR-0328。
        if self._store is None or not parent_task_id:
            if waiting:
                _logger.error(
                    "远端成员要求输入，但未注入任务存储或缺父任务标识：等待点无法落盘，"
                    "续轮将无法续接远端（父任务=%s 委托=%s）",
                    parent_task_id, delegation.tool_call_id,
                )
            return
        task_id = shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id)
        try:
            async with self._snapshot_lock(task_id):
                await self._write_member_state_locked(
                    task_id,
                    parent_task_id,
                    delegation,
                    self._member_state_of(outcome),
                    round_id=round_id,
                    result=None if waiting else outcome.to_backfill_value(delegation.agent_id),
                    has_result=not waiting,
                    # 等输入的成员记下远端的提示：定向续轮只回应了部分成员时，
                    # 其余成员要据它再次暴露给客户端（上游 `snapshot` 写 `inputPrompt`）。
                    input_prompt=outcome.content if waiting else "",
                    response_metadata=outcome.response_metadata,
                )
        except Exception as exc:  # noqa: BLE001  见方法文档：转成批次级失败
            _logger.error(
                "成员落态写入批次快照失败，本批次将整批失败：任务=%s 委托=%s",
                task_id, delegation.tool_call_id, exc_info=True,
            )
            raise RemoteBatchSnapshotWriteFailed(
                f"远端委派成员的落态写不进批次快照：任务={task_id} 委托={delegation.tool_call_id}"
                f"（{type(exc).__name__}）"
            ) from exc

    async def _write_member_state_locked(
        self,
        task_id: str,
        parent_task_id: str,
        delegation: RemoteDelegation,
        state: str,
        *,
        round_id: str = "",
        result: object = None,
        has_result: bool = False,
        input_prompt: str = "",
        response_metadata: dict[str, Any] | None = None,
    ) -> None:
        """`_record_wait_state` 的读改写本体。**调用方须已持有该影子任务的快照锁。**

        **读失败原样上抛，不当成「没有影子」**：当成没有影子，随后这里会新建一个空影子保存回去，
        覆盖掉原快照里的批次标识、其他成员条目与回调登记。上抛之后由 `_record_wait_state` 记错误日志，
        原快照保持不动。
        """
        task = await self._store.get(task_id, self._call_context())
        if task is None:
            task = self._new_shadow(task_id)
            if task is None:
                return
        snapshot = dict(self._snapshot_of(task))
        entries = self._member_entries(snapshot)
        previous = next(
            (e for e in entries if e.tool_call_id == delegation.tool_call_id), None
        )
        if self._callback_outlives_sync(previous, delegation, state):
            # **首轮推送回调先于同步结果落定、同步结果不是完成：回调结果为准，身份照补**（续轮一律以续轮同步结果为准，
            # 见 `_callback_outlives_sync`）
            # （镜像评审 39b08f84d 第 2 条改正上一轮「一律回调为准」）。上游的先后是固定的：
            # 首轮在 `resolveSettledBatch` 之前没有影子，推送回调记作早到回调；同步结果先经
            # `RemoteInvocationBatchMapper.applyOutcome` 落到内存成员上，`saveShadow` 写出快照后
            # `replayEarlyCallbacks` 才以 `recoverShadow` 重放回调——它对已完成的成员什么都不做，
            # 对其余成员以回调结果再 `applyOutcome` 一次。本仓回调先落在快照上，等效规则是：
            # 同步结果为完成即以同步结果为准（不走这里，落到下方照常写入）；不是完成即保留
            # 回调定下的状态与结果（见 `_replay_callback_over_sync`）。
            #
            # **身份照补**（镜像评审 8e45b1788 第 1 条）：回调认领只改结果字段，条目由播种或登记
            # 建出、只带委托关联键与远端标识；不补，续轮按轮次圈定同批时把它剔除，本地智能体
            # 以半个批次被恢复。上游成员身份（`toolCallId`、`toolName`、`agentName`）来自内存批次
            # 对象，`snapshot` 每次整份写出。
            merged = self._replay_callback_over_sync(previous, delegation, result, round_id=round_id)
            if merged == previous:
                return
            entries = [merged if e is previous else e for e in entries]
            snapshot[_MEMBERS_KEY] = [e.to_dict() for e in entries]
            snapshot.setdefault("parentTaskId", parent_task_id)
            self._write_snapshot(task, snapshot)
            await self._store.save(task, self._call_context())
            return
        # 远端标识以登记时写入的为准（`register_member` 在拿到标识时已落盘），
        # 取不到才用委派自带的——两者在续轮上是同一个值。
        base = previous or BatchMemberEntry(
            tool_call_id=delegation.tool_call_id,
            remote_task_id=delegation.remote_task_id,
        )
        entry = replace(
            base,
            agent_id=delegation.agent_id,
            tool_name=delegation.tool_name,
            node_id=delegation.node_id,
            # 成员的片段随身份一起写（上游 `snapshot` 每次整份写出成员的 `parts`）；续轮委派的片段即从这里读回。
            parts=_encoded_parts(delegation) or base.parts,
            state=state,
            round_id=round_id or base.round_id,
            result=result,
            has_result=has_result,
            # 完成成果带的响应元数据随条目落盘（Feat-Func-001b §4.5.2）：非完成成果构造期已归一为空。
            response_metadata=dict(response_metadata or {}),
            input_prompt=input_prompt,
            #: 照上游 `RemoteInvocationBatchMapper.applyOutcome` 的第一行 `completedAt = now`：
            #: 每一次应用结果（含要求输入）都写完成时间。
            completed_at=_now_iso(),
            #: **同步结果覆盖了回调时，被丢弃回调的痕迹一并清掉**（待修清单 N67）：上游落定后 `saveShadow` 以内存
            #: 批次整份写出成员，被覆盖的回调在快照上什么都不留。回调摘要不再描述这个条目；落定标志只在同步结果
            #: 本身是结果性终态时保留（执行树据它记成已完成），同步结果又要求输入时置回未落定。
            callback=None,
            has_callback=False,
            settled=base.settled and state in _RESULT_STATES,
        )
        entries = [e for e in entries if e.tool_call_id != delegation.tool_call_id]
        entries.append(entry)
        snapshot[_MEMBERS_KEY] = [e.to_dict() for e in entries]
        snapshot.setdefault("parentTaskId", parent_task_id)
        self._write_snapshot(task, snapshot)
        await self._store.save(task, self._call_context())

    @staticmethod
    def _callback_outlives_sync(
        previous: Optional[BatchMemberEntry], delegation: RemoteDelegation, sync_state: str
    ) -> "TypeGuard[BatchMemberEntry]":
        """同步结果写入时，条目上已由推送回调定下的结果是否留下（上游 `replayEarlyCallbacks` 的等效）。

        只在首轮（委派不带远端任务标识）：上游首轮写出快照后才重放早到回调；续轮以内存批次整份
        `saveShadow` 覆盖影子，一律以续轮同步结果为准，且续轮条目可能带着早先一轮的回调标记。

        首轮：同步结果为完成时不留（上游 `recoverShadow` 对已完成成员什么都不做）；条目已是结果性
        终态（完成、失败、超时）时留，首轮这只能是回调写的；条目是等输入且带回调时留（上游重放以
        回调的 `applyOutcome` 结束）。沿革见台账 NAR-0329。
        """
        if previous is None or delegation.remote_task_id or sync_state == MEMBER_STATE_COMPLETED:
            return False
        if previous.state in (MEMBER_STATE_COMPLETED, MEMBER_STATE_FAILED, MEMBER_STATE_TIMED_OUT):
            return True
        return previous.state == MEMBER_STATE_INPUT_REQUIRED and previous.has_callback

    @staticmethod
    def _replay_callback_over_sync(
        previous: BatchMemberEntry, delegation: RemoteDelegation, sync_result: object, *, round_id: str
    ) -> BatchMemberEntry:
        """回调结果留下时的条目：状态、提示、完成时间与落定标志取回调，身份补齐，失败时的回灌值照上游定。

        **回调报失败时回灌值的取法**照上游：`Member.fail` 只改类别、失败文案与状态，**不清 `result`**；
        `toolResult` 先看 `member.result` 是否已是映射，是就原样返回，否则现组
        `{ok:false, code, message, remoteAgentId: member.agentName}`（有远端自报失败描述时另带
        `remoteError`）。同步结果先落在内存成员上，所以：同步结果本身是结构化失败（失败、超时、过载）
        即取同步那份；同步结果是等输入（没有 `result`）即取回调那份。

        **回调那份的 `remoteAgentId` 补成成员的目标**（镜像评审 39b08f84d 第 3 条）：回调认领时条目还没有
        目标，写下的是空值；上游 `toolResult` 无条件写 `member.agentName`。
        """
        merged = replace(
            previous,
            agent_id=previous.agent_id or delegation.agent_id,
            tool_name=previous.tool_name or delegation.tool_name,
            node_id=previous.node_id or delegation.node_id,
            round_id=previous.round_id or round_id,
            parts=previous.parts or _encoded_parts(delegation),
        )
        if previous.state != MEMBER_STATE_FAILED or not previous.has_callback:
            return merged
        if isinstance(sync_result, dict):
            return replace(merged, result=sync_result, has_result=True)
        if isinstance(merged.result, dict) and not merged.result.get(REMOTE_AGENT_ID_FIELD):
            return replace(merged, result={**merged.result, REMOTE_AGENT_ID_FIELD: merged.agent_id or None})
        return merged

    @staticmethod
    def _member_state_of(outcome: MemberOutcome) -> str:
        """成员结果 → 上游 `MemberState` 取值。

        **协作式取消归失败，不还回等待点**：取消态成员算稳定态（`MemberOutcome.is_settled`），
        屏障照样通过，它的结果随后回灌本地智能体。此时再把等待点还回去，快照会一边告诉续接
        「远端还在等输入」、一边本地智能体已经收到了这个成员的结果，下一次续接把补充发给远端，
        远端结果却回灌给一个早已拿到结果的工具。上游 `RemoteInvocationBatchMapper` 的 `applyOutcome`
        同样没有把异常或非完成终态还回等输入的路径。
        宿主撤销（批次根本没有结果到达本地）时只释放进程内认领：快照上的等待点从未被改写，
        重试即可续上（见 `run_batch` 的 finally）。
        """
        if outcome.outcome == OUTCOME_PENDING_INPUT:
            return MEMBER_STATE_INPUT_REQUIRED
        if outcome.outcome == OUTCOME_COMPLETED:
            return MEMBER_STATE_COMPLETED
        if outcome.error_code == CATEGORY_TIMEOUT:
            return MEMBER_STATE_TIMED_OUT
        return MEMBER_STATE_FAILED

    # ── 异步回调的认领（§4.8）────────────────────────────────

    async def claim_callback(self, remote_task_id: str, payload: Any) -> bool:
        """认领一个异步回调：按远端任务标识找到批次成员并落定它。

        返回真表示已绑定到本地可恢复状态；假表示未认领（调用方据此选对外表现，§8.6）。

        **判据是批次快照，不是父任务状态**（§4.8.1）：远端任务标识在发起调用时
        已写入成员条目，它本身就是绑定关系。父任务状态区分不出「在等哪一个远端调用」。

        **无标识的载荷直接判未认领，且不入早到表**：无标识者永远无法被认领，
        记它只会让表增长（§4.8.2）。
        """
        if not remote_task_id:
            _logger.warning("回调载荷无远端任务标识，无法认领")
            return False
        if self._store is None:
            _logger.error("未注入任务存储，回调无法认领：远端任务=%s", remote_task_id)
            return False

        try:
            claimed = await self._claim_from_shadows(remote_task_id, payload)
        except _ShadowReadFailed:
            # **读失败：本次不认领，也不进早到表**——快照没动，回调既没应用也不是早到。答未认领，
            # 接收端据此释放幂等占位，投递方可以重投（上游读失败原样上抛，回调控制器在 `finally`
            # 里对未处理的回调同样释放占位）。
            _logger.error(
                "回调认领时读快照失败，本次不认领、快照不动：远端任务=%s", remote_task_id, exc_info=True,
            )
            return False
        if claimed:
            return True

        # 未匹配 = 回调早于批次登记到达。留存待认领——丢弃会让一个正常的回调
        # 永久丢失，而这类丢失不产生任何错误信号，只表现为父智能体等到超时。
        self._remember_early(remote_task_id, payload)
        _logger.info(
            "回调早于批次登记到达，已留存待认领：远端任务=%s（早到表 %d 条）",
            remote_task_id, len(self._early_callbacks),
        )
        return False

    @staticmethod
    def _member_entries(snapshot: Any) -> list[BatchMemberEntry]:
        """从快照取成员条目，读不懂的逐条跳过。

        跳过而不是抛：快照里可能混有别的写入方或旧版本的形态，整次认领失败的代价远大于漏掉一条。

        非法元数据聚合成一条警告（Feat-Func-001b §9.1「还原时忽略非法元数据，警告级」）：
        `BatchMemberEntry.from_dict` 对非法 `responseMetadata` 静默当空，故在这里计数。
        违规形态（详设 §8）是「不是映射」或「成员非完成态却带了它」；日志不带值也不带键（用例 47），
        只给条数。沿革见台账 NAR-0330。
        """
        raw = snapshot.get(_MEMBERS_KEY) if hasattr(snapshot, "get") else None
        if not isinstance(raw, list):
            return []
        parsed = [BatchMemberEntry.from_dict(item) for item in raw]
        ignored = 0
        for item in raw:
            # 显式循环而不是生成器推导：这条判据有四个合取项，写成推导式可读性差
            # （社区规则 G.EXP.04「推导式仅用于简单逻辑表达」）。
            if not isinstance(item, dict):
                continue
            if REMOTE_RESPONSE_METADATA_FIELD not in item:
                continue
            state = item.get(MEMBER_STATE_FIELD)
            value = item.get(REMOTE_RESPONSE_METADATA_FIELD)
            # 详设 §8：「快照里 responseMetadata 不是映射，或成员非完成态却带了它」。
            # 非完成态的判据不看值的类型（带了就警告）；完成态只看值是不是映射。
            if state != MEMBER_STATE_COMPLETED or not isinstance(value, dict):
                ignored += 1
        if ignored:
            _logger.warning(
                "批次快照里的成员响应元数据不合法，已按空元数据忽略：%d 条", ignored
            )
        return [entry for entry in parsed if entry is not None]

    @staticmethod
    def _callback_is_noop_for(entry: BatchMemberEntry) -> bool:
        """回调认领到这个成员时是否按空操作收掉。**只有已完成的成员是**。

        照上游 `RemoteInvocationBatchCoordinator.recoverShadow` 的
        `if (member.state == MemberState.COMPLETED) return true;`：重复到达不重复应用、仍报已认领。

        **按成员状态判，不看 `settled`**：同步与流式路径经 `_write_member_state_locked` 写成完成时
        不置 `settled`，只看它会让一条迟到的要求输入回调把已完成的成员改回等输入、重新提供等待点，
        下一次本地续接随之被错误路由到远端（合并请求 577 上的复现）。
        失败、超时、等输入（含已被回调认领过的）都不是空操作：上游对非完成成员一律 `applyOutcome`，
        迟到回调的结果照样改写它们。
        """
        return entry.state == MEMBER_STATE_COMPLETED

    @staticmethod
    def _is_shrunk_payload(payload: Any) -> bool:
        """回调载荷是否收缩形态：`result.task` 只有 `id` 与终态 `status.state`。

        收缩形态没有 artifacts、history、状态消息与 metadata。
        """
        if not isinstance(payload, dict):
            return False
        result = payload.get("result")
        if not isinstance(result, dict):
            return False
        task = result.get("task")
        if not isinstance(task, dict):
            return False
        keys = set(task.keys())
        if keys - {"id", "status"}:
            return False
        status = task.get("status")
        if not isinstance(status, dict) or "state" not in status:
            return False
        # 有 message 的载荷不是收缩形态（webhook 收缩分支不写 message）
        if "message" in status:
            return False
        # 终态集合与回查校验共用同一个常量（`_TERMINAL_TASK_STATE_NAMES`）
        terminal_states = _TERMINAL_TASK_STATE_NAMES
        # `state` 不是字符串时按非收缩形态处理：把列表丢进集合成员判断会抛 `TypeError`，
        # 详设 §4.3 也只认终态状态名。沿革见台账 NAR-0331。
        state = status.get("state")
        return isinstance(state, str) and state in terminal_states

    async def _maybe_backfill_shrunk(
        self, entry: BatchMemberEntry, payload: Any,
    ) -> Optional[Any]:
        """收缩载荷回查补齐（详设 §4.3）。

        载荷是收缩形态且注入了回查回调时，用该成员远端客户端的 GetTask 取完整结果。
        返回完整载荷；回查失败返回 None（调用方据此判未认领）。
        非收缩形态时原样返回；未注入回调且载荷是收缩形态时返回 None（不认领）。
        """
        if not self._is_shrunk_payload(payload):
            return payload
        if self._fetch_task_payload is None:
            # 未装配回查回调且载荷是收缩形态：按未认领处理（详设 §4.3）。
            _logger.warning(
                "收缩回调但无回查回调，按未认领处理：远端任务=%s", entry.remote_task_id,
            )
            return None
        if not entry.agent_id:
            # 旧快照缺 agent_id：无法回查，按未认领处理。
            _logger.warning(
                "收缩回调成员缺 agent_id，按未认领处理：远端任务=%s", entry.remote_task_id,
            )
            return None
        try:
            full_payload = await self._fetch_task_payload(entry.agent_id, entry.remote_task_id)
        except Exception:
            _logger.warning(
                "收缩回调回查异常，按未认领处理：远端任务=%s", entry.remote_task_id, exc_info=True,
            )
            return None
        if full_payload is None:
            return None
        # **回查回来但不是终态 = 回查失败**（详设 §4.3 与案例 54 把「返回非终态」与连接错误、
        # 超时、任务不存在并列）：按『回灌没发生』处理，认领答未认领、接收端释放判重占位、
        # 成员保持未落定。**不得**拿收缩回调自报的终态把成员落定——那会把一个还在跑的任务
        # 当成已完成（回查的目的就是取完整结果，取不到就没有结果）。
        if not _task_payload_is_terminal(full_payload):
            _logger.warning(
                "收缩回调回查返回非终态载荷，按未认领处理：远端任务=%s", entry.remote_task_id,
            )
            return None
        # 回查回来的必须是请求的那个任务：任务标识与 `entry.remote_task_id` 不符即按详设案例 54 的
        # 失败处理——不认领、释放判重占位、成员保持未落定。沿革见台账 NAR-0332。
        got_task_id = _callback_task_scope(full_payload).get("id")
        if got_task_id != entry.remote_task_id:
            _logger.warning(
                "收缩回调回查返回的任务标识与请求不符，按未认领处理：请求=%s 返回=%r",
                entry.remote_task_id, got_task_id,
            )
            return None
        return full_payload

    @staticmethod
    def _callback_result_fields(entry: BatchMemberEntry, outcome: MemberOutcome) -> dict[str, Any]:
        """回调认领写进成员条目的结果字段：回灌值、是否带回灌值、要求输入时的提示。

        照上游 `recoverShadow` 以回调结果 `applyOutcome` 之后 `saveShadow` 的快照形态
        （`RemoteInvocationBatchMapper.snapshot`）：**要求输入的成员不存结果、只存提示**；
        其余成员存工具结果——完成是结果文本，失败是 `{ok:false, code, message}`，远端自报失败描述
        非空时另带 `remoteError`（上游 `toolResult`）。不写的话，续轮从快照补齐同批结果时这个成员
        没有回灌值，本地智能体以半个批次被恢复；远端经推送回调报来的失败描述也就到不了本地智能体。

        **失败时条目上已有结构化失败结果的，保留原值**：上游 `toolResult` 对失败成员先看
        `member.result` 是否已是映射，是就原样返回；从快照还原的失败或超时成员 `result` 正是那份映射，
        `fail` 不清它。于是迟到的失败回调只改状态、不改结果。此处照做。
        """
        if outcome.outcome == OUTCOME_PENDING_INPUT:
            return {"result": None, "has_result": False, "input_prompt": outcome.content,
                    "response_metadata": dict(outcome.response_metadata)}
        if outcome.outcome == OUTCOME_FAILED and isinstance(entry.result, dict):
            return {"result": entry.result, "has_result": True, "input_prompt": "",
                    "response_metadata": dict(outcome.response_metadata)}
        return {"result": outcome.to_backfill_value(entry.agent_id), "has_result": True, "input_prompt": "",
                "response_metadata": dict(outcome.response_metadata)}

    async def _claim_from_shadows(self, remote_task_id: str, payload: Any) -> bool:
        """遍历影子任务，按远端任务标识匹配成员并应用结果。

        **匹配以拿锁后的重读为准，列表只用来找候选**：列表读于拿锁之前，这期间影子可能已被
        `complete_resume` 删掉（本地智能体以批次结果续跑完成），或删掉后又被下一个批次重建、
        里面已没有这个成员。重读得空、或重读里没有这个成员，都按「这个影子不装它」处理：
        不写任何东西，接着看下一个候选；都不装时返回假，由 `claim_callback` 记进早到回调表。
        **不拿列表里那份旧副本改写再保存**：那会把已删的影子连同旧成员写回来，迟到回调随之被认领、
        等待点被重新提供（上游 `recoverCallback` 列出后不重读、直接写回列出的副本，
        同一个时间窗在上游同样存在，本仓不照搬）。
        """
        for task in await self._list_shadows():
            snapshot = self._snapshot_of(task)
            for member in self._member_entries(snapshot):
                if not member.matches_remote_task(remote_task_id):
                    continue
                if self._callback_is_noop_for(member):
                    _logger.debug("成员已完成，回调按空操作处理：%s", remote_task_id)
                    return True
                # **回查在网络层、不在快照锁内**：回查是一次远端 GetTask 调用，
                # 持锁期间做网络等待会阻塞同影子任务的所有其他读改写。
                payload = await self._maybe_backfill_shrunk(member, payload)
                if payload is None:
                    _logger.warning(
                        "收缩回调回查失败，本次不认领：远端任务=%s", remote_task_id,
                    )
                    return False
                # **认领也要与登记互斥**：它同样是这份快照上的读改写，
                # 与 `register_member` 并发时会互相覆盖——`settled` 标志被回退，
                # 已落定的成员会被重复应用。
                async with self._snapshot_lock(getattr(task, "id", "") or ""):
                    try:
                        fresh = await self._store.get(getattr(task, "id", "") or "", self._call_context())
                    except Exception as exc:
                        raise _ShadowReadFailed(
                            f"回调认领重读快照失败：任务={getattr(task, 'id', '')}（{type(exc).__name__}）"
                        ) from exc
                    if fresh is None:
                        # 列出之后、拿锁之前影子已被删掉：这个候选不装它，不写回旧副本。
                        break
                    target = fresh
                    snap = dict(self._snapshot_of(target))
                    entries = self._member_entries(snap)
                    for index, entry in enumerate(entries):
                        if not entry.matches_remote_task(remote_task_id):
                            continue
                        if self._callback_is_noop_for(entry):
                            # 拿锁后按同一口径再确认一次：两次读之间同步路径可能已把它写成完成
                            # （不置 `settled`），或另一个回调已把它落成完成。
                            return True
                        digest = _payload_digest(payload)
                        state = _member_state_of_callback(
                            digest.get("state"), has_text=_callback_has_text(payload)
                        )
                        try:
                            outcome = _callback_outcome(entry.tool_call_id, payload, state)
                        except ResponseMetadataCyclicError:
                            # 深嵌套回调读元数据超可遍历深度：显式落定为失败（详设 §9.2），
                            # 不 500、不挂 WORKING；固定文案、不带元数据值（用例 47）。
                            state = MEMBER_STATE_FAILED
                            outcome = MemberOutcome(
                                tool_call_id=entry.tool_call_id,
                                outcome=OUTCOME_FAILED,
                                content=REMOTE_TASK_DID_NOT_COMPLETE,
                            )
                        entries[index] = replace(
                            entry,
                            settled=True,
                            callback=digest,
                            has_callback=True,
                            #: **按 Java 形态解**：
                            #: Java `RemoteInvocationBatchMapper.applyOutcome` 把远端
                            #: INPUT_REQUIRED 与 AUTH_REQUIRED 都记为 INPUT_REQUIRED，
                            #: 回调路径上没有按错误码判 TIMED_OUT 的分支（TIMED_OUT 只出现在
                            #: 调用抛出超时异常的路径）。
                            #: **取不到远端终态归失败**：详设「回调认领按回调里的远端终态改状态
                            #: （要求输入或要求鉴权即要求输入，完成即完成，其余为失败）」，与 Java
                            #: `applyOutcome`「其余记为 FAILED」同形。沿用原状态会让一个已被认领、
                            #: 已落定的成员停在运行中，诊断上读成「还在跑」。
                            #: 照上游 `callbackOutcome`：处理中等非终态带结果文本即判完成
                            #: 。
                            state=state,
                            #: 完成时间戳不在分歧范围内，保留 019b 的写入（Feat-Func-019b §5.2）。
                            completed_at=_now_iso(),
                            **self._callback_result_fields(entry, outcome),
                        )
                        break
                    else:
                        # 重读里已没有这个成员（影子被删后又被别的批次重建）：同上，这个候选不装它。
                        break
                    snap[_MEMBERS_KEY] = [e.to_dict() for e in entries]
                    self._write_snapshot(target, snap)
                    await self._store.save(target, self._call_context())
                    if self._ready_batch(entries) and not any(
                        e.state == MEMBER_STATE_INPUT_REQUIRED for e in entries
                    ):
                        self._submit_continuation(
                            str(snap.get("parentTaskId") or ""), str(snap[_BATCH_ID_KEY]),
                        )
                return True
        return False

    def _submit_continuation(self, parent_task_id: str, batch_id: str) -> None:
        """回调认领之后批次已全部落定：经续跑入口重入父任务（照上游 `recoverShadow` 的 `submitContinuation`）。

        上游在回调结果应用之后影子为 `READY_TO_RESUME` 即提交续跑，**不看这个成员此前在等输入还是在运行**：
        首轮成员的回调先于同步结果到达时，上游把回调记作早到回调，首轮写出快照后才重放它，重放让批次全部落定
        即续跑——本仓回调在首轮进行中就落在快照上，这里同样提交，由续跑入口等父任务停在要求输入再重入
        （上游 `A2ATaskContinuation.awaitInputRequired`）。首轮随后自己以批次结果恢复了本地智能体时，
        父任务不会停在要求输入、或影子已被删掉，续跑入口什么都不做。

        **只调度、不等待**：推送回调的接收端在等响应。续跑入口抛错只记错误日志——回调已经认领，
        影子留着，客户端再发一轮仍能以批次结果恢复。
        """
        if self._continuation is None or not parent_task_id:
            _logger.info(
                "批次已全部落定，未装配续跑入口或缺父任务标识，等客户端再发一轮：父任务=%s", parent_task_id or "未知",
            )
            return
        future = asyncio.ensure_future(self._continuation(parent_task_id, batch_id))
        self._continuations_in_flight.add(future)

        def _done(finished: "asyncio.Future") -> None:
            self._continuations_in_flight.discard(finished)
            if not finished.cancelled() and finished.exception() is not None:
                _logger.error(
                    "父任务续跑失败，影子留着、等客户端再发一轮：父任务=%s", parent_task_id,
                    exc_info=finished.exception(),
                )

        future.add_done_callback(_done)

    async def _list_shadows(self) -> list:
        """列出全部影子任务。列不出时返回空——认领失败好过让回调链路整个崩掉。"""
        # 协议库的存储基类必有列表方法，此处探测是为装配期收下任意对象这件事兜底
        # （装配尚不校验注入物是否满足契约，见问题登记册）。装配校验补上之后本探测可撤。
        lister = getattr(self._store, "list", None)
        if lister is None:
            _logger.warning("任务存储不支持列表，回调无法认领")
            return []
        # **翻完所有页**：协议库按页返回，不指定页大小时默认只给一页。存储里任务多于
        # 一页时，要找的影子会被挤出首页——而调用方看到的是一个「正常返回」的结果，
        # 认领随即静默归零。分页截断比报错危险，因为它不留痕迹。
        collected: list = []
        token = ""
        try:
            while True:
                # 两个实参都要给（列表请求与调用上下文都会被解引用）；缺一个时异常被下方吞成告警、
                # 返回空列表，回调永不认领。沿革见台账 NAR-0334。
                listed = await lister(list_all_request(token), self._call_context())
                page = list(getattr(listed, "tasks", None) or [])
                collected.extend(page)
                token = getattr(listed, "next_page_token", "") or ""
                if not token or not page:
                    break
                if len(collected) > _MAX_SHADOW_SCAN:
                    _logger.warning(
                        "影子任务翻页超过 %d 条，停止翻页；本次回调可能认领不到",
                        _MAX_SHADOW_SCAN,
                    )
                    break
        except Exception:  # noqa: BLE001
            _logger.warning("列出影子任务失败，本次回调无法认领", exc_info=True)
            return []
        return [t for t in collected if str(getattr(t, "id", "")).startswith(SHADOW_PREFIX)]

    def _remember_early(self, remote_task_id: str, payload: Any) -> None:
        """记下早到的回调。**按写入顺序逐出最旧者**，见 `_EARLY_CALLBACK_CAPACITY`。"""
        self._early_callbacks.pop(remote_task_id, None)   # 重记则移到队尾
        self._early_callbacks[remote_task_id] = payload
        while len(self._early_callbacks) > _EARLY_CALLBACK_CAPACITY:
            evicted, _ = self._early_callbacks.popitem(last=False)
            _logger.warning(
                "早到回调表已满，逐出最旧者：远端任务=%s。"
                "被逐出者若其批次随后登记，将无法认领（§13 已登记）", evicted,
            )

    def take_early_callback(self, remote_task_id: str) -> Any:
        """取出并摘除一个早到回调；没有则返回 None。

        **批次登记时须反查**（§4.8.2）：不做这一步，早到表只进不出。
        """
        return self._early_callbacks.pop(remote_task_id, None)

    async def _load_batch_id(
        self, parent_task_id: str, agent_id: str
    ) -> Optional[str]:
        """取回批次标识。**没有快照不是异常**——首轮本就没有，返回 None。

        **读失败原样上抛**：当成没有快照，`_resolve_batch_id` 会生成新的批次标识写回，
        换掉原快照里的那个。
        """
        task = await self._store.get(
            shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id), self._call_context()
        )
        if task is None:
            return None
        snapshot = self._snapshot_of(task)
        value = snapshot.get(_BATCH_ID_KEY)
        return str(value) if value else None

    async def _save_batch_id(
        self, parent_task_id: str, agent_id: str, batch_id: str
    ) -> None:
        """记下批次标识，供续轮取回。不覆盖快照里的其他字段。

        已知风险：`self._store.save(...)` 不吞异常，瞬时存储故障会在并发调度前抛出、整批不发起。
        批次标识决定续轮能否接回同一远端会话，不是纯诊断写入，是否吞掉瞬时异常需单独评估。
        沿革见台账 NAR-0335。
        """
        task_id = shadow_task_id(parent_task_id=parent_task_id, agent_id=agent_id)
        async with self._snapshot_lock(task_id):   # 与 register_member 争同一份快照
            # 读失败原样上抛，不当成「没有影子」而新建一份覆盖原快照；与下面的写失败同样处置。
            task = await self._store.get(task_id, self._call_context())
            if task is None:
                task = self._new_shadow(task_id)
                if task is None:
                    return
            merged = dict(self._snapshot_of(task))
            merged[_BATCH_ID_KEY] = batch_id
            merged.setdefault("parentTaskId", parent_task_id)
            self._write_snapshot(task, merged)
            await self._store.save(task, self._call_context())

    def _snapshot_lock(self, task_id: str) -> "asyncio.Lock":
        """取该影子任务的读改写锁。**按任务标识分锁**，不同批次互不阻塞。

        有人持有或在等这把锁时，同键总取回同一把；没人用了表里随即没有它（见 `_snapshot_locks`）。
        """
        lock = self._snapshot_locks.get(task_id)
        if lock is None:
            lock = asyncio.Lock()
            self._snapshot_locks[task_id] = lock
        return lock

    @property
    def _batch_context(self) -> dict:  # noqa: F811
        """批次上下文。读写都落在协程上下文变量上——实例字段会被并发批次互相覆盖。"""
        return current_batch_context()

    @_batch_context.setter
    def _batch_context(self, value: dict) -> None:  # pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator
        set_batch_context(dict(value or {}))

    def _call_context(self) -> Any:
        """本次后台操作使用的调用上下文：宿主注入的优先，否则取默认未认证形态。"""
        return self._injected_context if self._injected_context is not None else system_call_context()

    def _new_shadow(self, task_id: str) -> Optional[Any]:
        if self._task_factory is None:
            _logger.error(
                "需要新建影子任务但未注入任务工厂：%s——批次标识无法跨轮保持", task_id
            )
            return None
        task = self._task_factory()
        task.id = task_id
        return task

    @staticmethod
    def _snapshot_of(task: Any) -> dict:
        """从任务的 metadata 取出批次快照；取不到当空。

        按「键在不在」加下标读：协议库结构体支持 `in` 与下标但没有 `get`，按 `get` 判定会让真实任务
        的快照读不回（普通字典替身测不出）。两种形态取不到时抛的异常类型不同，一并接住。
        沿革见台账 NAR-0336。
        """
        metadata = getattr(task, "metadata", None)
        if metadata is None:
            return {}
        try:
            if _BATCH_FIELD not in metadata:
                return {}
            raw = metadata[_BATCH_FIELD]
        except (TypeError, ValueError, KeyError):
            return {}
        if raw is None:
            return {}
        if isinstance(raw, dict):
            return raw
        try:
            parsed = json.loads(raw)
        except (TypeError, ValueError):
            _logger.warning("影子任务快照无法解析，按空快照处理：%s", task.id)
            return {}
        return parsed if isinstance(parsed, dict) else {}

    @staticmethod
    def _write_snapshot(task: Any, snapshot: dict) -> None:
        """写回快照。**在批次执行期内写时一并存下本轮的原请求**（批次上下文里的 `request`，照上游
        `RemoteInvocationBatchMapper.snapshot` 每次存 `request`）；批次之外（推送回调认领）写时原样保留已存的那份。"""
        metadata = getattr(task, "metadata", None)
        if metadata is None:
            return
        # 单成员、旧快照和单独登记的成员同样需要稳定批次身份，随既有写入持久化。
        # 相邻批次的影子正常收尾后删除，新影子生成新身份；续轮改写保留既有身份。
        snapshot.setdefault(_BATCH_ID_KEY, uuid.uuid4().hex)
        request = current_batch_context().get(_REQUEST_FIELD)
        if isinstance(request, dict):
            snapshot[_REQUEST_FIELD] = request
        metadata[_BATCH_FIELD] = json.dumps(snapshot, ensure_ascii=False)
