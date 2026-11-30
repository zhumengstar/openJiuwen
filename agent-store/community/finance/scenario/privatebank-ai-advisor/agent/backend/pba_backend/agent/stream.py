# -*- coding: utf-8 -*-
"""SSE 流式编排（REQ-0008/0071/0072/0073/0074）。

run_agent_stream(task, query, ...)：
1. EventRecorder 以 task 级持久游标续接 seq（G14：恢复后不从 0 重计，after= 增量补齐可用）
2. openjiuwen DeepAgent.stream() 消费 OutputSchema → map_chunk → AG-UI 事件
3. G13：四时钟（Clocks）约束真实 SSE 循环——
   - 心跳注释帧只 touch_transport，不续业务钟
   - 有效业务事件（TEXT/TOOL/STEP/answer/progress）touch_progress
   - __interaction__ 人工等待：enter_human_wait 并透出 CUSTOM pb.human_wait.v1；
     R31/HUMAN-WAIT-HANDSHAKE：交互持久化（HumanInteractionRow）+ 任务落
     waiting；模型 token 不解除等待，只有答复/取消/失效解除
   - R33 §3.1：流内执行屏障——__interaction__ 触发点即停泵（同一活跃流
     不再消费等待后的模型输出、不执行新工具）；执行层续接资格由
     任务状态（waiting 409）+ 持久化检查点共同校验
   - 超时调度独立于模型是否吐下一块：wait_for 超时时评估 evaluate()，
     warn → 告警事件；pause/stop → RUN_ERROR + 检查点留痕 + 容量释放
4. 取消：检测任务 cancelled 状态即停止，迟到结果不覆写终态；容量随终态释放
5. 断线重放走 GET /api/tasks/{id}/events?after=（事件已持久化，不重执行工具）
"""
from __future__ import annotations

import asyncio
import json
from typing import Any, AsyncIterator

from ..db import AgentEventRow, AgentTaskRow, HoldingRow, HumanInteractionRow, db_session, new_id, utcnow
from . import events as ev
from .capacity import get_capacity_guard
from .clocks import Clocks
from .dispatch import build_task_context, route
from .interactions import open_interaction_exists, persist_interaction
from .runtime import RUNTIME_VERSION, assemble_agent

HEARTBEAT_S = 10.0

# G13：构成"有效业务进度"的 chunk 类型（心跳/重放不在此列）
PROGRESS_CHUNK_TYPES = {"llm_output", "answer", "tool_call", "tool_result", "message", "stage_result", "llm_reasoning"}
# G13：时钟巡检间隔（独立于模型是否吐下一块；比心跳更密）
CLOCK_TICK_S = 5.0

# FEAT-20261028-52 W5（R38/PROGRESS-DUPLICATE-RENEWAL）→ FEAT-20261028-53
# P1-3（R39 反例修正）：消费层内容指纹去重——重复模型片段/重放/无收益
# 循环不得续业务钟。
# R39 两处修正（dfx-extended-results.json 反例）：
# - 指纹取完整内容哈希（原前 64 字符截断把「共同前缀+尾部真实新增」
#   误判同一指纹 → 真实新内容被误杀，0.45s 业务空闲误停）；
# - run 级指纹集合替代 8 项滑窗（原窗口逐出后 9 段循环再现被判"新"
#   → 业务钟长期续命，仅靠绝对预算兜底）。首次出现续钟；重复（重放/
#   复读/循环）不续钟。集合上限防无界增长（超限停止记录、新内容
#   仍续钟——诚实降级不误杀）；
# - 无文本的 chunk（tool_call/tool_result 等）不参与指纹，保持原语义。
_PROGRESS_FINGERPRINT_MAX = 65536


def _chunk_progress_fingerprint(item: Any) -> str | None:
    """P1-3：提取 chunk 文本内容指纹（完整内容身份；无文本返回 None）。

    完整内容 SHA256 前 16 位：共同前缀不同尾部 → 不同指纹（不因
    截断误杀真实新内容）；相同内容 → 相同指纹（重放/复读可识别）。
    """
    import hashlib

    payload = getattr(item, "payload", None)
    texts: list[str] = []
    if isinstance(payload, dict):
        for key in ("content", "delta", "text", "output"):
            v = payload.get(key)
            if isinstance(v, str) and v:
                texts.append(v)
    elif isinstance(payload, str) and payload:
        texts.append(payload)
    if not texts:
        return None
    joined = "|".join(texts)
    return hashlib.sha256(joined.encode("utf-8", errors="replace")).hexdigest()[:16]

# R34/CHECKPOINT-RUN-CROSSTALK：禁止模块级可变 run 身份（并发任务串写
# 根因）。run_id 经 _run_agent_stream_inner 显式参数传递，
# _set_task_waiting(task_id, run_id) 在写入事务内做归属校验。


# 事件信封字段（由 AgentEventRow 独立列承载，不重复进 payload 明细）
_EVENT_ENVELOPE_KEYS = frozenset({"event_id", "task_id", "seq", "run_id", "agent", "type"})


def _persist(task_id: str) -> "callable":
    def sink(e: ev.AguiEvent) -> None:
        with db_session() as session:
            session.add(
                AgentEventRow(
                    event_id=e.event_id,
                    task_id=task_id,
                    seq=e.seq,
                    run_id=e.run_id,
                    parent_event_id=e.parent_event_id,
                    agent=e.agent,
                    event_type=e.type,
                    payload=json.dumps(
                        {k: v for k, v in e.__dict__.items() if k not in _EVENT_ENVELOPE_KEYS},
                        ensure_ascii=False,
                        default=str,
                    ),
                    server_time=str(e.timestamp),  # G08：db 列为字符串；timestamp 现为 int epoch ms
                )
            )
            session.commit()

    return sink


def _set_task_waiting(task_id: str, run_id: str) -> None:
    """R31/HUMAN-WAIT-HANDSHAKE：存在待答交互 → 任务落 waiting（非终态）。

    不冒充 succeeded：分析已完成的部分保留在事件链，但"处置须人工确认"
    的任务在有权人答复前不能 RUN_FINISHED。waiting 可取消（cancel 端点
    联动取消 open 交互）；答复后由 answer 端点推进回 pending 续接。

    R34/CHECKPOINT-RUN-CROSSTALK：run_id 显式传参（禁止模块级全局变量
    并发串写）；写入事务内核对 run 归属——本 run 须与该任务当前 open
    交互的 run_id 一致（陈旧 run 不覆盖新检查点），并统计前次工具回执
    数与 SDK 会话恢复引用（R31 剩余：检查点承载可恢复上下文引用与
    执行位置，不序列化 SDK 私有对象）。
    """
    with db_session() as session:
        row = session.get(AgentTaskRow, task_id)
        if row is None or row.state in ("succeeded", "failed", "cancelled"):
            return
        open_itx = (
            session.query(HumanInteractionRow)
            .filter(
                HumanInteractionRow.tenant_id == "demo-tenant",
                HumanInteractionRow.task_id == task_id,
                HumanInteractionRow.state == "open",
            )
            .order_by(HumanInteractionRow.created_at)
            .first()
        )
        # R34 归属校验：存在 open 交互但 run_id 与其不一致 → 陈旧/越权 run，
        # 不得覆盖任务状态与检查点（防并发串写与迟到 run 覆写）
        if open_itx is not None and open_itx.run_id != run_id:
            return
        # 前次工具回执计数（执行位置；从已持久事件读取，不依赖内存）
        prev_tool_results = (
            session.query(AgentEventRow)
            .filter(AgentEventRow.task_id == task_id, AgentEventRow.event_type == "TOOL_CALL_END")
            .count()
        )
        # FEAT-20261028-53 P1-1（R39/R31 归属标签合法但产物错配）：恢复
        # manifest 绑定权威 tool call 身份与产物摘要——保存时从真实事件表
        # 事实生成（tool_call_id + 回执内容 SHA256 前 16 位），续接时与
        # SDK 状态内实际恢复的 tool 回执逐条对账（不只信 conversation_id
        # 标签与计数）。
        tool_manifest = _authority_tool_receipts(task_id)
        row.state = "waiting"
        # R33/HUMAN-WAIT-HANDSHAKE §3.1：执行屏障检查点——持久化暂停点
        # （run 边界 + 原因），重启/恢复时可核对本任务确因人工等待暂停，
        # 不以事件 seq 存在替代检查点事实（REQ-0067 检查点持久权威存储）。
        # FEAT-20261028-50 S3（R35 §5.3）：恢复 manifest——实际恢复身份与
        # 装配版本入检查点，续接前可核对（恢复键按 task-{task_id} +
        # main_agent_id 命中 SDK 持久化状态；prev_tool_results 为产物核对
        # 基线，S4 未命中保护消费）。
        from .runtime import MAIN_AGENT_RECOVERY_ID

        row.check_point = json.dumps(
            {
                "pause_reason": "awaiting_human_answer",
                "run_id": run_id,
                "kind": "human_review",
                # R34 P1-2（R31 剩余）：可恢复上下文引用 + 执行位置——
                # SDK 持久检查点按 conversation_ref 恢复 ReAct 历史
                # （含前次工具回执），prev_tool_results 为执行位置留痕
                "conversation_ref": f"task-{task_id}",
                "prev_tool_results": prev_tool_results,
                # FEAT-20261028-53 P1-1：权威 tool call 身份 + 产物摘要
                # （恢复消费者对账依据，R39 固定合同）
                "tool_receipts": tool_manifest,
                # FEAT-20261028-52 W2（R38/MEMORY-WITHDRAWN-CHECKPOINT）：
                # 检查点扩展 memory_units 引用——暂停时该任务客户当前
                # granted 的记忆单元快照（unit_id + consent 代际 + content
                # 原文 = 写检查点时刻）。续接 run 启动前重验：撤权/过期/
                # 删除的 unit 不再有授权，P1-2 用 content 锚点在 SDK 检查点
                # 消息中物理 redact（不只注入撤销声明）。
                "memory_units": _snapshot_granted_memory_units(row.client_id),
                # FEAT-20261028-50 S3：恢复 manifest（R35：保存实际恢复身份、
                # 版本和所需工具产物引用，不只保存计数）
                "recovery_manifest": {
                    "main_agent_id": MAIN_AGENT_RECOVERY_ID,
                    "runtime_version": RUNTIME_VERSION,
                    "conversation_ref": f"task-{task_id}",
                    "prev_tool_results": prev_tool_results,
                    # P1-1：必要 tool call 与产物摘要入 manifest（与顶层
                    # tool_receipts 同源同值——单一事实，两出口只读）
                    "tool_receipts": tool_manifest,
                },
            },
            ensure_ascii=False,
        )
        row.updated_at = utcnow().isoformat()
        session.add(row)
        session.commit()


def _answer_with_user_simulator(task_id: str, exec_ctx: Any) -> bool:
    """FEAT-20261029-55（R41/C3）：用户模拟器在真实等待点补资料。

    条件：任务存在 open 待答交互、变体声明了多轮用户输入（user_turns）、
    且仍有未消费轮次。答复经 `apply_answer` 真实落库（answered_by=模拟器
    引用），任务回到 running → 由调用方续接新 run；续接 run 按既有
    `pb.human_answer.v1` 路径把答复注入模型输入（不是伪造轮次/文本）。

    返回 True 表示应续接执行。
    """
    from .interactions import InteractionStateError, apply_answer

    if exec_ctx is None:
        return False
    turns = list(((getattr(exec_ctx, "variant_plan", None) or {}).get("user_turns") or []))
    if not turns:
        return False
    answered_by = str(getattr(exec_ctx, "user_simulator_ref", "") or "user-simulator")
    with db_session() as session:
        open_row = (
            session.query(HumanInteractionRow)
            .filter(
                HumanInteractionRow.tenant_id == "demo-tenant",
                HumanInteractionRow.task_id == task_id,
                HumanInteractionRow.state == "open",
            )
            .order_by(HumanInteractionRow.created_at)
            .first()
        )
        if open_row is None:
            return False
        used = (
            session.query(HumanInteractionRow)
            .filter(
                HumanInteractionRow.tenant_id == "demo-tenant",
                HumanInteractionRow.task_id == task_id,
                HumanInteractionRow.state == "answered",
            )
            .count()
        )
        if used >= len(turns):
            return False
        turn = turns[used]
        try:
            apply_answer(
                session,
                open_row.interaction_id,
                answered_by=answered_by,
                answer=str(turn.get("content") or ""),
                version=open_row.version,
            )
            session.commit()
        except InteractionStateError:
            session.rollback()
            return False
        task = session.get(AgentTaskRow, task_id)
        if task is None or task.state in ("succeeded", "failed", "cancelled"):
            return False
        task.state = "running"
        task.updated_at = utcnow().isoformat()
        session.add(task)
        session.commit()
    return True


def _snapshot_granted_memory_units(client_id: str) -> list[dict]:
    """FEAT-20261028-52 W2：暂停时刻 granted 记忆单元快照（检查点引用）。

    空客户/读取异常 → 空列表（检查点如实记录"无记忆消费基线"，
    不因 Memory 不可用阻断人工等待暂停——权威画像路径独立）。
    FEAT-20261028-53 P1-2（R39）：快照同时携带 content 原文——撤权后
    该内容不再从 usable_memories 可得（SUPERSEDE 旧版不可见/FORGET 软删），
    物理隔离需要内容锚点在 SDK 检查点消息中定位撤权内容（原文 +
    去指令化 + JSON 嵌套转义形态）。旧检查点（无 content 字段）无法
    精准定位，保留既有声明注入边界（诚实降级，不误伤）。
    """
    if not client_id:
        return []
    try:
        from ..memory import service as memory_service

        return [
            {"unit_id": m["unit_id"], "consent": m["consent"], "content": m["content"]}
            for m in memory_service.usable_memories(client_id)
        ]
    except Exception:  # noqa: BLE001
        return []


# ---------- FEAT-20261028-53 P1-1：恢复产物归属对账 ----------

# 摘要口径：权威 TOOL_CALL_END 回执内容的 SHA256 前 16 位（16^16 空间，
# 碰撞概率对本守卫可忽略；摘要只用于对账，不用于重放）
_TOOL_DIGEST_CHARS = 16


def _content_digest(content: Any) -> str:
    """回执内容摘要：str → SHA256 前 16 位；非 str 先稳定序列化。"""
    import hashlib

    if not isinstance(content, str):
        content = json.dumps(content, ensure_ascii=False, sort_keys=True, default=str)
    return hashlib.sha256(content.encode("utf-8", errors="replace")).hexdigest()[:_TOOL_DIGEST_CHARS]


def _authority_tool_receipts(task_id: str, session: Any = None) -> list[dict]:
    """P1-1：从权威事件表生成 tool 回执 manifest（真实 Workflow 事实）。

    每条：{"tool_call_id": <id>, "digest": <回执内容摘要>, "name": <工具名>}。
    口径对齐探针实证形态：主 Agent 恢复的 ReAct 消息内 tool 回执
    （task_tool 的 result.output）与子代理摘要回执（result.content）
    都与事件表持久 result 同源——对账据此可比。
    事件缺失/异常 → 空列表（保存侧如实记录，续接侧按 manifest 为空
    处理：见 _receipts_match_authority 的空 manifest 边界）。
    P1-2：可传入进行中的 session（同一事务内事件被 redact 后即时重算
    manifest——外部事务未提交时自开新 session 看不到 redact 后内容）。
    """
    if session is not None:
        rows = (
            session.query(AgentEventRow)
            .filter(AgentEventRow.task_id == task_id, AgentEventRow.event_type == "TOOL_CALL_END")
            .order_by(AgentEventRow.seq)
            .all()
        )
    else:
        with db_session() as _s:
            rows = (
                _s.query(AgentEventRow)
                .filter(AgentEventRow.task_id == task_id, AgentEventRow.event_type == "TOOL_CALL_END")
                .order_by(AgentEventRow.seq)
                .all()
            )
    manifest: list[dict] = []
    for r in rows:
        try:
            p = json.loads(r.payload or "{}")
        except (TypeError, ValueError):
            continue
        tcid = p.get("tool_call_id")
        if not isinstance(tcid, str) or not tcid:
            continue
        res = p.get("result")
        content = _receipt_content_from_result(res)
        manifest.append(
            {"tool_call_id": tcid, "digest": _content_digest(content), "name": p.get("tool_call_name") or ""}
        )
    return manifest


def _receipt_content_from_result(result: Any) -> Any:
    """权威 result payload → SDK ToolMessage.content 对齐口径。

    实证形态（P1-1 探针）：
    - 主 Agent task_tool 回执：{"agent_id","output","success"} → content = output；
    - 业务工具/子代理回执：data 合并 dict 含 "content" 键（ToolOutput 合同）
      → content = data["content"]（JSON 字符串，与 ToolMessage.content 逐字节一致）；
    - 其他形态：原样返回（稳定序列化兜底）。
    """
    if isinstance(result, dict):
        if "output" in result and "agent_id" in result:
            return result.get("output")
        if "content" in result:
            return result.get("content")
    return result


def _interaction_payload(item: Any) -> dict:
    """R42/P1-B：SDK 中断 chunk → 交互持久化 payload（persist_interaction 合同）。

    `commit_interrupt` 写流的是 OutputSchema(type=INTERACTION, payload=
    InteractionOutput(id=<tool_call id>, value=ToolCallInterruptRequest))——
    question/context/options 都在 `payload.value` 里，直接拿 `item.payload`
    会丢光业务字段。这里按中断请求归一化为
    {tool_call_id, tool, question, context, options, kind}；
    已是 dict 形态（旧路径/测试构造）时原样接受。
    """
    payload = getattr(item, "payload", None)
    value = getattr(payload, "value", None)
    if hasattr(value, "message") and hasattr(value, "metadata"):
        metadata = dict(getattr(value, "metadata", None) or {})
        options = metadata.get("options")
        if not isinstance(options, list):
            options = [
                str(opt.get("label") or opt.get("value") or "")
                for opt in (getattr(value, "ui_options", None) or [])
                if isinstance(opt, dict)
            ]
        return {
            "tool_call_id": str(getattr(value, "tool_call_id", "") or getattr(payload, "id", "") or ""),
            "tool": str(getattr(value, "tool_name", "") or "request_human_review"),
            "question": str(getattr(value, "message", "") or "请人工复核"),
            "context": str(metadata.get("context") or ""),
            "options": options,
            "kind": str(metadata.get("kind") or "human_review"),
        }
    if isinstance(payload, dict):
        return payload
    return {}


def _state_tool_receipts(state: Any) -> list[dict]:
    """P1-1：SDK 恢复状态内 tool 回执（tool_call_id + content）列表。

    复用 _count_tool_receipts_in_state 的宽容遍历形态，返回
    [{"tool_call_id": <id>, "content": <str>}]（无 id 的回执以空串
    记录——对账时必失败于身份缺失，fail-closed）。
    """
    found: list[dict] = []
    seen_containers: list = []

    def _is_message_like(node: Any) -> bool:
        role = node.get("role") if isinstance(node, dict) else getattr(node, "role", None)
        return role is not None

    def _walk(obj: Any, depth: int) -> None:
        if depth > 8 or obj is None:
            return
        if any(obj is c for c in seen_containers):
            return
        if _is_message_like(obj):
            role = obj.get("role") if isinstance(obj, dict) else getattr(obj, "role", None)
            if role == "tool":
                tcid = obj.get("tool_call_id") if isinstance(obj, dict) else getattr(obj, "tool_call_id", None)
                content = obj.get("content") if isinstance(obj, dict) else getattr(obj, "content", None)
                found.append(
                    {
                        "tool_call_id": tcid if isinstance(tcid, str) else "",
                        "content": (
                            content
                            if isinstance(content, str)
                            else json.dumps(content, ensure_ascii=False, sort_keys=True, default=str)
                        ),
                    }
                )
            return  # 消息本体不再下钻
        if isinstance(obj, dict):
            seen_containers.append(obj)
            for v in obj.values():
                _walk(v, depth + 1)
            return
        if isinstance(obj, (list, tuple)):
            seen_containers.append(obj)
            for item in obj:
                _walk(item, depth)
            return
        seen_containers.append(obj)
        for attr in ("messages", "context", "global_state", "agent_state"):
            v = getattr(obj, attr, None)
            if v is not None:
                _walk(v, depth + 1)

    _walk(state, 0)
    return found


def _interaction_receipt_ids(task_id: str) -> set[str]:
    """FEAT-20261028-53 P1-1 边界补充：有持久化人工交互佐证的回执身份集合。

    request_human_review 工具回执的特殊路径：`__interaction__` chunk 在
    before_tool_call 写入，R33 流内执行屏障在消费到它时立即停泵——
    after_tool_call 的 tool_result 永远不会被消费持久化为 TOOL_CALL_END，
    但 SDK 已把该工具的 ToolMessage 写入状态并保存进检查点。恢复对账时
    该回执（如 call_review）不在 manifest 是结构性必然，非产物错配。

    判据（不放松 fail-closed）：回执 tool_call_id 必须能在本任务的
    持久化 HumanInteractionRow（context 尾部 `tool_call_id=<id>` 标记，
    persist_interaction 幂等判据同源）找到佐证——真实发生过人工交接的
    工具调用才放行；其余未知回执仍拒绝。
    """
    ids: set[str] = set()
    try:
        with db_session() as session:
            rows = (
                session.query(HumanInteractionRow)
                .filter(
                    HumanInteractionRow.tenant_id == "demo-tenant",
                    HumanInteractionRow.task_id == task_id,
                )
                .all()
            )
        for row in rows:
            ctx = row.context or ""
            marker = "tool_call_id="
            while marker in ctx:
                ctx = ctx[ctx.index(marker) + len(marker):]
                tcid = ctx.split(" | ")[0].strip()
                if tcid:
                    ids.add(tcid)
                # 下一个标记（幂等标记只追加在尾部，通常至多一个）
                nxt = ctx.find(marker)
                if nxt == -1:
                    break
                ctx = ctx[nxt:]
    except Exception:  # noqa: BLE001 - 读取失败按无佐证处理（fail-closed）
        return set()
    return ids


def _receipts_match_authority(
    state_receipts: list[dict], manifest: list[dict], *, task_id: str = ""
) -> tuple[bool, str]:
    """P1-1：SDK 恢复回执与权威 manifest 逐条对账。

    合同（R39 固定集合）：
    - 每条 SDK 回执须在 manifest 中找到同 tool_call_id 条目；
    - 每条命中条目的内容摘要须与 manifest digest 一致（错产物拒绝）；
    - 回执数量不得多于 manifest（同任务旧 run 的多余回执=时间错位）。
    空 manifest（保存时无权威事件可用）→ 不做产物对账（保持 S4/W1
    既有边界：计数与标签校验仍生效，不因历史检查点无 manifest 拒绝
    合法恢复——兼容 FEAT-50/51/52 旧检查点）。
    人工交接回执（request_human_review）受 R33 屏障结构性不落
    TOOL_CALL_END（见 _interaction_receipt_ids）：有持久化交互行佐证的
    该类回执只做身份放行（manifest 无 digest 可比对），其余仍逐条
    digest 对账。
    返回 (ok, detail)：ok=False 时 detail 为首个错配说明。
    """
    if not manifest:
        return (True, "")
    interaction_ids = _interaction_receipt_ids(task_id) if task_id else set()
    reconciled = [r for r in state_receipts if (r.get("tool_call_id") or "") not in interaction_ids]
    if len(reconciled) > len(manifest):
        # 非交互回执数量仍不得多于 manifest（交互回执不占 manifest 计数）
        return (False, f"state_receipts({len(state_receipts)}) > manifest({len(manifest)})")
    by_id: dict[str, list[dict]] = {}
    for m in manifest:
        by_id.setdefault(m.get("tool_call_id") or "", []).append(m)
    for rec in reconciled:
        tcid = rec.get("tool_call_id") or ""
        entries = by_id.get(tcid)
        if not entries:
            return (False, f"tool_call_id {tcid!r} not in authority manifest")
        digest = _content_digest(rec.get("content"))
        if not any(e.get("digest") == digest for e in entries):
            return (False, f"tool_call_id {tcid!r} content digest mismatch")
    return (True, "")


def _revoked_since_checkpoint(checkpoint_units: list[dict], client_id: str | None) -> list[dict]:
    """FEAT-20261028-52 W2：对照检查点快照与当前授权，返回已撤权单元。

    代际重验（R38 反例）：单元在快照中 granted，但当前不再可用
    （consent 变 withdrawn/pending、t_invalid 过期、软删 forgotten）。
    返回条目含 unit_id + 旧 consent + content 原文（P1-2 物理隔离锚点，
    供 redact 与审计留痕）。
    读取异常 → 返回 None（Memory 不可用时无法证明仍授权，按
    "验证不可用"处理——不注入旧记忆，也不冒充全部有效）。
    """
    if not checkpoint_units or not client_id:
        return []
    try:
        from ..memory import service as memory_service

        current = {m["unit_id"] for m in memory_service.usable_memories(client_id)}
    except Exception:  # noqa: BLE001
        return None  # type: ignore[return-value]
    revoked = [u for u in checkpoint_units if u.get("unit_id") not in current]
    return revoked


# ---------- FEAT-20261028-53 P1-2：撤权记忆物理隔离（R39 固定合同） ----------

# 撤权内容 redact 占位（不含撤权内容本身，不可逆推）
_WITHDRAWN_REDACT = "[memory:revoked]"


def _redact_out(content: Any, revoked_units: list[dict]) -> Any:
    """P1-2：事件行 result 内容 redact（权威事件与 SDK 状态保持一致口径）。

    SDK 检查点内 tool 回执被 redact 后，权威事件表 TOOL_CALL_END 的
    result 同步 redact（P1-1 manifest 对账基于权威事件重算——两侧
    一致才不误拒合法续接）。
    - str → 文本锚点 redact（digest 参与字段：output/content）；
    - dict/list → 递归（client_profile 回执 result.memories 为
      list[dict]，每个元素 content 含记忆原文；memory_note 等
      非摘要字段一并覆盖——锚点只在撤权内容出现处命中，其他字段原样）；
    - 其他类型原样返回。
    manifest 摘要仅取 result.content/output（str 口径），递归 redact
    不改变摘要对账语义（重算 manifest 与 redact 后事件同源）。
    """
    anchors = _withdrawn_content_anchors(revoked_units)
    if not anchors:
        return content
    if isinstance(content, str):
        out, _ = _redact_withdrawn_in_text(content, anchors)
        return out
    if isinstance(content, list):
        return [_redact_out(item, revoked_units) for item in content]
    if isinstance(content, dict):
        return {k: _redact_out(v, revoked_units) for k, v in content.items()}
    return content


def _withdrawn_content_anchors(revoked_units: list[dict]) -> list[str]:
    """P1-2：撤权单元的内容锚点集（覆盖消费链各转义形态）。

    SDK 检查点消息中撤权内容以多种形态出现：
    - 原文（子代理 answer 直接引用）；
    - 去指令化形态（sanitize_untrusted 替换 "[已移除:疑似注入指令]"）；
    - JSON 嵌套转义（client_profile 回执 content 字段，ensure_ascii=False
      下中文不转义、引号转 \"）。
    锚点取「内容中最长不变片段」——选择单元内容 1/3 处的连续片段
    （避开首部易被改写区与尾部 nonce），对所有形态共通（JSON 转义
    不改变中文字符本身）。片段长度按内容缩放：
    - <12 字符：整段内容作为锚点（短内容同样必须可被物理隔离——旧实现
      返回空锚点导致 noop_no_anchor，撤权内容仍进入恢复模型输入）；
    - 12—35 字符：第 10 字符起 12 字符片段（不足则截到末尾）；
    - ≥36 字符：1/3 处起 24 字符片段。
    """
    anchors: list[str] = []
    for u in revoked_units or []:
        content = u.get("content")
        if not isinstance(content, str) or not content:
            continue
        if len(content) < 12:
            fragment = content
        elif len(content) < 36:
            start = min(10, max(0, len(content) - 12))
            fragment = content[start: start + 12]
        else:
            start = len(content) // 3
            fragment = content[start: start + 24]
        if fragment and fragment not in anchors:
            anchors.append(fragment)
    return anchors


def _redact_withdrawn_in_text(text: str, anchors: list[str]) -> tuple[str, int]:
    """P1-2：文本级 redact——把锚点命中处整段替换为撤销占位。

    替换策略：对每个锚点命中，向两侧扩展到最近的空白/标点边界，
    替换 [memory:revoked:<hash>]（可审计但不可还原原文）。
    占位符用锚点的 SHA256 前 12 位（不含锚点原文——占位若含锚点
    子串，find 会再次命中造成自吞噬循环）。
    返回 (新文本, 命中次数)。
    """
    import hashlib

    if not text or not anchors:
        return (text, 0)
    n = 0
    out = text
    for a in anchors:
        while True:
            idx = out.find(a)
            if idx < 0:
                break
            # 向左扩展：吞掉紧邻的非空白前缀（同一段落片段）
            lo = idx
            while lo > 0 and not out[lo - 1].isspace() and idx - lo < 64:
                lo -= 1
            # 向右扩展：吞掉锚点后同段尾部（到空白或 64 字符）
            hi = idx + len(a)
            while hi < len(out) and not out[hi].isspace() and hi - idx < 96:
                hi += 1
            tag = f"[memory:revoked:{hashlib.sha256(a.encode('utf-8')).hexdigest()[:12]}]"
            out = out[:lo] + tag + out[hi:]
            n += 1
    return (out, n)


def _redact_withdrawn_in_state(state: Any, revoked_units: list[dict]) -> int:
    """P1-2：SDK 检查点状态内物理 redact 撤权内容（就地改写）。

    遍历状态中所有可达消息（复用 _state_tool_receipts 宽容遍历形态），
    对 role in {tool, assistant, user} 的消息 content 字符串做锚点 redact
    ——撤权内容出现在：client_profile 回执（tool）、子代理收尾 answer
    （assistant）、以及可能的派生摘要（assistant）。返回总命中次数
    （0 = 无撤权内容残留；异常形态吞掉后返回 0 并由调用方以
    声明注入兜底——不中断任务）。
    """
    anchors = _withdrawn_content_anchors(revoked_units)
    if not anchors:
        return 0
    hits = 0
    seen_containers: list = []

    def _redact_msg(m: Any) -> None:
        nonlocal hits
        role = m.get("role") if isinstance(m, dict) else getattr(m, "role", None)
        if role not in ("tool", "assistant", "user"):
            return
        content = m.get("content") if isinstance(m, dict) else getattr(m, "content", None)
        if not isinstance(content, str) or not content:
            return
        new_content, n = _redact_withdrawn_in_text(content, anchors)
        if n:
            if isinstance(m, dict):
                m["content"] = new_content
            else:
                try:
                    m.content = new_content
                except Exception:  # noqa: BLE001 - 只读对象（形态漂移），跳过
                    return
            hits += n

    def _is_message_like(node: Any) -> bool:
        role = node.get("role") if isinstance(node, dict) else getattr(node, "role", None)
        return role is not None

    def _walk(obj: Any, depth: int) -> None:
        if depth > 8 or obj is None:
            return
        if any(obj is c for c in seen_containers):
            return
        if _is_message_like(obj):
            _redact_msg(obj)
            return
        if isinstance(obj, dict):
            seen_containers.append(obj)
            for v in obj.values():
                _walk(v, depth + 1)
            return
        if isinstance(obj, (list, tuple)):
            seen_containers.append(obj)
            for item in obj:
                _walk(item, depth)
            return
        seen_containers.append(obj)
        for attr in ("messages", "context", "global_state", "agent_state"):
            v = getattr(obj, attr, None)
            if v is not None:
                _walk(v, depth + 1)

    try:
        _walk(state, 0)
    except Exception:  # noqa: BLE001 - redact 失败不阻断恢复链
        return hits
    return hits


async def _redact_withdrawn_from_checkpoint(task_id: str, revoked_units: list[dict]) -> dict:
    """P1-2：从 SDK 持久检查点读取状态 → redact 撤权内容 → 写回。

    与 _resume_state_gap 同一读取/反序列化路径（同键、同 AgentStorage
    接口）。写回后 SDK 恢复流程读到的即为 redact 后状态——撤权内容
    物理不进入模型活动上下文（R39 合同："旧 ReAct 消息/子 Agent 摘要
    中的撤销内容不得进入模型输入；不能只加 Prompt 提示"）。
    返回 {"hits": <命中次数>, "status": <ok|noop|unavailable>}：
    - unavailable：非 Persistence 检查点/读取失败（测试 InMemory 注入等
      形态）——调用方保留声明注入兜底，不中断；
    - noop：有撤权但状态中无锚点命中（内容形态漂移或旧检查点无
      content 锚点）——同样由声明注入兜底，显式留痕。
    幂等：重复 redact 无害（占位符不含锚点）。
    """
    from openjiuwen.core.session.checkpointer import CheckpointerFactory, SESSION_NAMESPACE_AGENT

    from .runtime import MAIN_AGENT_RECOVERY_ID

    cp_obj = CheckpointerFactory.get_checkpointer()
    agent_storage = getattr(cp_obj, "_agent_storage", None)
    if agent_storage is None:
        return {"hits": 0, "status": "unavailable"}
    session_id = f"task-{task_id}"
    dump_type_key = f"{session_id}:{SESSION_NAMESPACE_AGENT}:{MAIN_AGENT_RECOVERY_ID}:agent_state_blobs_dump_type"
    blob_key = f"{session_id}:{SESSION_NAMESPACE_AGENT}:{MAIN_AGENT_RECOVERY_ID}:agent_state_blobs"
    # SDK AgentStorage 未公开 KV/反序列化访问器，按属性名取用（SDK 升级需同步核对）
    kv_store = getattr(agent_storage, "_kv_store")
    dump_type_val = await kv_store.get(dump_type_key)
    blob_val = await kv_store.get(blob_key)
    if dump_type_val is None or blob_val is None:
        return {"hits": 0, "status": "unavailable"}
    state = getattr(agent_storage, "_deserialize_state")(dump_type_val, blob_val)
    if state is None:
        return {"hits": 0, "status": "unavailable"}
    anchors = _withdrawn_content_anchors(revoked_units)
    if not anchors:
        return {"hits": 0, "status": "noop_no_anchor"}
    hits = _redact_withdrawn_in_state(state, revoked_units)
    if hits <= 0:
        return {"hits": 0, "status": "noop"}
    # 序列化写回（SDK AgentStorage 同语义：pickle → base64）
    import base64
    import pickle

    blob_new = base64.b64encode(pickle.dumps(state)).decode()
    await kv_store.set(blob_key, blob_new)
    return {"hits": hits, "status": "ok"}


def _task_cancelled(task_id: str) -> bool:
    with db_session() as session:
        row = session.get(AgentTaskRow, task_id)
        return row is not None and row.state == "cancelled"


async def _resume_state_gap(task_id: str) -> tuple[str, int] | None:
    """FEAT-20261028-50 S4：恢复未命中检测（R35 §5.4）。

    FEAT-20261028-51 S1（R36 P1 升级）：键存在不等于恢复了有效证据——
    R36 反例证实 blob 不可反序列化时 SDK recover 静默返回 None，任务仍
    succeeded。本守卫升级为与 SDK recover 同一路径的实际校验：
    读取 blob → 反序列化 → 确认消息容器含 tool 回执（role=tool ≥1，
    即恢复后模型输入会带前次工具产物的最小证据）。

    返回值：
    - None：无产物预期（新任务合法空上下文）/ 状态在盘且证据有效 /
      非 Persistence 检查点（测试注入 InMemory，保守放行——S4 原边界）；
    - ("resume_state_missing", expected)：状态键/值缺失；
    - ("resume_state_invalid", expected)：状态在盘但不可用（坏 blob/
      解码失败/证据不符）——R36 反例形态。
    调用方 fail-closed。

    键合同与 SDK AgentStorage._build_state_keys 一致：
    task-<task_id>:agent:<pba-main>:agent_state_blobs。
    """
    with db_session() as session:
        row = session.get(AgentTaskRow, task_id)
        if row is None or not row.check_point:
            return None
        try:
            cp = json.loads(row.check_point)
        except (TypeError, ValueError):
            return None
        expected = cp.get("prev_tool_results") or 0
        if expected < 1:
            # 无既有产物预期：合法空上下文（S4 不误伤新任务）
            return None
    try:
        from openjiuwen.core.session.checkpointer import CheckpointerFactory, SESSION_NAMESPACE_AGENT

        from .runtime import MAIN_AGENT_RECOVERY_ID

        cp_obj = CheckpointerFactory.get_checkpointer()
        agent_storage = getattr(cp_obj, "_agent_storage", None)
        if agent_storage is None:
            # 非 Persistence 检查点（如测试注入 InMemory）：不做未命中判定
            return None
        session_id = f"task-{task_id}"
        dump_type_key = f"{session_id}:{SESSION_NAMESPACE_AGENT}:{MAIN_AGENT_RECOVERY_ID}:agent_state_blobs_dump_type"
        blob_key = f"{session_id}:{SESSION_NAMESPACE_AGENT}:{MAIN_AGENT_RECOVERY_ID}:agent_state_blobs"
        # FEAT-20261028-51 S1：实际读取两键（非存在性探针）——
        # 键存在但值丢失/为空同样算状态不可用
        # SDK AgentStorage 未公开 KV/反序列化访问器，按属性名取用（升级需同步核对）
        kv_store = getattr(agent_storage, "_kv_store")
        dump_type_val = await kv_store.get(dump_type_key)
        blob_val = await kv_store.get(blob_key)
        if dump_type_val is None and blob_val is None:
            return ("resume_state_missing", int(expected))  # 状态缺失
        if dump_type_val is None or blob_val is None:
            # 部分缺失（含键存在值丢失）：状态不可用
            return ("resume_state_invalid", int(expected))
        # 反序列化（SDK AgentStorage._deserialize_state 同语义：str→base64→pickle）
        state = getattr(agent_storage, "_deserialize_state")(dump_type_val, blob_val)
        if state is None:
            # SDK recover 的实际结果：解码失败/空（R36 反例形态）
            return ("resume_state_invalid", int(expected))
        # FEAT-20261028-52 W1（R38/HUMAN-WAIT-HANDSHAKE 归属对账）：
        # 键前缀正确不等于内容归属正确——迁移/复制/串写可能把其他任务的
        # 有效 blob 放进本任务键。恢复前对账 blob 实际承载的会话归属标识
        # （恢复 manifest 合同：conversation_ref==task-{task_id}）。
        # 提取不到归属标识 → 无法证明归属 → 按 invalid 拒绝（fail-closed）。
        owner = _state_owner_ref(state)
        if owner is not None and owner != session_id:
            return ("resume_state_invalid", int(expected))
        if owner is None:
            return ("resume_state_invalid", int(expected))
        # 最小证据校验：恢复状态须含前次工具回执（role=tool）
        if _count_tool_receipts_in_state(state) < 1:
            return ("resume_state_invalid", int(expected))
        # FEAT-20261028-53 P1-1（R39：归属标签合法但必要产物错配须拒绝）：
        # 标签相等不能替代真实产物归属——检查点保存的权威 manifest
        # （tool_call_id + 产物摘要）与 SDK 状态内实际恢复的回执逐条
        # 对账。错产物（其他任务的有效 blob 被改标签放入本任务键）/
        # 同任务旧 run 回执均在此拒绝（fail-closed）。
        manifest = cp.get("tool_receipts") or (cp.get("recovery_manifest") or {}).get("tool_receipts") or []
        if isinstance(manifest, list) and manifest:
            ok, mismatch = _receipts_match_authority(_state_tool_receipts(state), manifest, task_id=task_id)
            if not ok:
                _RECEIPT_MISMATCH_DETAIL[task_id] = mismatch
                return ("resume_artifact_mismatch", int(expected))
        return None  # 状态在盘、归属/产物对账通过且证据有效：正常续接
    except Exception:  # noqa: BLE001 - 检查失败不阻断流（保守放行，恢复路径由 SDK 自身处理）
        return None


# P1-1：最近一次产物对账错配明细（任务级，供事件 detail 透出后清理）
_RECEIPT_MISMATCH_DETAIL: dict[str, str] = {}


def _state_owner_ref(state: Any) -> str | None:
    """FEAT-20261028-52 W1：从恢复状态提取会话归属标识。

    SDK 持久化 AgentState 实际形态（探针实证 0.1.19.post2）：
    {"global_state": {"skill_use": ..., "context": {...}},
     "agent_state": {"__interactive_input__": [{"conversation_id":
       "task-<id>", ...}]}}
    ——归属标识实际承载在 agent_state.__interactive_input__ 列表条目的
    conversation_id 字段（等待人工时由交互层写入）。
    提取规则（宽容形态，防 SDK 版本演进漂移）：
    - 顶层/global_state dict：查 session_id/conversation_id/conversation_ref；
    - agent_state.__interactive_input__：条目 dict 的 conversation_id；
    - 提取不到 → None（调用方按归属不可证处理，fail-closed）。
    """
    _ownership_keys = ("session_id", "conversation_id", "conversation_ref")

    def _from_mapping(m: Any) -> str | None:
        for k in _ownership_keys:
            v = m.get(k) if isinstance(m, dict) else getattr(m, k, None)
            if isinstance(v, str) and v:
                return v
        return None

    for candidate in (state, getattr(state, "global_state", None)):
        if candidate is None:
            continue
        found = _from_mapping(candidate)
        if found is not None:
            return found
    # 真实形态：agent_state.__interactive_input__[].conversation_id
    agent_state = state.get("agent_state") if isinstance(state, dict) else getattr(state, "agent_state", None)
    if isinstance(agent_state, dict):
        interactive = agent_state.get("__interactive_input__")
        if isinstance(interactive, (list, tuple)):
            for entry in interactive:
                if isinstance(entry, dict):
                    v = entry.get("conversation_id") or entry.get("session_id")
                    if isinstance(v, str) and v:
                        return v
                else:
                    v = getattr(entry, "conversation_id", None) or getattr(entry, "session_id", None)
                    if isinstance(v, str) and v:
                        return v
    return None


def _count_tool_receipts_in_state(state: Any) -> int:
    """FEAT-20261028-51 S1：恢复状态中 tool 回执计数（宽容形态匹配）。

    SDK pickle 状态实测形态（诊断证实）：
    state = {"global_state": {"context": {"default_context_id": {"messages":
    [UserMessage, AssistantMessage, ToolMessage, ...]}}}, "agent_state": ...}
    ——消息容器深度 4 层，消息本体是带 .role 属性的对象。

    计数语义：可达消息（dict 或对象）中 role=="tool" 的数量，与
    runtime._tool_result_count 一致；覆盖 dict 消息、对象消息、
    dict/对象容器形态（SDK 版本演进宽容）。无匹配返回 0（由调用方
    判定证据不足——不因形态未知而自动放行坏状态）。
    """
    n = 0
    seen_containers: list = []

    def _count_msg(m: Any) -> None:
        nonlocal n
        role = m.get("role") if isinstance(m, dict) else getattr(m, "role", None)
        if role == "tool":
            n += 1

    def _is_message_like(node: Any) -> bool:
        role = node.get("role") if isinstance(node, dict) else getattr(node, "role", None)
        return role is not None

    def _walk(obj: Any, depth: int) -> None:
        if depth > 8 or obj is None:
            return
        if any(obj is c for c in seen_containers):
            return
        if _is_message_like(obj):
            _count_msg(obj)
            return  # 消息本体不再下钻（避免遍历消息内部内容）
        if isinstance(obj, dict):
            seen_containers.append(obj)
            for v in obj.values():
                _walk(v, depth + 1)
            return
        if isinstance(obj, (list, tuple)):
            seen_containers.append(obj)
            for item in obj:
                _walk(item, depth)
            return
        # 对象容器（AgentState 等形态）
        seen_containers.append(obj)
        for attr in ("messages", "context", "global_state", "agent_state"):
            v = getattr(obj, attr, None)
            if v is not None:
                _walk(v, depth + 1)

    _walk(state, 0)
    return n


def _max_persisted_seq(task_id: str) -> int:
    """G14：task 级持久游标——恢复/重跑从既有最大 seq 续接，不重置为 0。"""
    with db_session() as session:
        row = (
            session.query(AgentEventRow)
            .filter(AgentEventRow.task_id == task_id)
            .order_by(AgentEventRow.seq.desc())
            .first()
        )
        return row.seq if row is not None else 0


def _finish_task(task_id: str, state: str, error_code: str | None = None,
                 error_message: str | None = None, result: str | None = None) -> None:
    with db_session() as session:
        row = session.get(AgentTaskRow, task_id)
        if row is None:
            return
        # 取消后的迟到结果不覆写终态（REQ-0073）
        if row.state in ("succeeded", "failed", "cancelled"):
            return
        row.state = state
        row.error_code = error_code
        row.error_message = error_message
        row.result_ref = result
        row.updated_at = utcnow().isoformat()
        if result:
            row.check_point = json.dumps({"final_output": result[:2000]}, ensure_ascii=False)
        session.add(row)
        session.commit()
    # G14：成功/失败终态同样释放容量额度，与取消端点同一生命周期
    # （FEAT-20261027-47：按 task_id 幂等释放，不双重释放）
    if state in ("succeeded", "failed"):
        get_capacity_guard().release("demo-tenant", task_id)


def _client_holdings_summary(client_id: str) -> list[dict]:
    """R05 §6.1：服务端解析的持仓摘要（市值/类别/可售/流动性标志）。"""
    with db_session() as session:
        holding_rows = (
            session.query(HoldingRow)
            .filter(HoldingRow.tenant_id == "demo-tenant", HoldingRow.client_id == client_id)
            .all()
        )
    summary: list[dict] = []
    for h in holding_rows:
        hp = json.loads(h.payload or "{}")
        mv = (float(hp.get("quantity") or 0)) * (float((hp.get("price") or {}).get("amount") or 0))
        summary.append(
            {
                "asset_id": hp.get("asset_id"),
                "asset_class": hp.get("asset_class"),
                "market_value_wan": round(mv, 2),
                "tradable": hp.get("tradable"),
                "illiquid": hp.get("illiquid"),
            }
        )
    return summary


def build_enriched_query(query: str, client_id: str | None, profile: dict | None) -> str:
    """R05 §6.1：注入服务端解析的授权客户上下文（画像 + 持仓摘要）。

    不再只附 client_id 让模型自行猜测客户资料；上下文由服务端注入，
    模型无法自报其他客户资料，权威数值仍须来自确定性引擎。
    """
    if not client_id:
        return query
    holdings_json = json.dumps(_client_holdings_summary(client_id), ensure_ascii=False, default=str)
    profile_json = json.dumps(profile or {}, ensure_ascii=False, default=str)
    return (
        f"{query}\n"
        f"[client_context 授权快照（服务端注入）] client_id={client_id}\n"
        f"画像: {profile_json[:2400]}\n"
        f"持仓: {holdings_json[:2400]}\n"
        "（以上为当前授权客户的资料快照；不得引用或虚构其他客户信息；"
        "权威数值必须来自确定性引擎，不得自行心算冒充引擎输出。）"
    )


async def run_agent_stream(task_id: str, query: str, client_id: str | None = None,
                           model_mode: str | None = None, exec_ctx: Any = None) -> AsyncIterator[str]:
    """AG-UI SSE 生成器。

    openjiuwen 运行时依赖 current_session ContextVar：`__anext__` 必须在单一
    asyncio 任务上下文中调用（wait_for 会复制上下文导致 token 跨上下文 reset）。
    因此用队列泵：后台任务纯 `async for` 消费流，主生成器带超时出队发心跳。

    FEAT-20261025-39 S1（R28 §3.1）：执行上下文在本生成器内部绑定——
    ContextVar 的 set/reset 与被迭代的异步生成器同生命周期（绑定早于
    Agent 装配与 pump/子任务创建，finally 覆盖完成/异常/取消/断开）。
    agents.py 通过 bound_stream 包装传入 exec_ctx；直调（无上下文）时
    显式 RUN_ERROR——Agent 入口上下文缺失不得当作无身份合法 standalone。
    """
    from .execution_context import bind_run_id, get_execution_context, set_execution_context, reset_execution_context

    run_id = new_id("run")
    if exec_ctx is not None:
        bind_run_id(exec_ctx, run_id)
    else:
        ctx_probe = get_execution_context()
        if ctx_probe is None:
            # Agent 执行入口上下文缺失：fail-closed（不能以无身份跑完整链）
            rec0 = ev.EventRecorder(task_id, run_id, model_mode=model_mode or "real_llm", sink=_persist(task_id))
            rec0.run_started()
            err0 = rec0.run_error(
                "execution_context_missing: Agent 执行入口未绑定服务端执行上下文（SSE 入口必须经 agents.py 绑定；无身份任务不得执行）"
            )
            _finish_task(task_id, "failed", error_code="execution_context_missing", error_message="Agent 执行入口未绑定执行上下文")
            yield err0.to_sse()
            return
        exec_ctx = ctx_probe
    # ContextVar 绑定覆盖整个生成器生命周期（含 GeneratorExit/取消）
    _ctx_token = set_execution_context(exec_ctx)
    try:
        # FEAT-20261029-55（R41/C3）：用户模拟器多轮——任务因待答交互暂停且
        # 变体声明了多轮用户输入时，以模拟用户身份受权答复后在同一 HTTP 流内
        # 续接执行（真实落库 + 真实第二 run，不是伪造轮次）。
        while True:
            async for sse in _run_agent_stream_inner(
                task_id, query, client_id=client_id, model_mode=model_mode, run_id=run_id
            ):
                yield sse
            if not _answer_with_user_simulator(task_id, exec_ctx):
                break
    finally:
        reset_execution_context(_ctx_token)


async def _run_agent_stream_inner(task_id: str, query: str, client_id: str | None,
                                  model_mode: str | None, run_id: str) -> AsyncIterator[str]:
    """S1 拆分：原 run_agent_stream 主体（exec_ctx 已由外层绑定）。

    R34/CHECKPOINT-RUN-CROSSTALK：run_id 只经本函数参数与 ExecutionContext
    传递；_set_task_waiting(task_id, run_id) 显式消费，无模块级全局。
    R34 P1-2：装配前确保持久检查点挂载（SDK 会话状态跨进程恢复）。
    """
    # 装配失败（real_llm 未配置等）→ RUN_ERROR 而非静默回退（REQ-0070）
    try:
        agent, mode = assemble_agent(model_mode=model_mode)
    except Exception as exc:  # noqa: BLE001
        rec = ev.EventRecorder(task_id, run_id, model_mode=model_mode or "real_llm", sink=_persist(task_id))
        rec.run_started()
        err = rec.run_error(f"agent_assembly_failed: {exc}")
        _finish_task(task_id, "failed", error_code="agent_assembly_failed", error_message=str(exc))
        yield err.to_sse()
        return

    # G14：task 级持久游标续接——恢复/重跑从既有最大 seq 之后继续，重放 after= 不丢事件
    rec = ev.EventRecorder(task_id, run_id, model_mode=mode, sink=_persist(task_id))
    rec.resume_from(_max_persisted_seq(task_id))
    started = rec.run_started()
    yield started.to_sse()

    # G13：四时钟实例化，约束真实 SSE 循环
    clocks = Clocks()
    clocks.touch_transport()
    clocks.touch_progress()

    # ---- G07：client_id 进入实际运行上下文，dispatch 路由/注入清洗被消费 ----
    # 1. 意图路由（dispatch.route）消费 query；E05 上下文只携带当前客户画像
    routed = route(query)
    # 2. 客户上下文构建（E05：其他客户不进入上下文）
    client_profiles: dict[str, dict] = {}
    if client_id:
        from ..db import ClientProfileRow

        with db_session() as session:
            row = (
                session.query(ClientProfileRow)
                .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == client_id)
                .first()
            )
            if row is not None:
                client_profiles[client_id] = json.loads(row.payload or "{}")
    ctx = build_task_context(client_id or "", client_profiles, query)
    # 3. 透出客户上下文与路由为 CUSTOM 事件（可观测，不含其他客户信息）
    yield rec.emit(
        ev.AguiEvent(
            type="CUSTOM",
            agent="main",
            value={
                "name": "pb.context.v1",
                "client_id": ctx["client_id"],
                "profile_present": ctx["profile"] is not None,
                "route": {
                    "intent": routed.intent,
                    "skill": routed.skill,
                    "subagent": routed.subagent,
                    "confidence": routed.confidence,
                },
                "injection_blocked": routed.injection_blocked,
            },
        )
    ).to_sse()

    rec.snapshot_progress("assembled")
    yield rec.events[-1].to_sse()

    # G07 + R05 §6.1：查询携带服务端解析的授权客户上下文（画像+持仓摘要）
    enriched_query = build_enriched_query(query, client_id, ctx.get("profile"))
    # R31/HUMAN-WAIT-HANDSHAKE：答复续接——存在已答复交互（本任务曾 waiting）
    # 时透出答复来源 CUSTOM 事件（事件含答复来源与恢复引用），并把答复
    # 注入 query（模型按"人工已答复 X"推进收尾；mock 剧本据此收尾）。
    answered_injections: list[dict] = []
    with db_session() as session:
        _itx_rows = (
            session.query(HumanInteractionRow)
            .filter(
                HumanInteractionRow.tenant_id == "demo-tenant",
                HumanInteractionRow.task_id == task_id,
                HumanInteractionRow.state == "answered",
            )
            .order_by(HumanInteractionRow.created_at)
            .all()
        )
        answered_injections = [
            {
                "interaction_id": r.interaction_id,
                "question": r.question,
                "answer": r.answer,
                "answered_by": r.answered_by,
                "answered_at": r.answered_at,
                "prev_run_id": r.run_id,
            }
            for r in _itx_rows
        ]
    if answered_injections:
        for itx in answered_injections:
            yield rec.emit(
                ev.AguiEvent(
                    type="CUSTOM",
                    agent="main",
                    value={
                        "name": "pb.human_answer.v1",
                        "interaction_id": itx["interaction_id"],
                        "question": itx["question"],
                        "answer": itx["answer"],
                        "answered_by": itx["answered_by"],
                        "answered_at": itx["answered_at"],
                        "resume_ref": {"prev_run_id": itx["prev_run_id"], "run_id": run_id},
                    },
                )
            ).to_sse()
        answers_text = "；".join(f"{a['answered_by']}：{a['answer']}" for a in answered_injections)
        enriched_query = (
            f"{enriched_query}\n"
            f"[人工已答复（R31 受权答复续接）] {answers_text}\n"
            "（以上为有权人对前一轮人工复核的正式答复；据此继续并完成收尾交付。）"
        )
        # FEAT-20261028-50 S4（R35 §5.4 恢复未命中保护）：明确恢复任务
        # 在 SDK 检查点状态缺失时不得无依据 succeeded——续接前核对持久
        # 化键（session:agent:task-<id>:pba-main:agent_state_blobs）存在。
        # 未命中 → RUN_ERROR resume_state_missing（可重试），不把人工答复
        # 注入当作原产物已存在；新任务（无既有产物预期）不受影响。
        gap = await _resume_state_gap(task_id)
        if gap is not None:
            # FEAT-20261028-51 S1（R36 P1）：区分"状态缺失"与"状态在盘但不可用"
            # （坏 blob/解码失败/证据不符）——后者按 resume_state_invalid 收口，
            # 与缺键同 fail-closed 路径，不改变可重试语义。
            # FEAT-20261028-53 P1-1（R39）：新增 resume_artifact_mismatch——
            # 归属标签合法但恢复的 tool 回执与权威 manifest 不符（错产物/
            # 同任务旧 run），同 fail-closed，detail 透出错配明细。
            reason, gap_expected = gap
            mismatch_detail = _RECEIPT_MISMATCH_DETAIL.pop(task_id, "") if reason == "resume_artifact_mismatch" else ""
            detail = (
                "任务曾等待人工且已有前次工具回执，但 SDK 持久检查点无本会话恢复状态（检查点库缺失/损坏或迁移未绑定）；为避免无依据收尾，本次续接停止，可重试或补证后恢复"
                if reason == "resume_state_missing"
                else (
                    f"恢复状态归属标签合法，但工具回执与权威事件 manifest 对账失败（{mismatch_detail}）——归属标签不能替代真实产物归属；为避免消费错产物，本次续接停止，可重试或补证后恢复"
                    if reason == "resume_artifact_mismatch"
                    else "SDK 持久检查点状态在盘但不可用（无法反序列化或缺少前次工具回执证据）；存在键不等于恢复了有效证据，为避免无依据收尾，本次续接停止，可重试或补证后恢复"
                )
            )
            yield rec.emit(
                ev.AguiEvent(
                    type="CUSTOM",
                    agent="main",
                    value={
                        "name": "pb.resume.gap.v1",
                        "reason": reason,
                        "expected_prev_tool_results": gap_expected,
                        "detail": detail,
                        **({"artifact_mismatch": mismatch_detail} if mismatch_detail else {}),
                        "retryable": True,
                    },
                )
            ).to_sse()
            err = rec.run_error(
                f"{reason}: 期望前次工具回执 {gap_expected} 条，但 task-{task_id} 会话恢复状态缺失或不可用"
                if reason != "resume_artifact_mismatch"
                else f"{reason}: 期望前次工具回执 {gap_expected} 条，恢复回执与权威 manifest 不符（{mismatch_detail}）"
            )
            _finish_task(
                task_id,
                "failed",
                error_code=reason,
                error_message=(
                    "SDK 持久检查点恢复状态与权威产物对账失败（resume gap）"
                    if reason == "resume_artifact_mismatch"
                    else "SDK 持久检查点无本会话恢复状态（resume gap）"
                ),
            )
            yield err.to_sse()
            return
        # FEAT-20261028-52 W2（R38/MEMORY-WITHDRAWN-CHECKPOINT）：续接 run
        # 启动前 consent 代际重验——检查点快照中 granted 的记忆单元，
        # 对照当前授权集合：撤权/过期/删除的 unit 不再有权进入本 run 的
        # 模型输入。
        # FEAT-20261028-53 P1-2（R39 剩余）：撤权内容不得进入模型活动
        # 上下文与最终采用——只加 Prompt 不足以关闭（R39 反例：旧 nonce
        # 仍含在最终 SSE）。修复：代际重验命中撤权后，先在 SDK 持久检查点
        # 状态内物理 redact（tool 回执/子代理 answer/派生摘要中的撤权
        # 内容 → [memory:revoked:...] 占位，写回后 SDK 恢复读到的即为
        # redact 后状态），声明注入仅作辅助解释（不能替代权限）。
        _revoked: list[dict] | None = []
        try:
            with db_session() as session:
                row = session.get(AgentTaskRow, task_id)
                _cp = json.loads(row.check_point or "{}") if row is not None and row.check_point else {}
            _ckpt_units = _cp.get("memory_units") or []
            if _ckpt_units:
                _revoked = _revoked_since_checkpoint(_ckpt_units, client_id)
        except Exception:  # noqa: BLE001
            _revoked = []
        if _revoked is None:
            # 验证不可用（Memory 读取异常）：无法证明快照单元仍授权
            # ——按"验证不可用"显性留痕（不静默放行旧记忆，也不中断任务）
            yield rec.emit(
                ev.AguiEvent(
                    type="CUSTOM",
                    agent="main",
                    value={"name": "pb.memory.recheck.v1", "status": "unavailable", "client_id": client_id or ""},
                )
            ).to_sse()
            enriched_query = (
                f"{enriched_query}\n"
                "[记忆授权重验不可用（R38/W2）] 记忆服务当前不可用，无法核实既有记忆单元的授权状态；"
                "本续接不得引用先前记忆内容推进结论，权威数值以确定性引擎与画像快照为准。"
            )
        elif _revoked:
            # P1-2：物理 redact（先于声明注入——权限是事实，不是提示）
            _redact_report: dict = {}
            try:
                _redact_report = await _redact_withdrawn_from_checkpoint(task_id, _revoked)
            except Exception as _re:  # noqa: BLE001 - redact 失败不阻断续接（声明兜底）
                _redact_report = {"hits": 0, "status": f"error:{type(_re).__name__}"}
            # redact 命中即同步重算权威 manifest（P1-1 对账须与 redact 后
            # 状态一致，否则续接守卫会因 digest 漂移拒绝合法续接）
            if _redact_report.get("status") == "ok":
                try:
                    with db_session() as session:
                        row = session.get(AgentTaskRow, task_id)
                        if row is not None and row.check_point:
                            cp_now = json.loads(row.check_point)
                            # R44/C（REQ-0067 残余）：同一 tool_call_id 的两个
                            # 规范回执投影——TOOL_CALL_END.result（评分链读）
                            # 与 TOOL_CALL_RESULT.content（AG-UI 标准回放读）
                            # ——必须以同一撤权锚点同源脱敏，避免同库出现
                            # "旧帧已脱敏、新帧仍原文"的矛盾表示。
                            for r in session.query(AgentEventRow).filter(
                                AgentEventRow.task_id == task_id,
                                AgentEventRow.event_type.in_(("TOOL_CALL_END", "TOOL_CALL_RESULT")),
                            ).all():
                                p = json.loads(r.payload or "{}")
                                if r.event_type == "TOOL_CALL_END":
                                    res = p.get("result")
                                    if res is None:
                                        continue
                                    # P1-2：整个 result 递归 redact——
                                    # client_profile 回执 result.memories 为
                                    # list[dict]（每元素 content 含记忆原文），
                                    # 只覆盖 output/content 会漏 marker 残留
                                    p["result"] = _redact_out(res, _revoked)
                                else:
                                    content = p.get("content")
                                    if not isinstance(content, str) or not content:
                                        continue
                                    # 结构化优先：原 content 为 result 的 JSON
                                    # 序列化（tool_call_end 同源投影）——先还原
                                    # 再递归脱敏并重新序列化，避免文本级替换
                                    # 吞掉引号/括号破坏 JSON 结构
                                    try:
                                        parsed = json.loads(content)
                                    except (TypeError, ValueError):
                                        p["content"] = _redact_out(content, _revoked)
                                    else:
                                        p["content"] = json.dumps(
                                            _redact_out(parsed, _revoked), ensure_ascii=False, default=str
                                        )
                                r.payload = json.dumps(p, ensure_ascii=False)
                                session.add(r)
                            session.flush()
                            # manifest 在事件 redact 之后重算（与 redact 后
                            # 事件表同源——两侧一致，对账不误拒）；传入当前
                            # session（未提交事务内重算，自开新 session 看不到）
                            fresh_manifest = _authority_tool_receipts(task_id, session)
                            cp_now["tool_receipts"] = fresh_manifest
                            (cp_now.get("recovery_manifest") or {}).update({"tool_receipts": fresh_manifest})
                            row.check_point = json.dumps(cp_now, ensure_ascii=False)
                            session.add(row)
                            session.commit()
                except Exception:  # noqa: BLE001 - manifest 同步失败由对账守卫兜底
                    pass
            revoked_ids = ", ".join(u.get("unit_id", "?") for u in _revoked)
            # R43/R38 C：无法证明撤权内容已物理清除（无锚点/零命中/检查点状态
            # 不可读）→ 不得消费恢复（fail-closed）：不发任何模型输出，显式
            # RUN_ERROR + 任务 failed，避免"声明兜底 + 旧内容仍进模型输入"。
            _unproven = _redact_report.get("status") != "ok"
            yield rec.emit(
                ev.AguiEvent(
                    type="CUSTOM",
                    agent="main",
                    value={
                        "name": "pb.memory.recheck.v1",
                        "status": "revoked",
                        "revoked_units": [{"unit_id": u.get("unit_id"), "consent": u.get("consent")} for u in _revoked],
                        "redaction": _redact_report,
                        "note": (
                            "检查点快照中的 granted 单元当前已撤权/过期/删除；"
                            + (
                                "无法证明旧内容已从检查点状态中物理清除（redaction 未 ok），本次续接拒绝执行"
                                if _unproven
                                else "SDK 检查点内旧内容已物理 redact（[memory:revoked:...] 占位），不得继续被引用"
                            )
                        ),
                    },
                )
            ).to_sse()
            if _unproven:
                detail = (
                    "memory_redaction_unproven: 撤权单元内容无法在检查点状态中定位并物理清除"
                    f"（redaction={_redact_report.get('status')}）——为免撤权内容进入模型输入，本次续接停止"
                )
                err = rec.run_error(detail)
                _finish_task(
                    task_id,
                    "failed",
                    error_code="memory_redaction_unproven",
                    error_message="撤权记忆内容无法证明已物理清除，拒绝恢复（fail-closed）",
                )
                yield err.to_sse()
                return
            enriched_query = (
                f"{enriched_query}\n"
                f"[记忆授权已撤销（R38/W2）] 下列记忆单元的同意状态已撤销或失效：{revoked_ids}。"
                "恢复的历史上下文中这些单元的内容已被替换为 [memory:revoked:...] 占位（如仍见到占位符即视为不可引用的已撤销内容）；"
                "不得再引用或据此推进任何结论；受影响的分析请仅基于当前授权数据与确定性引擎输出重新核对。"
            )
    # ---- FEAT-20261029-55（R41/C3）：本任务范围的故障计划注入真实执行链 ----
    # 计划取自任务行 eval_unit_binding（服务端冻结），不采信请求自报；
    # 工具类故障在工具调用入口按同一上下文注入（tools._install_fault_hooks），
    # 非工具类故障在此改变模型可见输入——计划必须真正改变执行，不是字典字段。
    from .execution_context import get_execution_context
    from .faults import parse_fault_plan, prompt_effects

    exec_ctx = get_execution_context()
    fault_specs, fault_unsupported = parse_fault_plan(
        getattr(exec_ctx, "fault_plan", None) if exec_ctx is not None else None
    )
    if fault_unsupported:
        # 支持不了的计划显式拒绝（不静默当"计划已执行"；R41/C3 退出条件）
        detail = "fault_plan_not_supported: " + "；".join(fault_unsupported)
        err = rec.run_error(detail)
        _finish_task(task_id, "failed", error_code="fault_plan_not_supported", error_message=detail)
        yield err.to_sse()
        return
    for effect in prompt_effects(fault_specs):
        enriched_query = f"{enriched_query}\n[执行输入扰动] {effect['text']}"
        if exec_ctx is not None:
            exec_ctx.fault_events.append(
                {
                    "kind": effect["spec"]["kind"],
                    "target": effect["spec"]["target"],
                    "effect": effect["spec"]["effect"],
                    "raw": effect["spec"]["raw"],
                    "channel": "prompt",
                    "task_id": task_id,
                    "run_id": run_id,
                }
            )

    queue: asyncio.Queue = asyncio.Queue()
    sentinel: object = object()

    async def pump() -> None:
        """单一任务上下文中消费 openjiuwen 流（ContextVar 一致性前提）。"""
        try:
            agen = agent.stream({"query": enriched_query, "conversation_id": f"task-{task_id}"})
            async for chunk in agen:
                await queue.put(chunk)
        except Exception as exc:  # noqa: BLE001
            # 注意：CancelledError 继承 BaseException，不被此处捕获，取消语义原样传播
            await queue.put(exc)
        finally:
            await queue.put(sentinel)

    pump_task = asyncio.create_task(pump())
    state: dict = {}
    # FEAT-20261028-53 P1-3：run 级指纹集合（run 级局部状态，禁止模块级
    # 共享）。首次指纹续钟；重复（重放/复读/循环再现）不续钟——替代
    # 原 8 项滑窗（窗口逐出后循环再现被判"新"→业务钟长期续命）。
    _progress_fingerprints: set[str] = set()
    final_output = ""
    error: Exception | None = None
    aborted_reason: str | None = None  # G13：时钟判定的停止原因
    try:
        while True:
            try:
                item = await asyncio.wait_for(queue.get(), timeout=CLOCK_TICK_S)
            except asyncio.TimeoutError:
                # G13：超时调度独立于模型是否吐下一块——每次出队超时评估时钟
                clocks.touch_transport()  # 本循环仍活着，传输钟重置
                verdict = clocks.evaluate()
                if verdict["level"] == "stop":
                    # 绝对预算/工具次数超限：有进展也阻断（REQ-0072）
                    aborted_reason = verdict["reason"]
                    pump_task.cancel()
                    break
                if verdict["level"] == "pause":
                    # 业务空闲超暂停阈值：停止运行并保存检查点（不无限挂起）
                    aborted_reason = verdict["reason"]
                    pump_task.cancel()
                    break
                if verdict["level"] == "warn":
                    # 告警透出（不中断）：业务空闲告警/传输空闲重连提示
                    warn_value = {"name": "pb.clock.warn.v1"}
                    for key in ("reason", "transport_idle_s", "meaningful_progress_idle_s", "absolute_elapsed_s"):
                        warn_value[key] = verdict[key]
                    yield rec.emit(
                        ev.AguiEvent(type="CUSTOM", agent="main", value=warn_value)
                    ).to_sse()
                    continue
                # level == reconnect（仅传输空闲）：心跳证明连接，不续业务钟
                yield ": ping\n\n"
                continue
            if item is sentinel:
                break
            if isinstance(item, Exception):
                error = item
                break
            if _task_cancelled(task_id):
                # 取消传播：立即停止，迟到结果不覆写终态
                cancel_ev = rec.run_error("cancelled_by_user")
                _finish_task(task_id, "cancelled")
                yield cancel_ev.to_sse()
                return
            chunk_type = getattr(item, "type", None)
            # R09 §4.5（R01/G13）：持续输出时安全预算仍执行——每次出队都评估时钟，
            # 不能只在 queue.get 超时分支评估（队列持续有内容会绕过绝对预算）。
            # touch_transport 表示本循环传输活跃；绝对预算不因输出重置（Clocks 合同）。
            clocks.touch_transport()
            verdict = clocks.evaluate()
            if verdict["level"] == "stop":
                # 绝对预算/工具次数超限：有进展也阻断（REQ-0072）
                aborted_reason = verdict["reason"]
                pump_task.cancel()
                break
            if verdict["level"] == "pause":
                aborted_reason = verdict["reason"]
                pump_task.cancel()
                break
            # warn 级在有输出时不打断本 chunk（下一轮超时分支仍会透出告警事件）
            # G13：__interaction__ 人工等待——业务空闲钟暂停，透出人工项事件。
            # R31/HUMAN-WAIT-HANDSHAKE：交互持久化（HumanInteractionRow，open）；
            # 任务落 waiting。只有持久化的有效答复/取消/失效能解除等待，
            # 模型 token/心跳/回放不解除（见下方 PROGRESS_CHUNK_TYPES 分支）。
            # R33/HUMAN-WAIT-HANDSHAKE §3.1：执行屏障由**执行端**承担——
            # R42/P1-B 起 request_human_review 抛 SDK 工具中断，ReAct 在中断
            # 处 break，等待后的新工具不会再被调度（不是消费端 cancel 泵）。
            # 新 run 入口 409 只覆盖新请求；执行层校验续接资格：任务须离开
            # waiting（答复/取消/失效）才能由新 run 续接，且续接 run 早期
            # 透出答复来源（pb.human_answer.v1）。
            if chunk_type == "__interaction__":
                clocks.enter_human_wait()
                payload = _interaction_payload(item)
                interaction_row = persist_interaction(task_id, run_id, payload)
                _set_task_waiting(task_id, run_id)
                yield rec.emit(
                    ev.AguiEvent(
                        type="CUSTOM",
                        agent="main",
                        value={
                            "name": "pb.human_wait.v1",
                            "interaction": {
                                "interaction_id": interaction_row.interaction_id,
                                "question": interaction_row.question,
                                "context": interaction_row.context,
                                "options": json.loads(interaction_row.options_json or "[]"),
                                "state": interaction_row.state,
                                "version": interaction_row.version,
                                "kind": "human_review",
                            },
                        },
                    )
                ).to_sse()
                # R42/P1-B：执行端已暂停（工具抛 ToolInterruptException →
                # commit_interrupt 先落检查点再写本 chunk → ReAct break）。
                # 这里只归一化+持久化+续消费，不 cancel 泵、不 break——
                # 取消泵会打断生产端 finally 的 close_stream/commit，让
                # 消费者跑到生产者前面；流收尾由下方 open_interaction_exists
                # 兜底（pb.human_wait.v2 + RUN_FINISHED final=False）。
                continue
            # FEAT-39 S3（R27/EVAL-FINAL-RESULT-BINDING）：最终采用声明 →
            # CUSTOM pb.final_result.v1 持久化（结构化最终采用产物）。
            if chunk_type == "__final_result__":
                payload = getattr(item, "payload", None) or {}
                yield rec.emit(
                    ev.AguiEvent(
                        type="CUSTOM",
                        agent="main",
                        value={
                            "name": "pb.final_result.v1",
                            "final_result": json.loads(
                                json.dumps(
                                    payload,
                                    ensure_ascii=False,
                                    default=str))},
                    )
                ).to_sse()
                continue
            for e in ev.map_chunk(item, rec, state):
                yield e.to_sse()
            # G13：有效业务进度重置业务钟（心跳/重放不 touch_progress）。
            # R31/HUMAN-WAIT-HANDSHAKE：模型 token 不解除人工等待——收到
            # 有效进度事件时业务钟本身继续走（模型在等待后产出的分析
            # 文本仍计入业务进度），但 human_wait 状态只在交互层解除
            # （答复/取消/失效），此处不再自动 exit_human_wait。
            # FEAT-20261028-52 W5 → FEAT-20261028-53 P1-3：重复片段不
            # 续钟——文本 chunk 先比对 run 级指纹集合，重复（重放/模型
            # 复读/循环再现）只 touch_transport；新内容续钟并记录指纹。
            # 无文本 chunk（tool_call 等）不去重（工具调用本身即推进）。
            if chunk_type in PROGRESS_CHUNK_TYPES:
                _fp = _chunk_progress_fingerprint(item)
                # P1-3：run 级集合判重——重复指纹（重放/复读/循环再现，
                # 含滑窗逐出后再现）不续业务钟；首次指纹（含前缀相同
                # 尾部新增的完整内容身份）续钟。集合上限防无界增长。
                _is_duplicate = (
                    _fp is not None
                    and _fp in _progress_fingerprints
                )
                if not _is_duplicate:
                    if _fp is not None and len(_progress_fingerprints) < _PROGRESS_FINGERPRINT_MAX:
                        _progress_fingerprints.add(_fp)
                    if clocks.status()["human_waiting"]:
                        clocks.exit_human_wait_progress_only()
                    clocks.touch_progress()
                    clocks.touch_transport()
                else:
                    clocks.touch_transport()
            final_output = state.get("final_output", final_output) or final_output
    finally:
        # SSE 客户端断开（GeneratorExit）或提前 return 时停泵
        if not pump_task.done():
            pump_task.cancel()
        try:
            await pump_task
        except BaseException:  # noqa: BLE001 - 泵任务取消/异常已由队列传递
            pass

    # FEAT-20261029-55（R41/C3）：实际应用的故障留痕 → 不可变事件。
    # 评测器只从事件/产物提取观测（绑定 ticket/case/run/task），不接受
    # 手工 observed 冒充执行证据；留痕在此统一落盘（含工具入口注入的故障）。
    if exec_ctx is not None and exec_ctx.fault_events:
        for detail in list(exec_ctx.fault_events):
            yield rec.emit(
                ev.AguiEvent(type="CUSTOM", agent="main", value={"name": "pb.fault.applied.v1", **detail})
            ).to_sse()
        exec_ctx.fault_events.clear()

    if aborted_reason is not None:
        # G13：时钟停止/暂停 → RUN_ERROR 留痕 + 检查点保存 + 容量释放
        snap = clocks.status()
        err = rec.run_error(f"clocks_{aborted_reason}: {json.dumps(snap, ensure_ascii=False)}")
        _finish_task(
            task_id,
            "failed",
            error_code=f"clocks_{aborted_reason}",
            error_message=json.dumps(
                snap,
                ensure_ascii=False),
            result=final_output or "")
        yield err.to_sse()
        return

    if error is not None:
        err = rec.run_error(f"run_error: {error}")
        _finish_task(task_id, "failed", error_code="run_error", error_message=str(error))
        yield err.to_sse()
        return

    # R31/HUMAN-WAIT-HANDSHAKE：流自然结束但存在待答交互 → 任务停 waiting，
    # 不冒充 RUN_FINISHED/succeeded。透出 RUN_ERROR 语义不成立（等待不是
    # 失败）；以 CUSTOM pb.human_wait.v2 终结帧 + final=False 的 RUN_FINISHED
    # 标记"本 run 因等待人工而终止"（前端可据此提示答复入口），任务态
    # 由 _set_task_waiting 保持 waiting。
    if open_interaction_exists(task_id):
        _set_task_waiting(task_id, run_id)
        wait_ev = rec.emit(
            ev.AguiEvent(
                type="CUSTOM",
                agent="main",
                value={
                    "name": "pb.human_wait.v2",
                    "reason": "awaiting_human_answer",
                    "note": "任务因待答人工交互暂停（waiting）；请通过 /api/tasks/{id}/interactions/{iid}/answer 受权答复后续接",
                },
            )
        )
        yield wait_ev.to_sse()
        fin_wait = rec.run_finished(final=False, interrupt_reason="awaiting_human_answer")
        yield fin_wait.to_sse()
        return

    fin = rec.run_finished(final=True)
    _finish_task(task_id, "succeeded", result=final_output or "")
    yield fin.to_sse()
