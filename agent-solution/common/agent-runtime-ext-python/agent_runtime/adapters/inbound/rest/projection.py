# coding: utf-8

"""自定义 REST 对外信封构造（存量逐字节兼容边界，L2-overview §5）。

本模块把"已决定的事件语义"组装为对外 JSON 信封，字段集合 / 顺序 / 条件字段规则
与存量 common/response_wrapper.py 逐字节等价——顺序即 json.dumps 输出顺序，存量
客户端按位取值，顺序漂移视同兼容破坏（见 regression_baseline/frozen_facts）。

这是 TO-BE 的独立实现，不 import 存量实现（P1：对外一致、对内重写）。
"""
from __future__ import annotations

import time
from typing import Any

# 仅此类事件在信封尾部追加 error_code=""（对齐 frozen_facts.EVENTS_WITH_ERROR_CODE）。
_EVENTS_WITH_ERROR_CODE: frozenset[str] = frozenset({"planning_execution_process"})


def to_agent_envelope(
    *,
    event_type: str,
    content: str,
    data: dict[str, Any] | None,
    agent_id: str,
    conversation_id: str,
    elapsed: float,
    plugin: str = "",
    success: bool = True,
    error: str = "",
    display: bool | None = None,
    created_time_ms: int | None = None,
) -> dict[str, Any]:
    """agent event 信封：外层 7 字段 + custom_rsp_data 6 字段（+条件 display/error_code）。

    字段顺序严格固定（dict 插入序）：
      custom_rsp_data = data, event, content, createdTime, latency, plugin[, display]
      外层 = success, agent_id, conversation_id, output, error, execution_time,
             custom_rsp_data[, error_code]
    """
    custom_rsp_data: dict[str, Any] = {
        "data": data or {},
        "event": event_type,
        "content": content,
        "createdTime": (
            created_time_ms if created_time_ms is not None else int(time.time() * 1000)
        ),
        "latency": "",  # 历史预留字段，恒空串
        "plugin": plugin,
    }
    if display is not None:
        custom_rsp_data["display"] = display

    envelope: dict[str, Any] = {
        "success": success,
        "agent_id": agent_id,
        "conversation_id": conversation_id,
        "output": "",  # agent event 恒空串（终态文本走 COMPLETED，不经此帧）
        "error": error,
        "execution_time": elapsed,
        "custom_rsp_data": custom_rsp_data,
    }
    if event_type in _EVENTS_WITH_ERROR_CODE:
        envelope["error_code"] = ""
    return envelope


def to_workflow_envelope(
    *,
    event_kind: str,
    data: dict[str, Any] | None,
    agent_id: str,
    conversation_id: str,
    elapsed: float,
) -> dict[str, Any]:
    """工作流事件信封：外层 5 字段 + custom_rsp_data 2 字段。

    **比智能体信封少三个字段**：无 `output`、无 `error`、无 `error_code`
    （对齐 `frozen_facts.WORKFLOW_EVENT_FIELDS`）。少的这三个不是「取空值」而是
    **整个键不存在**——按字段集相等比对时，多一个空串键即判不通过。

    `event_kind` 观察到的取值是 `message` 与 `end`，但**不做校验**：
    存量对其他取值照样透传，在此拦截会让将来的协议扩展被本层挡下。
    """
    return {
        "success": True,
        "agent_id": agent_id,
        "conversation_id": conversation_id,
        "execution_time": elapsed,
        "custom_rsp_data": {
            "event": event_kind,
            "data": data or {},
        },
    }


#: 领域落态 → 存量 `node_end` 的 `status` 取值。**这套词表是对外 wire 形态，
#: 故落在适配层**——按根设计 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md` 的 `§3.2` 的分层裁定，
#: 切口在「碰不碰外部世界」，投射规则属本层；application 层只产领域落态。
#:
#: 存量的四个取值与产出点（`.legacy-oracle/applications/a2a_service/
#: orchestrator/handlers/remote_agent_handler.py` 的 `_run_one_sub_agent`）：
#: `:867` `done`、`:881` `timeout`、`:895` `failed`、`:840`／`:854` `cancelled`。
#: 取消那一支不经本表——它由成员调用在抛出取消信号前直接送出，已是对外形态。
_END_STATUS = {"completed": "done", "failed": "failed", "cancelled": "cancelled"}

#: 各落态的情境键。存量按落态带不同的键：成功带 `content`、失败与超时带 `error`。
_END_CONTEXT_KEY = {
    "done": "content", "timeout": "error", "failed": "error", "cancelled": "reason",
}

#: 超时的错误码。领域层用它区分「本地判定的超时」与其他失败
#: （`agent_runtime/domain/remote/delegation.py` 的 `CATEGORY_TIMEOUT`），
#: 而存量把这两种分成两个对外落态。
_TIMEOUT_CODE = "REMOTE_TIMEOUT"

#: 超时落态的对外文案。**存量的固定字面量**，不是内部错误码
#: （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
#: remote_agent_handler.py` 的 `_drive_workflow_va`）。
_TIMEOUT_WIRE_TEXT = "sub agent timeout"

#: Versatile 调用超时的内部码（`agent_runtime/adapters/outbound/versatile/handler.py`）。
#: **不上 wire**，只用来把心跳终帧的 `status` 分成 `timeout` 与 `error` 两支。
_TIMEOUT_VERSATILE_CODE = "VERSATILE_TIMEOUT"


#: 心跳信道终帧的契约版本号。**存量的固定字面量**
#: （`.legacy-oracle/applications/a2a_service/orchestrator/heartbeat_runtime.py`
#: 的 `notify_heartbeat`），随帧上 wire，不是内部标识。
_HB_CONTRACT_VERSION = "HB-CONTRACT-1.0"

#: 心跳终帧的 `source` 位。同为存量固定字面量，写的是**存量那个服务的名字**——
#: 它已经上了 wire，改成本版的名字就是对外形态变更。
_HB_SOURCE = "a2a_service"

#: 心跳终帧的时间位格式。存量用秒级 UTC 加 `Z`，不是毫秒、不是本地时区。
_HB_TIME_FORMAT = "%Y-%m-%dT%H:%M:%SZ"


def versatile_end_heartbeat(
    result: Any, *, conversation_id: str
) -> "Any | None":
    """Versatile 远端调用失败时，存量在心跳信道多产的那一帧终帧；不是该场景返回 `None`。

    存量的 Versatile 适配器调用在超时与异常两支各产一帧心跳终帧（`remote_agent_handler.py`
    的 `_call_versatile_adapter`），经自定义 REST 的 SSE 出口送出；不补则平滑替换时对外
    少一帧。**它不是保活帧**：权威否掉的是「预防层心跳保活机制」（FEAT-001 标准化智能体
    服务入口的 §1 新增段），这一帧是失败通知复用了心跳信道，补它不与权威相撞。

    只有 Versatile 这一条路产：存量的子智能体委派超时**不产**心跳帧（同文件的
    `_run_one_sub_agent` 只产 `node_end/timeout` 与 `sub agent timeout` 落态），
    照抄成「所有远端超时都产」就是多产一帧。

    判别键是 `kind`：只有 Versatile 处理器（`agent_runtime/adapters/outbound/versatile/handler.py`）
    的错误块产出点传它，其余错误块产出点都不传，它在场即等价于「这是 Versatile 调用失败」。
    不新增块类型，故不存在未归一的块以原形态走完全程的泄漏。沿革见台账 NAR-0123。
    """
    from agent_runtime.domain.result import QueryChunk

    if result.type != QueryChunk.TYPE_ERROR:
        return None
    if "kind" not in (result.data or {}):
        return None
    status = "timeout" if result.code == _TIMEOUT_VERSATILE_CODE else "error"
    return QueryChunk.of_event(
        "heartbeat",
        content="",
        data={
            "contract_version": _HB_CONTRACT_VERSION,
            "request_id": conversation_id,
            "heartbeat_type": "end",
            "status": status,
            "timestamp": time.strftime(_HB_TIME_FORMAT, time.gmtime()),
            "source": _HB_SOURCE,
        },
    )


#: 成员边界帧的事件名。执行件与成员调用经 `on_member_output` 送来的帧用
#: `QueryChunk.of_event` 构造，事件名落在结果块的 `event_type` 位；
#: 归一成对外边界帧形态是**投射规则**，故落在本层。
_BOUNDARY_EVENTS = ("node_start", "node_end")


def normalize_boundary_frame(frame: dict[str, Any], *, entity_name: str) -> "dict[str, Any] | None":
    """把执行件／成员调用送来的帧归一成对外的边界帧；不是边界帧返回 `None`。

    **两类边界帧都在这里归一**：

    - `node_start`（执行件在成员真正发起时送）→ `{"event", "entity_name"}`，
      照存量 `remote_agent_handler.py` 的 `_get_sub_agent_client`。
    - `node_end`（成员调用在**协作式取消**时送）→ `{"event", "status", "reason"}`，
      照同文的 `_drive_workflow_va`。

    归一在适配层而不在编排层：对外形态的字面量属投射规则，根设计 `L2-overview.md` §3.2
    的分层裁定把切口放在「碰不碰外部世界」，application 层只产领域落态。协作式取消那一帧
    若不归一，会以 `TYPE_CHUNK` 的形态走完全程：自定义 REST 出口把它包成六字段智能体信封
    （存量的边界帧是原样透传），标准 A2A 出口的生命周期过滤器按 `source` 键判它为假，
    让它漏上**上游零此类帧**的那条 wire。沿革见台账 NAR-0124。
    """
    # **只归一「尚未成形」的那一支**：经转发钩子来的帧事件名在 `type` 位
    # （那是远端原始帧的原生键，由 `_remote_frame_of` 还原）。
    #
    # 已经带 `event` 的一律不动——那包括编排层直接构造的领域落态帧
    # （走 `project_end_frame` 投射）与工作流族原样透传的边界帧
    # （存量那一帧带 `result`／`elapsed_ms` 等情境键，归一会把它们丢掉，
    # 而「生命周期派原样透传不包装」是既定的对外形态）。
    if "event" in frame:
        return None
    event = str(frame.get("type") or "")
    if event not in _BOUNDARY_EVENTS:
        return None
    if event == "node_start":
        name = entity_name or str(frame.get("entity_name") or "")
        return {"event": "node_start", "entity_name": name}
    raw_nested = frame.get("data")
    nested: dict[str, Any] = raw_nested if isinstance(raw_nested, dict) else {}
    status = str(nested.get("status") or frame.get("status") or "")
    out: dict[str, Any] = {"event": "node_end"}
    if status:
        out["status"] = status
    reason = nested.get("reason") or frame.get("reason")
    if reason:
        out["reason"] = reason
    return out


def project_end_frame(frame: dict[str, Any]) -> dict[str, Any]:
    """把领域的收敛边界帧投射成存量的对外形态。

    入参是 application 层产的领域帧（`{event, outcome, error_code, content}`），
    出参是存量的 `{event, status, <情境键>}`。投射规则属适配层，领域模型不为 wire
    形态让步，故存量词表只在本层出现。沿革见台账 NAR-0125。
    """
    outcome = str(frame.get("outcome") or "")
    status = _END_STATUS.get(outcome)
    if status is None:
        return dict(frame)
    if status == "failed" and frame.get("error_code") == _TIMEOUT_CODE:
        status = "timeout"
    projected: dict[str, Any] = {"event": "node_end", "status": status}
    key = _END_CONTEXT_KEY[status]
    if key == "content":
        projected[key] = frame.get("content")
    elif key == "reason":
        # 存量对取消带的情境键是 `reason`，取值是固定字面量「用户取消」
        # （`.legacy-oracle/applications/a2a_service/orchestrator/
        # handlers/remote_agent_handler.py` 的 `_drive_workflow_va`）。
        projected[key] = frame.get("content") or "用户取消"
    elif status == "timeout":
        # **无条件取存量的固定字面量，不看 `content`。**
        #
        # 存量该位是写死的（同文的 `_drive_workflow_va`，在 `except asyncio.TimeoutError:` 里，
        # 无任何条件分支）；工作流族同形（同文的 `_emit_sub_task` 写死 `"workflow timeout"`）。
        # 存量那位不是兜底值，是**唯一值**。取 `content` 会让内部原文上对外面：协调件的超时窗
        # （`coordinator.py` 的 `asyncio.timeout`）产的是 `QueryChunk.of_error("远端调用超时", …)`，
        # `content` 非空，而内部原文只进日志。沿革见台账 NAR-0126。
        projected[key] = _TIMEOUT_WIRE_TEXT
    else:
        projected[key] = frame.get("content") or ""
    return projected


def render_sub_task_inner(
    inner: dict[str, Any] | None,
    *,
    node_kind: str,
    agent_id: str,
    conversation_id: str,
    elapsed: float,
    created_time_ms: int | None = None,
) -> dict[str, Any]:
    """子任务事件的内层 `data`：按二维规则分三派（Feat-Func-004b §2.3.2）。

    **判定顺序不可调换**——前一条命中即返回：

    1. `node_kind` 为 `workflow` **且**内层事件名不是生命周期名 → 工作流派，两字段
    2. 内层事件名是 `node_start`／`node_end` → **生命周期派，原样透传不包装**
    3. 其余 → 智能体派，六字段

    **第 2 条不看 `node_kind`**：工作流族与智能体族的生命周期帧走同一条渲染路径，
    二者差异只在外层 `node_kind` 的取值与产生方塞进载荷的内容。
    把它写成「按 node_kind 分两族」会同时错掉分派维度和分支数。
    """
    frame = inner if isinstance(inner, dict) else {}
    # **边界帧先归一**：编排层带过来的是原始帧（事件名在 `type` 位），
    # 对外的键集在本层定（见 `normalize_boundary_frame` 的说明）。
    boundary = normalize_boundary_frame(frame, entity_name=str(frame.get("entity_name") or ""))
    if boundary is not None:
        frame = boundary
    event_kind = str(frame.get("event") or "")

    if node_kind == "workflow" and event_kind not in ("node_start", "node_end"):
        nested = frame.get("data")
        return to_workflow_envelope(
            event_kind=event_kind or "message",
            data=nested if isinstance(nested, dict) else frame,
            agent_id=agent_id,
            conversation_id=conversation_id,
            elapsed=elapsed,
        )["custom_rsp_data"]

    if event_kind in ("node_start", "node_end"):
        # 生命周期派：不做信封包装，但**收敛帧要先从领域落态投射成存量词表**
        # （`node_start` 已是对外形态，原样透传）。
        return project_end_frame(frame) if event_kind == "node_end" else frame

    payload = dict(frame)
    event_type = str(payload.pop("type", "") or event_kind or "thought")
    content = str(payload.pop("content", "") or "")
    plugin = str(payload.pop("plugin", "") or "")
    # **`display` 取值不 pop**——存量正是这么读的，故它同时出现在内层顶层与 `data` 里
    # （存量 `mobile_bank_channel.py` 的 `_extract_inner_meta` 用 `frame.get("display")`，
    # 三个 `pop` 之外的键连同它一起留在 `data`；再由 `response_wrapper.py` 的
    # `_render_inner_custom_rsp_data` 作为 `display=` 传出）。这是**条件触发的形态**——
    # 只在远端帧带 `display` 时出现，恒定形态的判据看不见它。沿革见台账 NAR-0127。
    display = frame.get("display")
    return to_agent_envelope(
        event_type=event_type,
        content=content,
        data=payload,
        agent_id=agent_id,
        conversation_id=conversation_id,
        elapsed=elapsed,
        plugin=plugin,
        display=display if isinstance(display, bool) else None,
        created_time_ms=created_time_ms,
    )["custom_rsp_data"]


def to_sub_task_envelope(
    *,
    sub_task_path: list[str],
    node_kind: str,
    inner: dict[str, Any] | None,
    agent_id: str,
    conversation_id: str,
    elapsed: float,
    created_time_ms: int | None = None,
) -> dict[str, Any]:
    """子任务事件信封：外层与智能体信封同构（7 字段），内层 4 键。

    内层键序固定为 `event`、`sub_task_path`、`node_kind`、`data`
    （对齐 `frozen_facts.SUB_TASK_CUSTOM_RSP_DATA_FIELDS`），`event` 位恒为 `sub_task`。

    外层 `output` 与 `error` 恒空串——子任务事件是过程帧，不承载终答与失败。
    """
    return {
        "success": True,
        "agent_id": agent_id,
        "conversation_id": conversation_id,
        "output": "",
        "error": "",
        "execution_time": elapsed,
        "custom_rsp_data": {
            "event": "sub_task",
            "sub_task_path": [str(p) for p in sub_task_path or []],
            "node_kind": node_kind,
            "data": render_sub_task_inner(
                inner,
                node_kind=node_kind,
                agent_id=agent_id,
                conversation_id=conversation_id,
                elapsed=elapsed,
                created_time_ms=created_time_ms,
            ),
        },
    }
