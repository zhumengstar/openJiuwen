# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""自定义 REST 入向路由（FastAPI，FEAT-022 + FEAT-008 续接）。

把北向 HTTP POST 接到 RestChannel + ServeOrchestrator 的端到端纵切：
    parse_request → build_context → ServeOrchestrator.stream_query/resume_query
    → RestChannel.format_event → SSE（stream=true）/ 聚合 JSON（stream=false）

对齐存量自定义 REST 面（api/dispatch.py）：路由 `POST /v1/{project_id}/agents/{agent_id}/
conversations/{conversation_id}`；SSE 帧 `data: <信封 JSON>\\n\\n`，**流结束即结束，无哨兵帧**。

注：存量 `dispatch.py` 的模块 docstring(:20) 与注释(:325) 写着 `data: [DONE]` 收尾，
但其 `generate()` 从无该 emit 点（`git log -S` 全历史仅提交 `77aa17e` 一次命中，且只增这两行
文档）。本文件早先照抄了那段 docstring 而非存量行为，多发一帧——已按 P1 移除。

续接（Feat-Func-008b）：会话产出 INTERRUPTED 后登记 conversation_id→interaction_id（进程内，单实例）；
同会话下一条消息判为续接、走 resume_query。**跨实例与重启恢复不属本特性**——上位规格 §6 明禁在
FEAT-008 名义下承诺持久化存储与跨实例恢复，故此处不设持久登记。与 A2A 路径续接语义一致
（**两条入口都据 a2a-sdk Task 状态**，见 `task_binding.py`）。fastapi 只在本 adapter 层。
"""
from __future__ import annotations

import asyncio
import dataclasses
import itertools
import json
import logging
import time
import uuid
from collections.abc import Mapping, Sequence
from typing import Any, Awaitable, NamedTuple, Optional, TypeVar

import anyio
from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from starlette.datastructures import FormData
from starlette.exceptions import HTTPException as StarletteHTTPException
from starlette.formparsers import MultiPartException, MultiPartParser

from agent_runtime.adapters.inbound.a2a.chunk_mapper import wait_chunk_of
from agent_runtime.adapters.inbound.cooperative_cancel import CooperativeCancelReport
from agent_runtime.adapters.inbound.rest.channel import (
    MultipartBody,
    RestChannel,
    SyncOutcome,
)
from agent_runtime.adapters.inbound.rest.form_values import parse_json_or_plain_text
from agent_runtime.adapters.inbound.rest.projection import versatile_end_heartbeat
from agent_runtime.adapters.inbound.rest.sync_envelope import (
    INTERNAL_ERROR_MESSAGE,
    legacy_sync_envelope,
)
from agent_runtime.adapters.inbound.rest.task_binding import (
    ConversationTaskConflict,
    RestTaskBinding,
    TaskStoreUnavailable,
    turn_outcome_state,
)
from agent_runtime.adapters.inbound.rest.waiting_registry import BoundedWaitingRegistry
from agent_runtime.adapters.inbound.session_context import (
    build_snapshot,
    record_inbound_request,
)
from agent_runtime.adapters.inbound.wire_values import rest_json_safe, special_floats_as_text
from agent_runtime.adapters.log_call_identity import (
    bind_agent_identity,
    bind_call_identity,
)
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.message_part import KIND_TEXT, MessagePart
from agent_runtime.domain.part_limits import (
    MAX_PARTS_PER_REQUEST,
    MAX_RAW_DECODED_BYTES,
    PartLimitExceeded,
    check_part_limits,
)
from agent_runtime.domain.result import CANCEL_REASON_LOG, QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.ports.session import SessionRequestStore
from agent_runtime.ports.task_admission import (
    ActiveTaskQuery,
    ActiveTaskTracker,
    TaskAdmissionGate,
)

#: 边界事件记录（分层纪律：domain 零日志，adapters 在边界记）。
_logger = logging.getLogger(__name__)

#: 流式响应必带的三个头，逐字取自存量的三处流式响应点（它们完全一致）。
#:
#: **不是可有可无的形式**：`X-Accel-Buffering: no` 是告诉反向代理不要缓冲这条响应。
#: 缺了它，代理会把整段流缓冲到结束再一次性吐给客户端——**客户端看到的不是流**，
#: 而服务端日志显示逐帧发出，两侧都看不出问题在哪。
#:
#: `Cache-Control: no-cache` 防中间层缓存事件流；`Connection: keep-alive` 保持连接。
SSE_HEADERS = {
    "Cache-Control": "no-cache",
    "Connection": "keep-alive",
    "X-Accel-Buffering": "no",
}


async def _release_admission_before_reply(
    admission: Optional[TaskAdmissionGate], correlation_id: str,
    active_task_query: Optional[ActiveTaskTracker],
    task_id: Optional[str] = None, conversation_id: Optional[str] = None,
) -> None:
    """本轮不起、要回一个确定的拒绝（409、503）之前归还额度：**归还失败只记告警，不改变对外结论**。

    活跃登记存储与任务存储同时不可用时，归还额度这一步也会抛；不隔离的话承诺的 409／503 信封变成 500 纯文本
    （全量检视 2026-10-27 实测）。槽位的释放仍在 `_release_admission` 的 `finally` 里照常执行。
    """
    try:
        await _release_admission(admission, correlation_id, active_task_query, task_id=task_id, conversation_id=conversation_id)
    except Exception as exc:  # noqa: BLE001  见文档串：归还失败不改变对外结论
        #: 只记类型：存储实现的异常正文与原因链可能带连接串、口令（详设「口令、密文、令牌不出现在任何日志」）。
        _logger.warning("本轮拒绝前归还额度失败：会话=%s（%s）", conversation_id, type(exc).__name__)


async def _settle_failed_start(binding: Any, conversation_id: str, task_id: str) -> None:
    """起轮已把 Task 推到 WORKING、处理器尚未执行就失败：**只把本轮起的那个 Task** 结算成失败，让会话不再「正忙」。

    - 按 `begin_turn` 返回的标识结算（`fail_started_turn`），不按会话重选当前 Task：同会话此刻可能已取消、再起新一轮，
      按会话选会把正在执行的新一轮写成失败（全量检视 2026-10-30 实测）。
    - 结算放进独立任务、经 `asyncio.shield` 等它：清理路径上的取消（客户端断连、作用域取消）不得把这一步撕成半截——
      撕掉即留下一个 WORKING 的 Task，会话正忙。**取消先记下、等结算写完再传播**：只靠 `shield` 时取消立即传播、
      结算在后台写，写完之前同会话重试仍回 409（全量检视 2026-10-30 实测）。作用域取消会在每次 `await` 上重复投递，
      故循环等到结算任务完成为止。
    - 结算本身失败（多半与触发失败的是同一个存储故障）只记告警，原异常照旧由调用方重抛。
    """
    settle = asyncio.ensure_future(binding.fail_started_turn(conversation_id, task_id))
    cancelled: Optional[BaseException] = None
    while not settle.done():
        try:
            await asyncio.shield(settle)
        except asyncio.CancelledError as exc:
            cancelled = exc
        except Exception:  # noqa: BLE001  结算的异常在下面统一取，这里只等它结束
            break
    failure = None if settle.cancelled() else settle.exception()
    if failure is not None:
        _logger.warning("起轮后登记失败、Task 结算失败：会话=%s（%s）", conversation_id, type(failure).__name__)
    if cancelled is not None:
        raise cancelled


async def _release_admission(
    admission: Optional[TaskAdmissionGate], correlation_id: str,
    active_task_query: Optional[ActiveTaskTracker],
    task_id: Optional[str] = None, conversation_id: Optional[str] = None,
) -> None:
    """统一"先解除活跃任务登记、再释放准入槽位"的顺序（Feat-DFX-002b 准入控制与活跃任务查询）。

    **本顺序是双保险，不要改回去**：`try_acquire` 返回的凭据是槽位键加本次占用独有记号
    （详设 §1.6.1），两次互不相关的占用不共享同一个 `correlation_id`；若凭据只是确定性的
    槽位键，先释放槽位会让下一个占用者抢到同一槽位并写入登记，旧占用者随后到达的解除登记
    删掉的是新占用者的登记，新任务仍在跑却从 `GET /v1/current_active_tasks` 的快照里消失。
    本顺序下 `admission.release` 只在 `on_task_released` 跑完之后才执行，新占用者的 `setnx`
    在那之前抢不到这个槽位键，两次占用的登记与解除不可能交叉。

    **解除登记放 `try`、槽位释放放 `finally`**：解除登记若抛异常（例如一次短暂的 Redis
    故障），槽位释放照样执行，不至于只能等 TTL 过期。

    **`admission` 可以是 `None`**：未配置准入闸或配置为不限制（`max_concurrent_tasks=-1`），
    压根没有槽位可释放，`finally` 分支据此跳过 `admission.release`，只做解除登记这一半。
    调用方（`build_rest_router`）保证只在 `correlation_id is not None`（即确有登记要解除）
    时才调用本函数。

    **整段释放不受取消打断**（anyio 屏蔽作用域，理由同 `_write_through_disconnect`）。
    本函数的三个调用点都在收尾路径上：流式的 `_release_after` 的 `finally`、同步路径的
    `finally`、请求建立失败时的 `except BaseException`。流式那一处在客户端断连时处在已取消的
    作用域里（uvicorn 声明 ASGI 2.3，starlette 以 anyio 任务组监听断开），不屏蔽的话解除登记
    的第一次真实挂起即被取消，`finally` 里的槽位释放随后也被取消——槽位只能等过期回收，
    并发上限为 1 时下一条请求直接 503。屏蔽放在本函数里而不是各调用点：三处同一件事，
    新增调用点默认带上。

    上游依据：准入占用与释放跟着执行器任务走、与连接无关——自定义 REST 桥只做不占额度的预检
    （`CustomRestA2ABridge.isAdmissionOverloaded` 的说明「this check carries no permit and
    therefore has no release obligation」），真正的占用与释放在
    `A2AAgentExecutor.executeRequest`；断连（`CustomRestSseTransport.downstreamClosed`）
    不影响释放。沿革见台账 NAR-0128。
    """
    with anyio.CancelScope(shield=True):
        try:
            if active_task_query is not None:
                await active_task_query.on_task_released(correlation_id)
        finally:
            if admission is not None:
                await admission.release(correlation_id)
                # 三条负载记录的最后一条（上位详设 §3.4，级别 INFO）。
                # **打在释放之后**：这一条要报的是释放后的水位，打在之前会少一个。
                # 计数读是诊断动作：释放已完成，读失败不得把异常从收尾路径抛出去，
                # 失败时记 `unknown`。
                #
                # **标识**：`taskId`/`conversationId` 传真实任务与会话标识（调用方从请求上下文取），
                # 不是占用凭据——凭据只用于资源释放本身；拿不到时（未接任务存储的退化装配）
                # 退回凭据。A2A 协议入口的 `_release_admission`（`bootstrap/a2a_app.py`）拿不到
                # 真实 Task ID（协议入口只有诊断标记，见该处 docstring），维持凭据。
                # 沿革见台账 NAR-0129。
                try:
                    current_active = await admission.current_count()
                except Exception:  # noqa: BLE001 —— 诊断读失败不能碰已完成的释放
                    current_active = "unknown"
                _logger.info(
                    "[CONCURRENCY] task_released taskId=%s conversationId=%s status=%s "
                    "currentActive=%s maxConcurrent=%s",
                    task_id or correlation_id, conversation_id or correlation_id,
                    "released", current_active, admission.max_concurrent_tasks,
                )


def build_rest_router(
    channel: RestChannel,
    orchestrator: ServeOrchestrator,
    *,
    session_store: Optional[SessionRequestStore] = None,
    task_store: Optional[Any] = None,
    admission: Optional[TaskAdmissionGate] = None,
    #: 活跃任务跟踪（Feat-DFX-002b 活跃任务查询）。未注入即不登记——`GET /v1/current_active_tasks`
    #: 那一侧此时按"ext 模块未加载"分支应答（`build_active_task_router`）。
    #: **登记与 `admission` 是否配置完全解耦**：`active_task_query` 一旦注入就登记——
    #: `correlation_id` 优先用 `acquired_slot`（`admission` 配了且抢到槽位），否则现场生成
    #: 一个 `uuid4`（`admission` 未配置或配置为"不限制"）。权威契约"`max-concurrent-tasks=-1`
    #: 时 `currentActiveTasks` 仍返回实际数"靠这一点才有登记动作可依附。
    #:
    #: **标 `ActiveTaskTracker`（读+写），不是 `ActiveTaskQuery`（只读）**：本函数
    #: 内部真的调用 `.on_task_working`/`.on_task_released`，标只读端口会让静态检查
    #: 看不见这两个依赖点（`agent_runtime/ports/task_admission.py` 的
    #: `ActiveTaskTracker` docstring）。沿革见台账 NAR-0130。
    active_task_query: Optional[ActiveTaskTracker] = None,
) -> APIRouter:
    """装配自定义 REST 路由：channel（RestChannel）+ orchestrator（ServeOrchestrator）注入。

    **`channel`、`orchestrator`、`session_store` 按类型标注，不用裸 `Any`**（通道协议见
    `agent_runtime/adapters/inbound/rest/channel.py`）：裸 `Any` 让静态检查看不见这条依赖边，
    换实现时没有任何兜底，方法名写错要到运行期才知道。

    **`admission` 未注入即不设准入闸**（Feat-DFX-002b 能力清单里的「任务级并发数配置，
    缺省 -1（不限制）」的落地形态之一）：不接的部署形态与接了但 `max_concurrent_tasks=-1`
    的部署形态行为一致——都是"不限制"，故未注入直接跳过闸门，不在这里另判 -1。
    沿革见台账 NAR-0131。
    """
    router = APIRouter()
    # 等待续接的会话登记：conversation_id → interaction_id，**进程内、不跨副本**。
    #
    # 这不是「还没来得及外置」，是既定裁定的落地：权威 `CL-b08c474fc02d` 的 MUST 只到
    # 「当前实例内恢复」，同一行明写「跨实例、重启和长生命周期恢复由任务状态缓存特性
    # 承接」；我方根设计据此裁定「等待点与等待截止**不建**」（`L2-overview.md` 的 `§3.2`）。
    # 上游 Java 的同类状态（续接认领、活跃批次、早到回调）同样是协调器持有的进程内
    # `LinkedHashMap`（`RemoteInvocationCoordinatorState.java` 的 `RemoteInvocationCoordinatorState`）——三方一致。
    #
    # **跨副本的续接竞态因此是已知残余风险**，缓解靠部署侧实例亲和，见验收报告 §6。
    #
    # **它必须有界**。移除点只有两处（收到取消、同会话下一条消息到达），
    # 会话在中断后被放弃时条目永久驻留——无上限、无过期、无按时清扫，
    # 进程内只增不减。同一个进程里的早到回调表早就有 256 条上限与逐出
    #（`adapters/outbound/remote/batch_runner.py` 的 `_EARLY_CALLBACK_CAPACITY`），
    # 上游同类表亦然（`RemoteInvocationCoordinatorState.java` 的 `RemoteInvocationCoordinatorState`）——
    # 两张同类表一张有界一张无界，差的不是设计，是这一处没写。
    # **续接状态的归属**：注入任务存储即复用标准 Task（权威 `CL-81951e981550`
    # 「必须复用标准 Agent 执行、**Task**……不得建立私有执行链路或私有状态 owner」）；
    # 未注入则退回入口自持的有界登记表。
    #
    # **退化路径保留、但不静默**：只起本入口一条、又不接任务存储的装配是合法的
    #（Task 生命周期本由协议入口那一侧承载），但那种装配下上面那条 MUST 不成立，
    # 须让部署方看得见。
    binding = RestTaskBinding(task_store) if task_store is not None else None
    if binding is None:
        _logger.warning(
            "自定义 REST 入口未注入任务存储：续接状态退回入口自持的登记表，"
            "与标准协议入口**不共享**。两条入口同时起时，一侧消费掉的等待点另一侧看不见。"
        )
    # **它是可以丢的**，依据是根设计对等待点的裁定
    # （`internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md` 的 `§3.2`：等待点与等待截止**不建**——
    # 本地中断的恢复责任在 `AgentHandler` 自身会话与 checkpoint，
    # 跨实例明确让渡给任务状态缓存特性）。
    #
    # 本表只在**未注入任务存储**的退化装配下才承重（上面那条告警说的就是它）；
    # 接了存储时续接判定走标准 Task，本表不参与。丢了它最坏是一次续接退化为新查询，
    # 而那种装配本就不承诺跨实例续接。有界化是为了让「丢」发生在可控的位置。
    #
    # **不引「状态外置」原则表述本身**——引一条原则来豁免这条原则是自指，门禁按此拦截。
    # **可丢，从外置存储重建**——接了任务存储时本表根本不被读：
    # 续接锚点走 `binding.recovery_point(conversation_id)`（同文件的 `:341`），
    # 本表只在**未注入任务存储**的降级形态下兜底，让单机开发与判据跑得起来。
    # 生产多副本必须注入存储，那是宿主义务 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-host-obligations.md` 的 `§3`
    # 的 H-STORE-4（不注入则换个副本就续接不上，而两侧日志都正常）。
    # 故本表丢失的后果限于「降级形态下的单机」——重建路径就是接上存储。
    waiting: "BoundedWaitingRegistry[str, str]" = BoundedWaitingRegistry()

    # cancel 注册在 dispatch 之前，**对齐存量的注册顺序**；但要说清它在这里为什么不承重，
    # 免得后人把一个不成立的理由当作约束继承下去。
    #
    # 此处原写「`{conversation_id}` 会把 `.../conv-1/cancel` 吞掉」——**该理由是错的**，
    # 由独立复核指出后查证：`{conversation_id}` 不带 `:path` 转换器，只匹配单个路径段
    # （`[^/]+`），吞不下含斜杠的值；且 `.../conversations/{conv}/cancel` 比 dispatch 模板
    # 多一段，本就匹配不上。复核方把两者顺序互换后，4 条用例全过、门禁读数逐字不变
    # ——**顺序在本路由集合里不承重**。
    #
    # 真正需要顺序的是**存量**：`api/dispatch.py` 同时有 `:639` 的
    # `/v1/{channel_path:path}/cancel` 与 `:670` 的 `/v1/{channel_path:path}`，
    # 后者带 `:path`、能吞掉任意后缀，故 cancel 必须先注册。本实现没有那条通吃路由，
    # 于是继承的是顺序这个**形态**，不是它在存量那里的**必要性**。
    #
    # 保留该顺序的理由只剩一条：若日后补上存量那条通吃路由，顺序立刻重新承重。
    @router.post("/v1/{channel_path:path}/cancel")
    async def cancel(channel_path: str, request: Request):
        """对齐存量 `api/dispatch.py` 的 `_ensure_task_mapping`，形态逐字节。

        存量的两条落态：
        - 路由匹配不到 → 404 + `{"success": false, "error": "channel_route_not_found",
          "message": "no channel route matched: {base_path}"}`，其中 `base_path` 是
          **去掉尾部 `/cancel`** 的路径（不是完整请求路径）；
        - 匹配到 → 200 + `{"status": "cancel_requested"}`，并取 path 参数里的
          `conversation_id`（存量兼容 `conv_id`）交执行侧取消。

        我方无 `adapter_registry`，路由匹配退化为对定制通道路径模板的形状判定：
        `/v1/{project}/agents/{agent}/conversations/{conv}`。判定失败即走存量的 404 形态——
        **错误路径上的形态一致同样属 P1**，客户端最容易在这里踩到差异。
        """
        base_path = request.url.path.removesuffix("/cancel")
        # **判定与信封都复用分发侧那一份**（`_match_channel_path` 与 `_ERROR_SPECS` 的
        # `channel_route`），本端点不自持第二套：两份判定不一致不会有任何报错，只会让两个
        # 端点对同一条路径给出相反的判断。
        #
        # **入参差一段**：本端点拿到的是完整路径（带 `v1`），分发侧拿到的是路由
        # 通配参数（已剥掉 `v1`）。剥掉版本段后交同一份判定，两端因此同构。
        #
        # **`detail` 位仍传 `base_path`，不是完整路径**——存量两端就是这样分的
        #（存量 `dispatch.py` 的 `cancel_task` 用 `base_path`、`dispatch` 用 `request.url.path`）。
        # 归一的是判定与信封构造，不是对外字节。沿革见台账 NAR-0132。
        version, _, remainder = base_path.strip("/").partition("/")
        matched = _match_channel_path(remainder) if version == "v1" else None
        if matched is None:
            return JSONResponse(
                status_code=404,
                content=channel.format_error(base_path, stage="channel_route"),
            )
        conversation_id = matched[2]
        # 取消经 `_perform_cancel` 直接调用编排层的 `cancel_active`，不用 getattr 探测：
        # 方法名写错就该在导入或调用时报错，不该退化成静默无操作（那样取消恒为空操作，
        # 却返回受理成功）。四步动作的次序（置位在最前且同步、先落终态再通知处理器、
        # 最后清等待态）与各自的理由见 `_perform_cancel`。
        #
        # **待决清单先读后清**（详设 §4.6.4/T87）：`_perform_cancel` 里的 `binding.cancel`
        # 会把 Task 推到取消终态，之后再读该会话的待决清单就恒为空——那时读到的是
        # 「取消之后的存储」，看不出这次取消丢掉了哪些待确认的调用。清单是服务端事实，
        # 只读不采信客户端。没接任务存储的降级形态没有来源，保持空映射。沿革见台账 NAR-0133。
        discarded = 0
        if binding is not None:
            discarded = len(await binding.permission_pending(conversation_id))
        if discarded:
            _logger.info(
                "取消丢弃待决权限确认：会话=%s 条数=%d", conversation_id, discarded
            )
        # 四步动作与取消帧分派共用同一份（次序与理由见 `_perform_cancel`）。
        await _perform_cancel(orchestrator, binding, conversation_id, waiting)
        return JSONResponse({"status": "cancel_requested"})

    @router.post("/v1/{channel_path:path}")
    async def handle_any(channel_path: str, request: Request):
        """通配路径入口：**通道匹配在最前**（Feat-Func-022b §7.3）。

        存量声明为通配路径、由通道注册器匹配；本版固定一条路由，但**入口仍须通配**——
        否则路径写错时落到框架默认 404（响应体是 `detail` 单键），
        而存量给的是 `channel_route_not_found` 信封。二者字节不同。

        经双侧往返实测确证顺序为：通道匹配 → 内容类型 → 请求体解析。
        """
        matched = _match_channel_path(channel_path)
        if matched is None:
            return JSONResponse(
                status_code=404,
                content=channel.format_error(request.url.path, stage="channel_route"),
            )
        return await handle(*matched, request)

    async def handle(project_id: str, agent_id: str, conversation_id: str, request: Request):
        # 执行前 4xx 一律走 channel.format_error（对外错误信封归通道，与存量 dispatch 逐字节一致）。
        #
        # **媒体类型按 RFC 7231 大小写不敏感**，判定前先归一化——存量正是这么做的：
        # 存量 `logger.py` 的 `build_http_request_tag_context` 取头值时就 `.lower()`，
        # `dispatch.py` 的 `_dispatch_body` 再对小写值判子串。对原始头值判子串会把
        # `application/JSON`、`Application/JSON; charset=UTF-8` 这类合法写法整请求拒为 415，
        # 而存量对它们回 200。沿革见台账 NAR-0135。
        content_type = request.headers.get("content-type", "").lower()
        body: dict[str, Any]
        # **multipart 按媒体类型整体判等**：取分号前的类型记号、去空白后与
        # `multipart/form-data` 比较（上面已转小写，大小写不敏感）。按前缀判会让
        # `multipart/form-data-x` 这类别的媒体类型也进这一支，而表单解析那一步认不出它、
        # 交回一张空表单——请求以空查询被受理，文件与字段全部丢失；这类媒体类型应落到
        # 下面的判定、回 415。
        # **与上游的差异**：上游宿主入口经 Spring 判的是「忽略大小写、以 `multipart/`
        # 起头」，其他 multipart 子类型也会进解析；本版只认权威规定的这一种。沿革见台账 NAR-0136。
        if content_type.split(";", 1)[0].strip() == _MULTIPART_FORM_DATA:
            # **multipart 分支插在内容类型判定之前**（FEAT-036 R-RT-4，详设 §4.9）：否则这类
            # 请求在下面那道判定上整请求回 415，宿主通道一次都调不到。
            #
            # **限额显式传参，不用解析器的默认值**：它的单片段上限默认只有 1MB，
            # 而权威允许单个文件到 10MB——不传，那条 MUST 直接不可达。
            # 显式传成 raw 的 10MB 与片段总数上限之后，超限片段在流式解析阶段即被拒：
            # 非文件字段由解析器自己判，文件字段由本模块的解析器子类在写临时文件之前判
            # （`_CompletionTrackingParser.on_part_data`）。上游靠宿主必配的容器参数在解析阶段拒绝。
            #
            # **这三个参数只给解析器封顶，不是片段限额的判定**：文件数与字段数**分开计**，
            # 两项各到上限时有 200 项到达通道；普通字段的单片段上限是 10MB，而单个
            # text／data 片段的上限是 1MB。片段总数与逐片段的限额在通道转出片段之后判，
            # 见下方解析请求之后那一步。沿革见台账 NAR-0137。
            try:
                form = await _read_multipart_form(
                    request,
                    max_part_size=MAX_RAW_DECODED_BYTES,
                    max_files=MAX_PARTS_PER_REQUEST,
                    max_fields=MAX_PARTS_PER_REQUEST,
                )
            except (StarletteHTTPException, MultiPartException, ValueError) as exc:
                # 客户端报文的问题：解析器按限额拒绝、缺边界或字段名（框架把这些包成 400
                # 异常），以及报文本身不合 multipart 线格式（解析库抛 `ValueError` 的子类；
                # 请求体没走到结束分隔行也归这一类，见 `_read_multipart_form`）。
                #
                # **对外只给上游固定文案**（`MULTIPART_RESOLVE_FAILED`），解析库与框架的原文
                # 只进日志：与上游一致，也不把解析库的内部描述送上 wire。客户端报文的问题
                # 不记错误日志。沿革见台账 NAR-0138。
                _logger.info("multipart 请求解析失败：%s", exc)
                return JSONResponse(
                    status_code=400,
                    content=channel.format_error(MULTIPART_RESOLVE_FAILED, stage="multipart_parse"),
                )
            except Exception as exc:  # noqa: BLE001  服务端故障：记错误日志，对外给固定文案
                # **不是客户端的错，却同样回 400——所以必须留错误日志**。典型是运行环境
                # 不兼容：表单解析器不认上面显式传的限额参数（框架版本低于依赖声明的下界）
                # 时当场抛类型错误，每一个 multipart 请求都会落到这里。只回 400 而不记日志，
                # 运维看到的是「客户端报文有误」，multipart 这条能力实际已不可达。
                #
                # **异常原文只进日志，对外给固定文案**：它是服务端内部的故障描述（形参名、
                # 调用栈里的类名），对客户端既无用又泄露实现。对外文案与客户端报文有误时同一句
                # 上游固定文案（`MULTIPART_RESOLVE_FAILED`）。
                _logger.exception(
                    "multipart 表单解析在服务端失败，按解析失败回 400：类型=%s",
                    type(exc).__name__,
                )
                return JSONResponse(
                    status_code=400,
                    content=channel.format_error(MULTIPART_RESOLVE_FAILED, stage="multipart_parse"),
                )
            # 表单项拆成两个通道，照上游：文件进文件序列、普通字段进请求体。普通字段的原文
            # 另挂一份在请求体上，通道只从那一份转片段（见下方组请求体处）。
            # **保序取项**，同名普通字段取最后一个——与 JSON 体的字典语义一致。
            form_body: dict[str, Any] = {}
            collected: list[tuple[str, str, str, bytes]] = []
            # **表单用完即关**：解析器把超过内存阈值的上传文件写进磁盘临时文件，框架只关闭
            # 它自己按表单形参解析的表单，这里手工解析的不管。文件字节在下面已读进内存，
            # 此后表单不再有用；不关，临时文件与句柄要等垃圾回收才释放，单个请求最多
            # 100 个文件、每个最多 10MB，并发时会堆积。超限拒绝那条提前返回的路径同样经过这里。
            try:
                # **按类型分辨文件与普通字段，不按「有没有文件名」分辨**：
                # 上传对象的文件名本身可以为空，那种片段仍是文件；而普通字段是字符串。
                for key, value in form.multi_items():
                    if isinstance(value, str):
                        form_body[key] = value
                        continue
                    # **读字节之前再按上传对象自报的大小核一次**（详设 §4.9）：超限文件已由
                    # 解析器子类在写出前拒绝，这里是同一上限的第二道，防解析器换实现后
                    # 超限文件被整份读进内存。该大小在表单项交出来时已是完整值。
                    size = getattr(value, "size", None)
                    if size is not None and size > MAX_RAW_DECODED_BYTES:
                        # 上游由容器在解析阶段按限额拒绝，同样落到 `handleMultipartFailure`、回固定文案。
                        _logger.info(
                            "multipart 文件超过单文件上限：字段=%s 字节=%s 上限=%s",
                            key, size, MAX_RAW_DECODED_BYTES,
                        )
                        return JSONResponse(
                            status_code=400,
                            content=channel.format_error(MULTIPART_RESOLVE_FAILED, stage="multipart_parse"),
                        )
                    collected.append(
                        (key, value.filename or "", value.content_type or "", await value.read())
                    )
            finally:
                await form.close()
            # **主输入在这一层归一成通道认识的嵌套形态**（详设 §4.9）。
            #
            # 通道提取主输入的方法只认 `input.query` 这类**嵌套**结构（对齐存量，
            # 且有存量差分判据钉着它与存量等价），而 multipart 表单是**平的**——
            # 不归一，主输入恒取不到，一次带指令的 multipart 调用会变成空请求。
            #
            # **归一放在路由层而不是改那个提取方法**：改它会让带顶层同名键的 JSON
            # 请求行为跟着变，与存量分叉，而那条等价关系正被差分判据锁住。
            # 协议适配本就是入口层的职责，通道层不必知道 multipart 这件事。
            main_input = form_body.pop("query", "")
            # **字段取值照上游按 JSON 或原文进请求体**（`extractFormFields` 对每个取值调
            # `parseJsonOrPlainText`）：宿主通道从请求体读到的是解析后的结构，与上游宿主
            # 适配件从 `Context.body` 读到的一致——例如表单里的 `stream=false` 读到的是
            # 假值而不是非空字符串。主输入是本轮指令，取原文，不解析。
            fields = {key: parse_json_or_plain_text(value) for key, value in form_body.items()}
            # **文件与原文挂在请求体对象上，不加通道方法的形参**（照上游：文件是
            # `Context` 的一个组成项，适配件的方法只收 `Context`）。按旧签名写的宿主通道
            # 因此照常装配、照常受理——加形参会让装配期的契约核对拒掉每一个这样的通道。
            #
            # **归一后的主输入与客户端自带的同名字段冲突时，主输入胜出**：客户端表单里的
            # `input` 字段若后展开，会把归一后的主输入整个盖掉，本轮指令丢失、业务 Agent
            # 收到空查询。`input` 是主输入的嵌套键、属控制字段，客户端的同名字段因此既不进
            # 请求体，也不转片段（内置通道按字段名跳过控制字段），只在表单原文里留着。其余
            # 字段与键的次序照旧。没有 `query` 字段时不做归一，请求体就是各字段本身，客户端的
            # `input` 字段照旧原样进请求体。沿革见台账 NAR-0139。
            body = MultipartBody(
                {
                    "input": {"query": main_input},
                    **{key: value for key, value in fields.items() if key != "input"},
                }
                if main_input
                else fields,
                files=collected,
                form_fields=form_body,
            )
        elif "application/json" not in content_type:
            return JSONResponse(
                status_code=415, content=channel.format_error(None, stage="content_type")
            )
        else:
            try:
                decoded = await request.json()
            except Exception as exc:  # noqa: BLE001  非法 JSON 体
                return JSONResponse(
                    status_code=400, content=channel.format_error(exc, stage="json_parse")
                )
            if not isinstance(decoded, dict):
                return JSONResponse(
                    status_code=400, content=channel.format_error(None, stage="body_type")
                )
            body = decoded
        path_params = {
            "project_id": project_id,
            "agent_id": agent_id,
            "conversation_id": conversation_id,
        }
        try:
            parsed = channel.parse_request(
                body,
                path_params=path_params,
                headers=dict(request.headers),
                params=dict(request.query_params),
                # **调用形态与 multipart 接入之前逐字相同**，JSON 与 multipart 请求都是这四项：
                # multipart 的文件与表单原文在 `body`（`MultipartBody`）上。JSON 请求的
                # `body` 是解析出的普通字典，通道据此不从它转片段——请求体里的业务字段
                # 不是表单字段，转了 JSON 路径就变了。
            )
        except ValueError as exc:
            return JSONResponse(
                status_code=400, content=channel.format_error(str(exc), stage="parse")
            )

        # 记下本次请求供后续南向复用（Feat-Func-004b §2.3.1.1）。
        # **在进编排之前写**：南向可能在本轮执行中就发起，晚写会让它读到空。
        # 下面先建执行上下文、判片段限额，再写它：建上下文只做映射，既不发起南向、
        # 也不读这份快照（读它的只有南向调用与链路标识的读回），排在前面不影响它。
        # 未注入存储件时静默跳过——那是「没配这个能力」，不是错误。
        # **受理即绑关联字段**（`CL-d8f7165a3839`）：此后本请求内的每条日志
        # 都自动带上 agent / context 三元组，调用点一个字都不用写。REST 是三条入站入口之一，
        # 不在这里绑的话，只起本入口的宿主日志里三个字段一个都没有，而日志照常输出、不报错。
        #
        # **本入口没有 task 标识**：REST 请求在进编排之前还没有 Task，
        # 绑会话标识即可；task 位由 A2A 执行器在真正建 Task 时补上。沿革见台账 NAR-0140。
        bind_agent_identity(agent_id)
        # 批二（X6）：trace_id **以载体为准**——中间件是标识归一的唯一归一点
        # （traceparent 真实续根 / metadata 复用 / 快照读回 / 降级生成四级），
        # `parsed.trace_id` 只是请求体解析出的原始值。快照落原始值会让
        # 南向复用一个与归一后标识对不上的值（跨节点断链）。载体缺席
        # （未启用轨迹/读体失败放行）才退回解析值。
        from agent_runtime.adapters.trajectory_context import get_carrier  # noqa: PLC0415

        _carrier = get_carrier()
        _normalized_trace_id = (
            (_carrier.trace_id if _carrier is not None else '') or parsed.trace_id
        )
        # **链路标识随本轮请求绑上日志**（需求五）：运维拿它把本版这一段的日志
        # 与上下游拼起来；存量的日志上下文同样绑 trace／agent／conversation 三项。
        # 取值同上面的归一结果——日志与快照同一标识。沿革见台账 NAR-0141。
        bind_call_identity(context_id=conversation_id, trace_id=_normalized_trace_id)
        # **执行上下文在这里建，先于记会话快照、流控探针与准入**：片段限额要判的是
        # 最终进入执行的片段，得先有执行上下文才判得了。
        ctx = channel.build_context(parsed)
        # **执行上下文的流式标记以入口解析结果为准**，照上游
        # `CustomRestA2ABridge.callContext(prepared.stream())`：桥接件把宿主解析出的
        # `command.stream()` 写进调用上下文的 `_a2a_stream`，执行件据此分流失败文案，
        # 与宿主怎样构造执行输入无关——同一请求只有一个流式来源。本侧路由按 `parsed.stream`
        # 分同步与 SSE 两路，执行失败的对外文案却按执行上下文的 `stream` 分；宿主
        # `build_context` 不传 `stream` 时两者对不上（工厂缺省为非流式），流式请求失败会给出
        # 非流式文案。沿革见台账 NAR-0142。
        if ctx.stream is not bool(parsed.stream):
            ctx = dataclasses.replace(ctx, stream=bool(parsed.stream))
        # **片段限额在通道产出执行上下文之后、落任何状态之前判**（FEAT-036 R-RT-4：multipart
        # 适配后的片段进入与标准入站相同的校验链路）。照上游 `CustomRestA2ABridge.prepare`：
        # 宿主适配件转出消息后先判会话标识（本版在上面解析那一步）、再判片段，然后才轮到准入与
        # 会话占用；判定用的是标准入站那一份 `check_part_limits`，违规回 400 与上游同一错误码。
        #
        # **两处都判**。上游判的是适配件的唯一产物、即发出去的那条消息的片段；本版通道分两步
        # 产出，片段可以挂在任一步上：
        # - 执行上下文里本轮消息携带的片段（`last_user_parts()`，首轮与续接轮交给执行的正是
        #   这一份）。接入指南让宿主通道在建上下文时用 `ServeRequest.of_parts` 挂文件，
        #   只判解析产物的话，这样挂上的片段不经任何判定就到了业务 Agent；
        # - 解析产物上的片段。宿主通道可以只挂在这里、不在建上下文时带上。
        # 内建通道两处是同一批片段（只带文本字段的 multipart 请求也一样），判两次结论不变。
        #
        # **对每个请求都判，不只判 multipart**：上游对 JSON 请求转出的片段同样判；本版的参考
        # 通道对 JSON 请求两处都是空的、判了也是空判，而宿主通道若从 JSON 请求体转出片段，
        # 这里是它们到达业务 Agent 之前唯一的一道。通道的解析产物不带片段属性时按空元组算。
        #
        # 位置在记会话快照与准入之前：被拒的请求不写快照、不占额度，与上游校验先于这两步一致。
        # 沿革见台账 NAR-0143。
        try:
            check_part_limits(_parts_for_limits(getattr(parsed, "parts", ()) or ()))
            check_part_limits(_parts_for_limits(ctx.last_user_parts()))
        except PartLimitExceeded as exceeded:
            return JSONResponse(
                status_code=400,
                content=channel.format_error(exceeded.located(_PARTS_PATH), stage="part_limits"),
            )
        await record_inbound_request(
            session_store,
            conversation_id,
            build_snapshot(
                headers=dict(request.headers),
                params=dict(request.query_params),
                body=body,
                agent_id=agent_id,
                # **追踪标识取本次请求的那个**（上面归一后的 `_normalized_trace_id`），不让它
                # 现造：漏传时快照里落的是新生成的随机值，南向报文带着一个对不上的标识出去，
                # 跨节点串不起来，而两端各自看都正常。沿革见台账 NAR-0144。
                trace_id=_normalized_trace_id,
            ),
        )

        # **流控探针快路径**：查询以既定前缀开头时不进编排，直接返固定体——照存量。
        #
        # 存量：`dispatch.py` 的 `start_http_request_span` 定义前缀、`_build_request` 判定、
        # `_build_flow_control_probe_response` 构造四键体、`limited_generate` 与 `probe_generate`
        # 在建 Task 映射之后、进编排之前分流；
        # 流式与非流式各返一份**相同内容**（流式只包一层 SSE 帧，无常规事件信封）。
        # 存量的流控测试工装（`run_flow_control_cases.py`）拿它当探活入口，不分流的话每次探活
        # 都是一次真实的业务调用。
        #
        # **它不在裁定 D-4 的范围内**：D-4 登记「本版不交付」的是限流**错误面**的
        # 三个冻结事实（错误码 `100001`、文案、5 字段拒绝体）。探针是 200 正常路径上的
        # 路由行为，且**无 Redis 计数依赖**——实现它不需要先实现限流。沿革见台账 NAR-0145。
        if parsed.query.startswith(_FLOW_CONTROL_PROBE_PREFIX):
            probe = {
                "success": True,
                "answer": "flow-control-test-ok",
                "conversation_id": conversation_id,
                "agent_id": agent_id,
            }
            if parsed.stream:
                async def _probe_frame():
                    yield f"data: {json.dumps(probe, ensure_ascii=False)}\n\n"

                return StreamingResponse(
                    _probe_frame(), media_type="text/event-stream", headers=SSE_HEADERS
                )
            return JSONResponse(content=probe)

        # **任务级准入闸**（Feat-DFX-002b 准入控制，`CL-c3c19348d03d`：准入检查必须在
        # 任务接入前执行）。放在流控探针之后——探针"无 Redis 计数依赖"是既定
        # 裁定（D-4 范围说明），不该被本特性引入的 Redis 依赖打破。达到上限时在任务
        # 接入前拒绝：不创建 Task、不推进 Task 状态，与 `CL-6faf183f6baa`
        # "超限拒绝时不得创建 Task"一致（会话请求快照由更早的上下文装配步骤写入，
        # 本闸不改它）。
        acquired_slot = None
        if admission is not None:
            acquired_slot = await admission.try_acquire(conversation_id)
            if acquired_slot is None:
                # **格式与级别都是上游 L2 §3.4 逐字定的**（上游 `CustomRestA2ABridge.logRejected`
                # 与 A2A 入口同一格式、同一级别）：拒绝时刻由日志记录自带的时间戳承担，
                # 不另造字段。`currentActive` 读准入闸的权威计数（与 503 判定同一批数据），
                # `maxConcurrent` 读配置上限——两者正是运维判断「是不是该调上限」的依据。
                # **计数读是诊断动作**：拒绝已在上方的 `try_acquire` 确定，这次读若失败
                # （如 Redis 瞬断）不得把已确定的 503 变成 500、丢掉拒绝信封与这条日志，
                # 失败时记 `unknown`。
                try:
                    current_active = await admission.current_count()
                except Exception:  # noqa: BLE001 —— 诊断读失败不能碰已确定的拒绝
                    current_active = "unknown"
                _logger.warning(
                    "[CONCURRENCY] task_rejected conversationId=%s currentActive=%s "
                    "maxConcurrent=%s reason=\"limit_reached\"",
                    conversation_id, current_active,
                    admission.max_concurrent_tasks,
                )
                return JSONResponse(
                    status_code=503,
                    content=channel.format_error(
                        ADMISSION_REJECTED_DETAIL, stage="admission",
                    ),
                )

        # **不变量：走到这一行时 `acquired_slot is None ⇔ admission is None`**——
        # `admission` 非空但被拒绝的请求已经在上面 503 提前返回，不会到这里；
        # 故 `acquired_slot is None` 在此处只可能是"未配置准入闸/配置为不限制"，
        # 不会与"准入被拒绝"混淆。
        #
        # 活跃任务登记用的 `correlation_id`（Feat-DFX-002b 活跃任务查询）：`admission` 给出
        # 占用凭据就用它——与本轮准入占用同一个生命周期，两者不会不同步；否则
        # （`admission` 未配置或配置为"不限制"）只要 `active_task_query` 被注入，
        # 就现场生成一个全局唯一的 `uuid4` 兜底——**不能用任何可能被复用的确定性
        # 值**，那正是 `_release_admission` docstring 记录的 correlation_id 复用
        # 竞态的根源。登记只取决于 `active_task_query` 是否注入，与 `admission`
        # 是否存在解耦，`max-concurrent-tasks=-1` 部署下才有登记动作可依附。
        # **`active_task_query` 注入时 `tracking_id` 必非空**：赋值在这里、使用在下文远处，
        # 两处靠两个独立条件耦合；收成显式的局部量 `registered_id`，让不变量与类型同时成立。
        # 沿革见台账 NAR-0146。
        tracking_id: Optional[str] = acquired_slot
        if tracking_id is None and active_task_query is not None:
            tracking_id = uuid.uuid4().hex
        #: 登记路径专用：仅当 `active_task_query` 注入时才有意义，此时必非空。
        registered_id: str = tracking_id or ""

        # **`try` 为保护本次准入占用**——下面这段（`recovery_point`/`begin_turn`/`on_task_working`）
        # 起轮解析的两类可见失败先还额度再回响应（`ConversationTaskConflict` 回 409、`TaskStoreUnavailable`
        # 回 503），其余异常由 `except BaseException` 只做资源清理、随即无条件重新抛出同一个异常。不包这一层的话，抛出点之前
        # `acquired_slot` 已经拿到，而抛出点之后走不到非流式分支的 `try/finally`，也走不到
        # 流式分支的 `_release_after`，槽位会一直占到 TTL 过期。
        #
        # **catch `BaseException` 不是 `Exception`**：本协程运行在请求处理
        # 的 await 链上，客户端此刻断连时事件循环注入的是 `asyncio.CancelledError`
        # ——它是 `BaseException` 子类，`except Exception` 拦不住（`_sse_frames`
        # 里断连判定同一个理由，见该函数 `except (asyncio.CancelledError,
        # GeneratorExit)` 的说明）。这里同样必须先清理再放行，否则断连发生在
        # 这段窗口内时槽位一样会泄漏。沿革见台账 NAR-0147。
        #: 本轮的待决权限确认清单（护栏确认来路校验的事实来源，§4.6.4/T87）。
        #: 未接任务存储的降级形态取不到来源——那种装配在护栏启用时启动即失败（§4.2.5），
        #: 这里保持空映射。
        permission_pending: dict[str, str] = {}
        #: `begin_turn` 已把 Task 推到 WORKING 之后、处理器执行之前失败（活跃任务登记抛错等）时，
        #: 清理路径要把这个 Task 结算掉：否则它以 WORKING 留在存储里，下一轮起轮照上游 `resolveTaskId`
        #: 判「会话正忙」回 409，存储恢复后会话仍永远正忙（镜像检视 2026-10-30 实测；上游 `executeRequest`
        #: 在准入成功之后才 `startWork`，本入口登记要用 `begin_turn` 给的标识，顺序反过来，故以补偿代替）。
        turn_started = False
        try:
            # 三条负载记录的第一条（上位详设 §3.4，级别 INFO）：负载变化必须记日志，
            # 不因未达上限而跳过（`CL-30ee1128447c`），与 A2A 中间件、上游执行器的行为一致。
            # **位置在下方的 `except BaseException` 清理保护内**：计数读的 `await` 期间若协程
            # 被取消（断连/关停），`CancelledError` 越过 `except Exception`，落在保护区里才会
            # 释放槽位；放在保护区外，取消会跳过两处清理路径、槽位泄漏到 TTL 过期。
            # `taskId` 用 `tracking_id`（占用凭据；真实 Task ID 此刻尚未创建）。释放日志在接了
            # 任务存储时记真实任务标识，与这里不是同一个值，两条按 `conversationId` 对上。
            # 沿革见台账 NAR-0148。
            if tracking_id is not None and admission is not None:
                try:
                    current_active = await admission.current_count()
                except Exception:  # noqa: BLE001 —— 诊断读失败不能碰主流程
                    current_active = "unknown"
                _logger.info(
                    "[CONCURRENCY] task_admitted taskId=%s conversationId=%s "
                    "currentActive=%s maxConcurrent=%s",
                    tracking_id, conversation_id, current_active,
                    admission.max_concurrent_tasks,
                )
            # 该会话在等待续接 → 本次消息为续接输入（取出锚点并清登记，单等待点推进一次）。
            # 续接锚点：接了任务存储就读**标准 Task 的状态**（与协议入口同一条规则），
            # 否则读入口自持的登记表。
            if binding is not None:
                # **存储故障一律上抛，不在这里翻译成任何「看起来正常」的响应。**
                #
                # 存量在同一位置零兜底（存量 `dispatch.py` 的 `limited_generate` 里
                # `task_id = await redis.get(conv_task_key)` 是裸调用，`RedisClient.get` 不吞异常，
                # 全仓无异常处理器），抛到框架，对外就是 500。返回存量形态的 200 加空答案则与
                # 「智能体正常跑完、答案为空」逐字节一样：若这是一次续接输入，用户补充的那句话
                # 被丢弃且无任何信号，违反 `resilient.py` 的红线「故障下只会失败，绝不返回看起来
                # 正常的值」。
                # 可续接时是锚点（取不到为空串，按不绑定锚点续接），不可续接时是 None。
                # 沿革见台账 NAR-0149。
                recovery_id = await binding.recovery_point(conversation_id)
            else:
                # **只读不清**，与上面接了任务存储那条同构：那条读的是标准 Task 的状态，
                # 执行失败时 Task 状态不变、锚点还在，客户端可以再试一次。
                #
                # 取出即毁（`pop`）的话，`resume_query` 因非中断原因失败（远端超时、框架异常）时
                # 等待态已经清掉，而失败并没有推进那个等待点：客户端从此续接不上那个中断，且没有
                # 任何信号。清理改由执行结果驱动（见 `_settle_waiting`）。
                # 与接了任务存储那一支同一规则：会话在等待就续接，锚点为空串时按不绑定锚点续接；
                # 不在等待为 None（不带锚点的等待点不得被 `or None` 折成新请求）。
                # 沿革见台账 NAR-0150。
                recovery_id = waiting.get(conversation_id)
            # **本轮受理即推 `WORKING`**，新轮与续接轮都推——权威 `CL-435fc9704bee` 的多轮 MUST
            # 是 `WORKING -> INPUT_REQUIRED -> WORKING`；不推的话，会话只要中断过一次，那个
            # `INPUT_REQUIRED` 就一直留着，此后每条新消息都被当成续接
            # （详见 `task_binding.begin_turn`）。
            #
            # 位置在读锚点**之后**：锚点是本轮的输入，推 `WORKING` 会覆盖状态消息，
            # 顺序反了就读不到锚点了（锚点仍进 history，但没必要绕）。沿革见台账 NAR-0151。
            if binding is not None:
                # **待决清单必须在 `begin_turn` 之前读**（详设 §4.6.4/T87）：`begin_turn` 会
                # 把 Task 的状态消息覆盖成工作中，之后再读中断值已被换掉、清单必空——
                # 空清单让确认载荷通不过来路校验，表现为「用户点了允许、系统当普通续接处理」。
                # 存储故障照周边姿态裸抛（不静默吞）。
                #
                # **读到读完之后、`begin_turn` 之前若并发取消完成**，读到的是取消前的清单，
                # 这一点已被既有守卫兜住、不需要第二道：`cancel` 与 `begin_turn` 共用
                # `RestTaskBinding._lock_for(会话)`（同一条会话锁，见两者的 `async with`），
                # 取消先完成时 `begin_turn` 经 `_resolve_turn_task` 读到的那个 Task 已是终态、
                # 不算活跃，解析返回 `None`，于是**另建一个 Task**并把本轮记在
                # 它上面。此时本变量读到的是**取消前**的清单：受理件可能仍判通过，但续接
                # 指向的等待点已随取消终结，框架侧找不到挂起点，走 `Feat-Func-008b` 的
                # 「恢复上下文不可用」既有表面——不会把确认应用到新 Task 上，也不会复活旧 Task。
                # 真正要裁决的是「取消之后这条在途消息还算不算数」，属入口与取消的竞态，
                # 不在 T87 的读取次序范围内（`remember_interrupts` 里同形的「取消先拿到锁
                # 那一种」已有终态守卫，可作对照）。
                permission_pending = await binding.permission_pending(conversation_id)
                # 同上：存储故障上抛。存量在写状态的位置
                # （`.legacy-oracle/applications/a2a_service/orchestrator/state/`
                # 下 `task_state_manager.py` 的 `update_task_status`）同样零兜底。
                # **本轮 Task 标识写进请求上下文**：远端委派批次据它定位父任务
                # （`agentEvent.source.taskId`，权威 `CL-e49b448ba3bb`）。
                # 丢掉返回值时 `ctx.task_id` 恒空，整条投射轨在这条入口上建不出来。
                ctx = ctx.with_task_id(await binding.begin_turn(conversation_id))
                turn_started = True
                # 活跃任务登记（Feat-DFX-002b 活跃任务查询）：接了任务存储、真实 task_id 可得，
                # 登记它。`correlation_id` 用 `tracking_id`（`acquired_slot` 或现场
                # 生成的 `uuid4`，见上方计算处的说明）。
                if active_task_query is not None:
                    await active_task_query.on_task_working(
                        registered_id, task_id=ctx.task_id, conversation_id=conversation_id,
                    )
            elif active_task_query is not None:
                # **退化装配**（未接任务存储，`binding is None`）：真实 Task ID 永远拿不到。
                # 用 `conversation_id` 当最佳努力标识——与 A2A 入口对"诊断标记"的既有
                # 处理是同一个精神：拿不到真实标识就用能拿到的那个，这不是真实 Task ID。
                await active_task_query.on_task_working(
                    registered_id, task_id=conversation_id, conversation_id=conversation_id,
                )
        except ConversationTaskConflict as exc:
            #: 会话里已有不能接续的 Task（提交、工作中、待认证等）：本轮不起，回 409（上游 `resolveTaskId`）。
            #: 额度照下面那一支的口径先还，再回响应。
            if tracking_id is not None:
                await _release_admission_before_reply(
                    admission, tracking_id, active_task_query,
                    task_id=ctx.task_id, conversation_id=conversation_id,
                )
            return JSONResponse(status_code=409, content=channel.format_error(exc.message, stage=exc.code))
        except TaskStoreUnavailable as exc:
            #: 起轮前任务存储不可用（列举、取当前值、写状态失败，页标记重复或页畸形）：本轮不起，回 503
            #: （上游 `loadTasks` 同）。是可见的失败，不是「看起来正常」的响应；额度照上一支的口径先还。
            #: 只记类型（原因链里的存储异常正文可能带连接串、口令），同上一支。
            _logger.warning("起轮前任务存储不可用：会话=%s（%s）", conversation_id, type(exc.__cause__ or exc).__name__)
            if tracking_id is not None:
                await _release_admission_before_reply(
                    admission, tracking_id, active_task_query,
                    task_id=ctx.task_id, conversation_id=conversation_id,
                )
            return JSONResponse(
                status_code=503, content=channel.format_error(TASK_STORE_UNAVAILABLE_DETAIL, stage="task_store_unavailable")
            )
        except BaseException:  # noqa: BLE001  只清理、无条件重抛，见上方说明
            #: 额度归还放 `finally`：补偿结算被取消打断时归还仍要执行（DFX-002b §4.5「异常终止、超时或被取消
            #: 必须释放、不得泄漏」；全量检视 2026-10-30 实测补偿被取消后登记与槽位都没还、上限 1 时下一请求 503）。
            try:
                if turn_started and binding is not None:
                    await _settle_failed_start(binding, conversation_id, ctx.task_id)
            finally:
                if tracking_id is not None:
                    await _release_admission(
                        admission, tracking_id, active_task_query,
                        task_id=ctx.task_id, conversation_id=conversation_id,
                    )
            raise
        # 待决清单随本轮请求进续接块：`ServeOrchestrator` 的确认受理据此判来路（§4.6.4 校验 c）。
        # **只在本轮是续接时带上**：新请求没有可受理的确认，带上空映射与不带的语义相同，
        # 但不带的路径更少一层元数据噪声。
        if permission_pending and recovery_id is not None:
            ctx = ctx.with_permission_pending(permission_pending)
        #: 两个函数的参数照上游签名收进 `_RequestPlan` 具名元组（门禁 G.FNM.03），
        #: **准入闸的占用与释放照旧包在外层**——参数怎么打包与「这一轮占没占额度」
        #: 是两件正交的事。沿革见台账 NAR-0152。
        _plan = _RequestPlan(
            channel, orchestrator, ctx, agent_id, conversation_id, waiting, recovery_id, binding,
            _normalized_trace_id, _client_ref_of(body),
        )
        if parsed.stream:
            frames = _sse_frames(_plan)
            if tracking_id is not None:
                frames = _release_after(
                    frames, admission, tracking_id, active_task_query,
                    task_id=ctx.task_id, conversation_id=conversation_id,
                )
            return StreamingResponse(
                frames,
                media_type="text/event-stream",
                headers=SSE_HEADERS,
            )
        try:
            projected = await _aggregate(_plan)
        finally:
            # **无条件释放，不分支成功/失败**——`CL-24610fbd3ca6`"任务异常终止时
            # 必须释放额度，不得泄漏"没有把异常路径排除在外。
            #
            # **顺序委托给 `_release_admission`**：先解除活跃任务登记、再释放
            # 准入槽位——不是原地两条独立调用，理由见该函数 docstring（独立复核
            # 发现的 correlation_id 复用竞态）。
            if tracking_id is not None:
                await _release_admission(
                    admission, tracking_id, active_task_query,
                    task_id=ctx.task_id, conversation_id=conversation_id,
                )
        # 非数与正负无穷照上游 Jackson 写成字符串，不让 JSON 响应拒写、整轮 500。
        # 沿革见台账 NAR-0153。
        return projected if isinstance(projected, JSONResponse) else JSONResponse(special_floats_as_text(projected))

    return router


#: multipart 解析失败时对外的固定文案，逐字取自上游 `CustomRestAutoConfiguration.resolveMultipart`／
#: `handleMultipartFailure`（`new CustomRestFailure(400, "invalid_multipart", "Failed to resolve the multipart request")`）。
#: 上游不论失败原因（报文格式、缺边界、容器按限额拒绝超大文件或超多字段）一律回这一句、HTTP 400、
#: 错误码 `invalid_multipart`，解析库与容器的原文不上 wire。
MULTIPART_RESOLVE_FAILED = "Failed to resolve the multipart request"

#: 起轮前任务存储不可用时传给通道 `format_error` 的描述，逐字取上游 `CustomRestFailure(503, …)` 的文案。
TASK_STORE_UNAVAILABLE_DETAIL = "The task store is unavailable"

#: 准入拒绝传给通道 `format_error` 的失败描述（**一句字符串，不带错误码**）。
#: 文案逐字取上游 `CustomRestA2ABridge` 的 `CustomRestFailure(503, "concurrent_limit_reached",
#: "Concurrent task limit reached")`；对外错误码由通道的 `admission` 规格决定，
#: 宿主自写通道得到的是这句描述、码由宿主自定（详设 §2.3.3）。不能传 `None`：
#: 参考通道会落到缺省规格，输出 `"message": "None"`。沿革见台账 NAR-0154。
ADMISSION_REJECTED_DETAIL = "Concurrent task limit reached"

#: multipart 分支认的媒体类型（小写，不含参数）。权威 FEAT-036 R-RT-4 只规定这一种。
_MULTIPART_FORM_DATA = "multipart/form-data"


async def _read_multipart_form(
    request: Request, *, max_part_size: int, max_files: int, max_fields: int
) -> FormData:
    """按 multipart 线格式解析请求体，**不经 `Request.form` 再判一次媒体类型**。

    `Request.form` 在解析之前自己再判一次媒体类型：它取**原始头值**、经解析库的头值
    拆分函数取出类型后与小写的 `multipart/form-data` 逐字节比较，而那个函数只在头值
    不带参数时才转小写。于是 `Multipart/Form-Data; boundary=…` 这类合法写法
    （媒体类型大小写不敏感，RFC 7231）判不中，它不报错、交回一张空表单——
    请求以空查询被受理，文件与字段全部丢失。入口已经按归一化的媒体类型判过，
    这里直接交给同一个解析器，它只从头值里取边界与字符集参数，不看类型。
    上游 Java 同样大小写不敏感：宿主入口判 multipart 用的是 Spring 的
    `StandardServletMultipartResolver.isMultipart`（忽略大小写比较前缀）。

    **解析器报的格式错误照 `Request.form` 在应用内的做法包成 400 异常**：
    它对解析器的这类异常就是这样转的。调用方（`build_rest_router` 里的 `handle`）对外只回上游固定文案 `MULTIPART_RESOLVE_FAILED`，异常明细只进日志。

    **请求体没走到结束分隔行即判解析失败**（抛 `ValueError`，与解析库报线格式错误同类）：
    解析库在流结束时不核对自己是否走到了结束状态（其收尾方法只有一句待办注释），
    缺少结束分隔行、或在某个文件中途截断的请求体照常交回——未收完的那个片段被静默
    丢掉，请求带着残缺的输入被受理。判据取「已有片段开始、却没读到结束分隔行」，
    与上游经 Tomcat 解析的结局一致：一旦进入首个片段，流在结束分隔行之前结束即解析失败，
    上游据此回 400、`invalid_multipart`；连首个分隔行都没走完的请求体（含空请求体）
    上游按零个片段受理，本版同样放行。
    """
    parser = _CompletionTrackingParser(
        request.headers,
        request.stream(),
        max_files=max_files,
        max_fields=max_fields,
        max_part_size=max_part_size,
    )
    try:
        form = await parser.parse()
    except BaseException as exc:
        # **先关解析器为本请求建的临时文件，再抛**（待修清单 N118）。照 starlette 1.6.0
        # `MultiPartParser.parse` 的 `except BaseException` 清理；依赖下界 0.44.0 的同一处只接
        # `MultiPartException`，解析库抛 `ValueError`（线格式错误）或读流出错时临时文件留着等垃圾回收。
        # 已关的文件再关一次是空操作，故高版本上重复关无害。
        parser.close_unfinished_files()
        if isinstance(exc, MultiPartException):
            raise StarletteHTTPException(status_code=400, detail=exc.message) from exc
        raise
    if parser.part_started and not parser.ended:
        # 解析器已为收到的文件建了临时文件；判失败之前先关，调用方拿不到这张表单。
        # 表单里只有收完的文件；最后那个没收完的文件只登记在解析器上，另关。
        await form.close()
        parser.close_unfinished_files()
        raise ValueError(_TRUNCATED_MULTIPART)
    return form


#: 请求体没走到结束分隔行时抛出的异常明细（只进日志；对外只回固定文案 `MULTIPART_RESOLVE_FAILED`）。
_TRUNCATED_MULTIPART = "请求体在结束分隔行之前中断，最后一个片段不完整"


class _CompletionTrackingParser(MultiPartParser):
    """记下解析是否进入过片段、是否读到了结束分隔行（`--边界--`）；文件片段写出前判大小。

    两个事实都来自解析库的回调：进入片段即回调片段开始，读到结束分隔行即回调结束。

    **文件片段同样受单片段上限约束**（待修清单 N18）：父类只对非文件字段判上限，文件片段的
    数据直接进待写队列，超限文件整份写进临时文件后才由入口按自报大小拒绝。这里在数据进队列
    之前累计本片段字节，超过上限即抛解析异常——父类解析循环据此关掉已建的临时文件，入口回
    上游固定文案。上游由容器 multipart 参数在解析阶段拒绝，同样不会把超限文件写出来。
    """

    part_started = False
    ended = False
    _part_bytes = 0

    def on_part_begin(self) -> None:
        super().on_part_begin()
        self.part_started = True
        self._part_bytes = 0

    def on_part_data(self, data: bytes, start: int, end: int) -> None:
        if self._current_part.file is not None:
            self._part_bytes += end - start
            if self._part_bytes > self.max_part_size:
                raise MultiPartException(f"File exceeded maximum size of {self.max_part_size} bytes.")
        super().on_part_data(data, start, end)

    def on_end(self) -> None:
        super().on_end()
        self.ended = True

    def close_unfinished_files(self) -> None:
        """关掉解析器为本请求建的全部临时文件，含最后那个没收完、不在表单里的文件。

        解析库把每个上传文件的临时文件登记在自己的出错清理表上，只在它自己抛错时逐个关；
        请求体在结束分隔行之前中断时它不抛错，那张表就没人关。已关的文件再关一次是空操作。
        沿革见台账 NAR-0155。
        """
        for tempfile in self._files_to_close_on_error:
            tempfile.close()


#: 片段违规描述里的参数路径。**照上游取 `/a2a` 的同一路径**：上游共享规则
#: `A2aPartRules.validate` 的违规描述自带它，custom-rest 桥接件把那句原样拼在
#: `Invalid parts: ` 之后，两条入站对外的违规描述因此同文。
_PARTS_PATH = "params.message.parts"

#: 流控探针的查询前缀。取自存量常量
#: `.legacy-oracle/applications/a2a_service/api/dispatch.py` 的 `FLOW_CONTROL_TEST_QUERY_PREFIX`。
_FLOW_CONTROL_PROBE_PREFIX = "flow-control-test:"

#: 存量的两个终答事件名（冻结事实，见 `COMPAT-SURFACE-INVENTORY.md` 的
#: 「二、事件类型面（北向 SSE）」）。
#: 冻结的是它们在**流式**路径上的出帧；它们在**阻塞路径上作为答案来源**的角色由本文件
#: 承接（`_aggregate`）。
# 终答事件名从领域层取（Feat-Func-002b §4.4：翻译件与投影件不各自写死）。沿革见台账 NAR-0156。
_FINAL_ANSWER_CHUNK = QueryChunk.EVENT_FINAL_ANSWER_CHUNK
_FINAL_ANSWER_END = "final_answer_end"


class _RequestPlan(NamedTuple):
    """一次 REST 执行请求的处理参数包（门禁 G.FNM.03：8 个相关参数具名封装）。

    字段顺序即原两函数的参数序；具名后流式/阻塞两路径共用一包。
    """

    channel: Any
    orchestrator: Any
    ctx: Any
    agent_id: str
    conversation_id: str
    waiting: Any
    recovery_id: Any
    binding: Any
    #: 本轮归一的调用链标识（受理处算出，与日志上下文同一值）：身份登记在流的消费处，
    #: 那里读不到日志上下文变量，故显式带下来（§4.8.1，T68/T75）。
    #: 缺省空串：只关心执行本身的调用方（判据里的替身等）无需为此改动。
    trace_id: str = ""
    #: 请求体顶层的客户端引用 `clientRef`（§4.8.1 字段表），受理处从请求体取下、随参数包带到
    #: 身份登记处；缺省空串由身份构造件降级为 `unknown`。
    client_ref: str = ""


def _parts_for_limits(parts: Sequence[MessagePart]) -> tuple[MessagePart, ...]:
    """参与片段限额判定的片段：去掉空白文本片段，其余保序。

    照上游 `CustomRestA2ABridge.normalizePart`：判限额前先逐片段归一，文本为空或 `isBlank()`
    的片段归一为空、不进判定列表——不计入片段总数，违规位置的序号也按归一后的列表数。
    片段本身仍随消息交给执行，只是不参与限额。空白按 Java `String.isBlank` 判
    （`is_blank_text`）。沿革见台账 NAR-0157。
    """
    return tuple(
        part for part in parts
        if not (part.kind == KIND_TEXT and is_blank_text(part.text))
    )


def _metadata_task_id(ctx):
    metadata = getattr(ctx, "metadata", None)
    if not isinstance(metadata, dict):
        return ""
    value = metadata.get("task_id")
    return value if isinstance(value, str) else ""


def _client_ref_of(body: Any) -> str:
    """请求体顶层的 `clientRef`（§4.8.1 字段表）；体不是映射、键缺或值非字符串返回空串。

    JSON 请求体是解析出的字典，multipart 请求体（`MultipartBody`）同样是字典，两者同一取法。
    """
    if not isinstance(body, Mapping):
        return ""
    value = body.get("clientRef")
    return value if isinstance(value, str) else ""


def _guardrail_scope_for(plan: "_RequestPlan"):
    """护栏启用时登记本请求的审计身份，未启用返回空（§2.3.1 入站适配层、§4.8.1 状态表）。

    开关取所收编排器的只读属性 `guardrail_enabled`（与 A2A 执行器同一来源）；编排器没有
    这个属性按未启用处理。未启用时不构造身份、不登记、不记降级，零开销。
    """
    if not getattr(plan.orchestrator, "guardrail_enabled", False):
        return None
    return _open_guardrail_scope(plan.ctx, trace_id=plan.trace_id, client_ref=plan.client_ref)


def _open_guardrail_scope(ctx, *, trace_id: str = "", client_ref: str = ""):
    """本入口的护栏审计身份登记（§4.8.1，T68／T76）。

    会话标识取请求的 `conversation_id`——它就是框架会话键，护栏回调按它查得到。
    租户取请求租户（本入口没有总线信封，`ingress_tenant_id` 留空由构造件降级）。
    登记失败返回空，不拖住执行；审计身份缺失由消费侧降级处置（照上游 Java）。
    """
    try:
        from agent_runtime.adapters.guardrail_identity import (  # noqa: PLC0415
            build_guardrail_identity,
            open_guardrail_identity_scope,
        )

        identity = build_guardrail_identity(
            tenant_id=getattr(ctx, "tenant_id", "") or "",
            # 由受理处算好带下来（与日志上下文同一值）：身份登记在流的消费处，
            # 那里读不到日志上下文变量。没有就留空，审计照记并标记降级。
            trace_id=trace_id,
            # 请求体顶层的 `clientRef`，同样由受理处取下带来；没带由构造件降级为 `unknown`。
            client_ref=client_ref,
            # 任务标识优先取请求字段，其次取 metadata 里的关联事实（A2A 同源键）——
            # 本入口在轮次开始时可能还没有任务标识，取不到就留空由消费侧标记降级。
            task_id=getattr(ctx, "task_id", "") or _metadata_task_id(ctx),
            conversation_id=getattr(ctx, "conversation_id", "") or "",
        )
        return open_guardrail_identity_scope(identity)
    except Exception:  # noqa: BLE001 - 登记失败不拖住执行
        _logger.debug("护栏身份登记失败（非致命）", exc_info=True)
        return None


def _drive(orchestrator, ctx, recovery_id, on_cooperative_cancel=None):
    """选执行流：可续接（recovery_id 不是 None，空串表示不绑定锚点）→ resume_query，否则 stream_query。

    `on_cooperative_cancel` 透传给编排层：本轮若因协作式取消（关停排水超时、
    按会话取消）而收束，编排层回调一次。**两条分支都要透传**——续接轮次同样
    会被关停掐断。
    """
    if recovery_id is not None:
        return orchestrator.resume_query(
            ctx,
            ResumeInput(
                user_supplement=ctx.last_user_query(),
                recovery_point_id=recovery_id,
                # 与协议入口同源取本轮消息的 Part（FEAT-036 R-RT-1）：multipart 请求的文件、
                # 数据字段与主查询以外的文本字段都在这里随续接轮交给执行。
                parts=tuple(ctx.last_user_parts()),
                # 待决清单同样交给编排层：入站层在 `begin_turn` 之前从存储的 Task 读出，
                # 经 `ResumeInput` 进到续接块，确认受理据此判来路（§4.6.4/T87）。
                permission_pending=ctx.resume_permission_pending,
            ),
            on_cooperative_cancel=on_cooperative_cancel,
        )
    return orchestrator.stream_query(ctx, on_cooperative_cancel=on_cooperative_cancel)


async def _release_after(
    frames, admission: Optional[TaskAdmissionGate], correlation_id: str,
    active_task_query: Optional[ActiveTaskTracker] = None, *,
    task_id: Optional[str] = None, conversation_id: Optional[str] = None,
):
    """包一层"流耗尽即释放准入额度"（Feat-DFX-002b 准入控制），**同时释放活跃任务登记**
    （Feat-DFX-002b 活跃任务查询，`active_task_query` 未注入则跳过这一步）。

    **`admission` 可以是 `None`**（未配置准入闸/配置为不限制，`correlation_id`
    此时是登记专用的现场生成 `uuid4`，不是槽位键）——`_release_admission` 据此
    只做解除登记，不调用 `admission.release`。

    **`finally` 覆盖全部三种收尾方式**：正常耗尽（`StopAsyncIteration`）、
    内部异常、客户端提前断开（ASGI 服务器对未耗尽的生成器发 `GeneratorExit`，
    Python 生成器的 `finally` 对这一种同样生效）。这与非流式路径的 `try/finally`
    是同一个判断——`CL-02829a5ff76b`"任务进入终态才释放"在流式这里的对应事件
    是"这条 SSE 流事实上结束了"，不是"编排器返回了第一个 chunk"那一刻。

    两个释放动作**共享同一次收尾**，且**顺序固定为先解除登记、后释放槽位**
    （`_release_admission`）——不是两条各自独立的调用，理由见该函数 docstring
    （独立复核发现的 correlation_id 复用竞态：先释放槽位会让下一个占用者抢到
    同一个槽位并写入登记，随后姗姗来迟的解除登记会删掉它刚写的数据）。
    """
    try:
        async for frame in frames:
            yield frame
    finally:
        await _release_admission(
            admission, correlation_id, active_task_query,
            task_id=task_id, conversation_id=conversation_id,
        )


def build_active_task_router(active_task_query: Optional[ActiveTaskQuery] = None) -> APIRouter:
    """活跃任务查询路由（Feat-DFX-002b 活跃任务查询，权威响应契约"2.3 活跃任务查询契约"）。

    独立于 `build_rest_router`——这是一个只读查询端点，与准入闸接入点（登记/释放
    动作）是两个正交关注点：前者回答"现在有哪些活跃任务"，后者回答"这次请求
    能不能进"。放两个不同的构造函数里，调用方（`create_rest_app`/`create_a2a_app`）
    各自决定要不要挂，互不牵连。

    **`active_task_query` 未注入即按权威契约"ext 模块未加载"分支应答**：200，
    `maxConcurrentTasks=-1`、`currentActiveTasks=0`、`tasks=[]`——不是 404，
    不是错误。与 `admission` 参数"未注入即不设限"是同一个既定风格：可选依赖
    不给就退化到最保守的默认行为，而不是报错。

    **`?agentId=` 照 Java `ActiveTaskController.getCurrentActTask`**：给了而空白 → 400 `{"error":"agentId must not be blank"}`；
    给了非空白 → 404 无体——单实例形态没有按智能体分的快照（上游 `ActiveTaskQuery.snapshot(agentId)` 的缺省实现回空），
    不论有没有注入查询件。此前这里不读该参数、一律回全实例快照，调用方察觉不到筛选没生效（测试团队 2026-10-28 反馈）。
    托管外壳的同一路径另见 `bootstrap/hosted_task_query.py`。
    """
    router = APIRouter()

    @router.get("/v1/current_active_tasks", response_model=None)
    async def _current_active_tasks(request: Request) -> "dict[str, object] | Response":
        values = request.query_params.getlist("agentId")
        if len(values) == 1 and is_blank_text(values[0]):  # 照 Java isBlank：不换行空格不算空白
            return JSONResponse({"error": "agentId must not be blank"}, status_code=400)
        if values:
            return Response(status_code=404)
        if active_task_query is None:
            return {"maxConcurrentTasks": -1, "currentActiveTasks": 0, "tasks": []}
        snapshot = await active_task_query.snapshot()
        return snapshot.to_dict()

    return router


async def _sse_frames(plan: _RequestPlan):
    """流式路径的帧序：逐块投影为 SSE，**失败也必须留下终态帧**。

    权威 `CL-0517d48438b1`「流式过程中失败：应通过可解析 SSE error 或 terminal 事件表达失败，
    并结束当前流」是**无条件**的，不是「处理器先产了错误块才算数」。存量 `dispatch.py` 的
    `run` 捕获执行异常后同样入队一个 `state=FAILED` 的 `TaskStatusUpdateEvent`，不管处理器
    有没有先发错误块。处理器裸抛时若让异常直接穿透生成器，流在异常处截断，按「收到
    success:false 才算失败」判定的集成方会把一次执行失败看成**连接意外中断**——两者的重试
    策略完全不同。沿革见台账 NAR-0158。
    """
    channel, orchestrator, ctx = plan.channel, plan.orchestrator, plan.ctx
    agent_id, conversation_id = plan.agent_id, plan.conversation_id
    waiting, recovery_id, binding = plan.waiting, plan.recovery_id, plan.binding

    start = time.monotonic()

    #: 心跳序号：**活在本次出流的局部作用域里**，流结束即消失。
    #:
    #: 存量在出流层兜底补齐（`dispatch.py` 的 `_serialize_event`），不补则宿主产
    #: `{"type":"heartbeat","data":{}}` 时对外少一个字段。
    #:
    #: **不照抄存量的计数器形态**：它是模块级字典且从不清理（按会话累加、无界增长），
    #: 那是本版「状态外置」明令禁止的形态。改为单次流内从 1 递增——一次流里连续即可，
    #: 存量跨请求累加出的起始值本就不是契约（重启后又从 1 开始，调用方无从依赖）。
    #: 沿革见台账 NAR-0159。
    heartbeat_seq = itertools.count(1)

    #: 本次出流是否已产过心跳终帧。**同样活在本次出流的局部作用域里**，流结束即消失。
    #:
    #: **不照抄存量的去重形态**：它是模块级 `set` 且从不清理
    #: （`.legacy-oracle/applications/a2a_service/orchestrator/heartbeat_runtime.py`
    #: 的 `_end_forwarded`，按 request_id 累加、无界增长），那是本版「状态外置」
    #: 明令禁止的形态。改为单次出流内去重——一次流里最多一帧终帧即可；
    #: 存量跨请求去重出来的「第二次请求不再发」是它无界状态的副产物，
    #: 与序号起始值一样重启即失效，调用方无从依赖。**有意偏离，须登记**。
    end_heartbeat_sent = False

    def _project(result) -> Optional[str]:
        envelope = channel.format_event(
            result,
            agent_id=agent_id,
            conversation_id=conversation_id,
            elapsed=time.monotonic() - start,
        )
        if envelope is None:  # 不出帧者跳过（完成=流结束，无独立完成帧）
            return None
        _stamp_heartbeat_seq(envelope, heartbeat_seq)
        # **先做 wire 规范化，不用 `default=str` 兜底**。真实 agent-core 输出会带
        # `datetime` 一类非 JSON 原生值（透传在 data 里），而 `default=str` 落到 wire 上的是
        # Python 的形态——`2026-08-10 12:00:00`，空格分隔、不是 ISO-8601 的 `T` 分隔，
        # Java 或 JS 客户端按时间戳解析会失败；任意对象更会渲染成含内存地址的
        # `<pkg.Cls object at 0x…>`。规范化件与标准协议入口共用同一份，
        # 两条入口对同一份输出因此给出同一种形态（`CL-637f381ea25c` 的语义归一）。
        # 非数与正负无穷照上游 Jackson 写成字符串（`rest_json_safe`，待修清单 N128）。
        return f"data: {json.dumps(rest_json_safe(envelope), ensure_ascii=False)}\n\n"

    #: 消费方是否已经走了（客户端断连或生成器被关闭）。收尾出帧看它。
    consumer_gone = False
    interrupted = False
    failed = False
    #: 本轮是否因取消帧而终止（详设 Feat-DFX-003b §4.2.5）。取消不是失败，
    #: 也不是完成：终态以外置 Task 为准，本处只决定「不再投影后续帧、不出等待帧」。
    cancelled = False
    # **每次请求一个实例**，随本轮结束回收——它不是跨请求状态。
    # 传的是绑定方法 `report.mark` 而不是写外层容器的闭包：后者形态上与
    # 「装配期建表、请求处理器往里写」无从分辨，而那个形态在多副本下是静默失守的。
    report = CooperativeCancelReport()
    waits = _TurnWaits()
    # 护栏审计身份：请求级登记，**在本函数自己的 try/finally 里**撤销——放在
    # `_drive` 里返回生成器的话，调用后不消费（或提前关闭）就不会执行撤销，
    # 同会话后续请求可能读到陈旧身份（§4.8.1）。
    identity_scope = _guardrail_scope_for(plan)
    try:
        async for result in _drive(orchestrator, ctx, recovery_id, report.mark):
            if waits.failed:
                # **错误帧之后到达的一概不投影**：上游 `JiuwenCoreAgentHandler.streamQuery` 遇错误帧
                # 发出错误、`onError` 后直接 `return`，不再读后续块（agent-runtime-java develop
                # 561bdcb8）。本处仍读完流、只不投影：处理器随后抛出的异常要由下面的
                # `except Exception` 接住，照存量补那一帧空失败帧（见该分支说明）。
                continue
            if result.type == QueryChunk.TYPE_CANCEL:
                # **取消压过尚未落盘的中断，输给已发出的终态**（详设 §2.3.5 边界条件）。
                #
                # 已收齐的中断**必须在这里丢**，不能只靠 `_TurnWaits.commit` 的
                # `report.cancelled` 守卫：那道守卫成立的前提是 `_relay` 在流里**再走一帧**
                # 才会把取消事实报进 `report`，而本分支紧跟着就 `break` 了——报告永远是假，
                # 守卫不触发，等待帧照样出，客户端会把一个已取消的交互当成待回答的提问。
                # 沿革见台账 NAR-0161。
                waits.fail()
                interrupted = False
                cancelled = True
                # 与 `/cancel` 端点同一组动作（同一份 `_perform_cancel`）：取消帧由执行方发出，
                # 处置却必须与客户端点取消完全同构，否则两条取消路径的落态会分叉。
                await _perform_cancel(orchestrator, binding, conversation_id, waiting)
                # 取消帧本身不投影：流在已发出的帧之后结束，状态以外置 Task 为准。
                # 原因只进日志（详设 §4.2.3）：一条信息级、含会话标识与原因、不截断。
                _logger.info(CANCEL_REASON_LOG, conversation_id, result.cancel_reason)
                # 失败终态已发出时（`failed`）不再重判——取消输给已发出的终态，记警告不抛。
                if failed:
                    _logger.warning(
                        "取消帧到达时失败终态已发出，本轮按失败结算：会话=%s", conversation_id
                    )
                break
            if result.type == QueryChunk.TYPE_INTERRUPT:
                # 登记等待态：下条同会话消息即续接（FEAT-008）。**先收齐、不逐帧出**：
                # 一轮的中断合成一个等待点，流结束时一次登记、一次出帧（`_TurnWaits`）；
                # 逐帧登记会让 Task 上只剩最后一个提示。错误帧之后到达的中断不再收。
                # 沿革见台账 NAR-0162。
                if waits.collect(result):
                    interrupted = True
                continue
            if result.type == QueryChunk.TYPE_ERROR:
                failed = True
                # **出现错误帧即丢弃收齐的中断**，不出等待帧，本轮按失败结算——照上游，
                # 理由见 `_TurnWaits.fail`。
                waits.fail()
                interrupted = False
            # **心跳终帧排在失败帧之前**：存量在 `except` 里先 `notify_heartbeat(end)`、
            # 后落业务态（`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
            # remote_agent_handler.py` 的 `_call_versatile_adapter`），顺序是对外形态的一部分。
            if not end_heartbeat_sent:
                heartbeat = versatile_end_heartbeat(result, conversation_id=conversation_id)
                if heartbeat is not None:
                    end_heartbeat_sent = True
                    heartbeat_frame = _project(heartbeat)
                    if heartbeat_frame is not None:
                        yield heartbeat_frame
            frame = _project(result)
            if frame is not None:
                yield frame
        if cancelled:
            _logger.info("本轮因取消帧终止，终态以外置 Task 为准：会话=%s", conversation_id)
        wait_frame = await waits.flush(plan, report, _project)
        if wait_frame is not None:
            yield wait_frame
    except TaskStoreUnavailable:
        # **存储故障不当成执行失败**：它与「智能体跑失败了」是两回事——
        # 前者意味着状态没落下去、续接语义已被破坏，后者是一次正常的失败结果。
        # 吞成同一种失败帧之后，客户端看到的两者一模一样，而下一轮的路由已经错了。
        #
        # **必须先在流上留下失败帧再中断**。响应头早已发出，直接抛只能让流戛然而止，
        # 而「流正常结束、内容为空」在 wire 上与它**逐字节相同**（200 +
        # `text/event-stream` + 空体）——客户端分不出「跑完了没结果」与「状态没落下去」。
        #
        # **痕迹只能落在既有的失败帧上**（`success: false`），不新增字段：
        # `error_code` 是冻结的对外形态，只对 `planning_execution_process` 事件追加
        # 且恒空串（`projection.py` 对齐 `frozen_facts.EVENTS_WITH_ERROR_CODE`）。
        # 为存储故障加一个新码位就是对外形态的偏离，而对外兼容是首要原则。
        #
        # 存量在同一处也发失败帧——它的状态写入抛出后被 `run()` 捕获、入队失败状态事件
        # （存量 `dispatch.py` 的 `run`），故这一帧的形态与存量一致；诊断细节进日志。
        # 沿革见台账 NAR-0163。
        _logger.exception("存储故障中断出流：会话=%s", conversation_id)
        frame = _project(QueryChunk.of_error(""))
        if frame is not None:
            yield frame
        raise
    except (asyncio.CancelledError, GeneratorExit):
        # **消费方已经走了**：这个标志决定收尾时还出不出帧，见 `finally` 里的用法。
        # 不置它的话，收尾出帧会在 `GeneratorExit` 展开期间触发
        # `RuntimeError: async generator ignored GeneratorExit`——真正的故障被那条
        # 运行时错误盖住，取消也停在这里传不下去。
        consumer_gone = True
        # **客户端断连不是「正常完成」**。
        #
        # 客户端中途断开时，事件循环向本生成器注入 `CancelledError`；生成器被 `aclose()` 时
        # 注入 `GeneratorExit`。两者都继承自 `BaseException`，下面那层 `except Exception` 拦不住；
        # 不在这里置失败，`finally` 会按 `interrupted` 与 `failed` 皆假把这一轮结算成
        # `COMPLETED`（`task_binding.settle_turn` 的状态表）：在途执行落盘为完成，该轮本应留下的
        # 续接锚点随之失效，下一轮客户端的回答被当成新问题重新执行，两轮都返回 200 且无任何信号。
        #
        # 权威 `CL-b3c9244434a8`：「流式连接结束条件**必须**与标准 Task 终态或中断语义一致；
        # 异常结束**应尽量**返回可解析错误事件，**不应**无语义地裸断连接。」本处依据前半的 MUST；
        # 后半两句是 SHOULD 档，引用时不得自行提升强度。断连属异常结束，落 `COMPLETED` 违反的是
        # MUST 那一半：完成态既非该轮的真实 Task 终态，也不是任何中断语义。同文的
        # `CL-20f5a223a8e7`「不得把失败包装为 completed」、`CL-469ca664c069`「若 Agent 仍在执行、
        # 中断或超时，响应不得声明任务已成功完成」同向。
        #
        # **按失败结算而不是按中断**：中断态意味着「等客户端再来一句」，
        # 会在 Task 上留下等待点；而断连时客户端已经走了，留等待点等不到人，
        # 只会让该会话卡在 `INPUT_REQUIRED` 直到过期。失败态可被下一轮正常覆盖。
        #
        # **对外兼容比对（根设计 §1.1）**：存量断连时一个状态都不写（存量 `dispatch.py` 的
        # `finally` 只做 `run_task.cancel()`、埋点、trace），下一轮同会话请求经 `_is_terminal_state`
        # 判定，`WORKING` 非终态即复用这个 Task；我方落失败态后下一轮会新建一个。该差异在本入口的
        # wire 上不可观测（响应信封只有 `success`/`answer`/`conversation_id`/`agent_id`，不含
        # task_id），且落 `COMPLETED` 违反权威 MUST——两侧要求不可同时承载，按 §1.1 判定取遵从
        # 权威，偏离登记在 `internal/ledger/ISSUE-LEDGER.md`。
        #
        # **上游 Java 也不写**：`CustomRestSseTransport.downstreamClosed` 的断连钩子只置标志与
        # 取消订阅。本处是我方超出上游的自定行为，不是对齐上游。
        #
        # **不补失败帧**：连接已断，写入无处可去；此处只置标志让 `finally` 落对状态。
        # 也**不吞异常**——取消必须继续传播，否则事件循环无从完成取消。
        #
        # **此处不自己调 `settle_turn`**：`finally` 无条件执行，会用这里置的 `failed=True`
        # 结算一次；这里再调就把同一个 Task 推两回。沿革见台账 NAR-0164。
        failed = True
        _logger.info("客户端断连，本轮按未完成结算：会话=%s", conversation_id)
        raise
    except Exception:  # noqa: BLE001  失败要留终态帧，不能让流哑掉
        _logger.exception("流式执行链路失败，补失败终态帧后结束流")
        if True:  # noqa: SIM103,MUT  留住这一层，下面整段说明的是「为什么无条件」
            # **无条件补帧，不看处理器有没有自己产过错误块**——照存量。
            #
            # 存量在 `run()` 里捕获异常后无条件入队一个失败状态事件（存量 `dispatch.py` 的
            # `run`），不管执行器是否已经自己发过失败事件；处理器先发错误块再抛时，存量对外是
            # 两个失败帧（处理器那个带诊断文案，加入口补的空帧）。权威 `CL-0517d48438b1`「应通过
            # 可解析 SSE error 或 terminal 事件表达失败，并结束当前流」没有禁止发两帧；按根设计
            # §1.1 的第三项判定，两侧要求可同时承载 → 不构成冲突 → 取兼容存量，且不入冲突台账。
            #
            # **兜底帧不带异常原文**——照存量：它入队的失败状态事件不带 message，投影出的帧
            # `content` 与 `error` 均为空串。`str(exc)` 的来源不受控，第三方库异常常带主机、端口、
            # 连接串；与 A2A 侧 `INTERNAL_ERROR_MESSAGE`（`adapters/inbound/a2a/executor.py`）
            # 同一条纪律，原文只进日志——诊断信息已由上一行 `_logger.exception` 完整留下。
            #
            # **已收齐的中断丢弃、不出等待帧**，理由同错误帧那一支（`_TurnWaits.fail`）。
            # 沿革见台账 NAR-0165。
            waits.fail()
            interrupted = False
            failed = True
            frame = _project(QueryChunk.of_error(""))
            if frame is not None:
                yield frame
    finally:
        # 请求结束（正常收束、异常、客户端断连、生成器被关闭）都撤销身份登记。
        if identity_scope is not None:
            identity_scope.close()
        # **协作式取消不落任何终态**（用户裁定）。
        #
        # 关停排水超时（`bootstrap/lifespan.py` 的 `cancel_all`）与按会话取消都是
        # 置一个布尔标志，编排层 `application/serve.py` 见到它即 `break`——
        # 生成器**正常退出**，两个失败标志皆假；不先判它，被掐断的在途轮次会落成完成态，
        # 与客户端断连落 `COMPLETED` 是同一个失败模式，只是触发源在服务端这一侧。
        #
        # 我方依据两处：`bootstrap/lifespan.py` 排水超时日志写「不写 Task 终态、不下发帧」；
        # `L2-overview.md` §8.3 写「不承诺把在途 Task 写成 FAILED」。
        #
        # **依据是权威文档，不是上游代码**。权威 L1 物理视图的关停排水一节把关停后的在途 Task
        # 定性为「未完成」，只承诺 Redis-backed TaskStore 保留已写入的 Task 快照，不要求补终态，
        # 也不提供跨进程执行迁移、事件队列恢复或平台级排水协调。上游代码在此处相反（其取消的
        # 常规路径最终落完成态）；按权威分层，设计文档无挑战义务、代码有挑战义务，冲突时以文档
        # 为准——**本处是有依据的偏离上游代码，已入冲突台账**。
        #
        # **不落状态优于落一个错的**：Task 停在执行中直到过期回收，
        # 这条路径已作为「执行中 Task 的静默消失」四条路径之一登记在数据架构视图。
        #
        # **它压过断连的失败结算**：两者同时发生时（客户端在关停排水期间断开）以关停语义为准，
        # 见 `L2-resilience-and-fault-injection.md` §2.5 最后一行。故本判断放在最前，先于下面
        # 两条分支。
        #
        # **还没落下的等待点在结算之前落下**：客户端断连时流可能在收齐之后、出帧之前被掐断，
        # 等待点仍须落进存储。
        #
        # **这里的两次存储写入都要经 `_write_through_disconnect`**：写的虽是存储，但断连时
        # 本生成器所在的任务处在一个已取消的作用域里，不屏蔽的话第一次真实挂起就被取消，
        # 等待点与终态都落不下去（理由见该函数）。沿革见台账 NAR-0166。
        if waits.chunks:
            try:
                await _write_through_disconnect(waits.commit(plan, report))
            except TaskStoreUnavailable:
                _logger.exception("等待点落盘失败，流上补失败帧后抛出：会话=%s", conversation_id)
                if not consumer_gone:
                    frame = _project(QueryChunk.of_error(""))
                    if frame is not None:
                        yield frame
                raise
        if not report.settles_normally:
            _logger.info(
                "本轮被协作式取消，不写终态（Task 停在执行中）：会话=%s", conversation_id
            )
        # **退化路径的等待态按本轮结果结算**：失败不清，客户端可再试一次。
        elif binding is None:
            _settle_waiting(
                waiting, conversation_id, interrupted=interrupted, failed=failed
            )
        else:
            # 接了任务存储时落标准 Task 的终态（`_settle_waiting` 不管这一支，状态由标准 Task
            # 承载）。
            #
            # **落盘失败上抛，与本入口其余三处存储调用一致。** 存量没有这一步——它的终态由协议库
            # 在事件入队时写——没有可照抄的兜底形态，故按 `resilient.py` 的红线「状态推进写入时
            # 不可用 | 写失败**上抛**——调用方不推进状态」走。代价是这一次的答案随 500 一起丢掉；
            # 那比「答案照给、状态悄悄没落」安全：后者会让下一轮按错误的状态路由，用户的回答被
            # 当成新问题执行，两轮都返回 200 且无任何信号。
            #
            # **落盘失败同样先在流上留痕再抛**——与出帧路径那一处同源（见上方
            # `except TaskStoreUnavailable`）：直接抛的话流戛然而止、一帧未留，在 wire 上与
            # 「正常完成、内容为空」逐字节相同。沿革见台账 NAR-0167。
            try:
                await _write_through_disconnect(binding.settle_turn(
                    conversation_id, interrupted=interrupted, failed=failed
                ))
            except TaskStoreUnavailable:
                _logger.exception("终态落盘失败，流上补失败帧后抛出：会话=%s", conversation_id)
                # **消费方走了就不出帧**：那一帧没有去处，代价却是压住取消——
                # 在 `GeneratorExit` 展开期间 yield，Python 抛
                # `RuntimeError: async generator ignored GeneratorExit`，
                # 调用方拿到的不是「存储不可用」而是一条与业务无关的运行时错误，
                # 排障会从它出发走向错误的方向（最小例子见 `tools/finally_yield_guard.py`
                # 的文档串）。故障本身照常上抛，不受影响。沿革见台账 NAR-0168。
                if not consumer_gone:
                    frame = _project(QueryChunk.of_error(""))
                    if frame is not None:
                        yield frame
                raise


_T = TypeVar("_T")


async def _write_through_disconnect(call: Awaitable[_T]) -> _T:
    """流式收尾的一次存储写入，**不受客户端断连带来的取消打断**；返回写入的结果，异常照常上抛。

    uvicorn 声明 ASGI `spec_version` 2.3，starlette 的 `StreamingResponse` 对 2.4 以下走 anyio
    任务组：一边出流、一边监听断开，断开即取消整个任务组的作用域。作用域处在已取消状态期间，
    anyio 在本任务**每一次挂起**时都重新投递取消——生成器的 `except (CancelledError,
    GeneratorExit)` 放行了第一次，`finally` 里的写入在第一次真实挂起（一次真实的 Redis 往返）
    时又被取消。于是等待点与终态都落不下去（任务停在 `WORKING`，下一条消息被当成新问题执行），
    `TaskStoreUnavailable` 之外的这次取消也不留任何日志。从不挂起的存储（进程内存储、fakeredis）
    暴露不出这一点。

    用 anyio 的屏蔽作用域而不是 `asyncio.shield`：`asyncio.shield` 只让内层协程另起任务继续跑，
    外层的 `await` 照样立即抛取消，下一步的结算不再执行，写入变成一个无人等待的任务，其
    `TaskStoreUnavailable` 无人接住。anyio 的屏蔽作用域让取消在作用域内不投递，写入按原顺序
    在本任务里跑完、异常原样上抛，出作用域后取消照常恢复投递，断连的取消继续向上传播。
    starlette 本身即以 anyio 实现上述任务组，本包据此单独声明该依赖（`pyproject.toml`）。

    **作用域内不得出帧**：anyio 作用域不能跨越生成器的 `yield`。故只把写入本身放进来，
    写入失败后的失败帧仍由调用方在作用域之外、按 `consumer_gone` 决定是否出。

    写入本身的耗时不受此处限制，由存储客户端自身的超时约束；本处只去掉断连这一个取消来源。
    沿革见台账 NAR-0169。
    """
    # 结果在作用域之外返回：`CancelScope.__exit__` 声明为可能吞掉异常，写在作用域里的
    # `return` 在类型检查看来有一条不返回的路径。
    with anyio.CancelScope(shield=True):
        result = await call
    return result


class _TurnWaits:
    """一轮收齐的中断：合成**一个**等待点，一次登记、一次出帧（FEAT-008，FEAT-022 语义归一）。

    逐帧登记、逐帧出帧时，一轮两个中断会按单帧形态各写一次 Task 的状态消息，后写的覆盖先写的：
    同步信封只剩最后一个提示，续接被绑到最后一个锚点，客户端对第一个提示的回答交错了等待点。

    上游自定义 REST 桥不自持这一步：请求经 `CustomRestA2ABridge.executeBlocking`／
    `executeStream` 交给标准执行器，执行器每轮只发一个等待事件
    （`JiuwenCoreAgentHandler.streamQuery` 收齐、`normalizeInterrupts` 合成），宿主适配器
    投影的就是它。本侧与 A2A 执行器共用同一个合成件（`chunk_mapper.wait_status_event`）：
    写进 Task 的与对外投影的是同一个等待点。

    何时落下：

    - 流结束时（同步路径为收集完之后）
    - 断连时，结算之前补落（只写存储、不出帧）
    - 本轮出现错误帧或执行异常时**不落**：收齐的中断丢弃，见 `fail`

    写进 Task 的与对外投影的取自同一个等待点（`chunk_mapper.wait_chunk_of`，规则见其说明）：
    只有一个中断时，带框架交互项的一般中断（审批轨挂起的服务端工具等）写整份交互项、正文取其
    说明文字，端侧工具中断写进 Task 的正文是说明文字（对外投影的正文仍是投影 JSON），均已登记
    在升级指南。帧的时刻在上述落下点——同一轮里中断之后若还有内容帧，内容帧排到等待帧之前
    （A2A 执行器与上游同样如此）。

    **等待点落盘失败必须上抛**：吞掉的话该轮中断的等待点没落下去，下一轮用户补充的那句回答
    被判为全新问题走 `stream_query`——两轮都返回 200 且无任何信号。编排层在每一帧让出之前把
    取消事实反映进报告（`application/serve.py` 的 `stream_query`），故落下时读到的是本轮的
    真实取消状态。沿革见台账 NAR-0170。
    """

    __slots__ = ("chunks", "failed")

    def __init__(self) -> None:
        self.chunks: list[QueryChunk] = []
        self.failed = False

    def collect(self, chunk: QueryChunk) -> bool:
        """收下一个中断帧；本轮已失败时不收，返回是否收下。"""
        if self.failed:
            return False
        self.chunks.append(chunk)
        return True

    def fail(self) -> None:
        """本轮出现错误帧或执行异常：丢弃已收齐的中断，此后到达的中断也不再收。

        照上游：`JiuwenCoreAgentHandler.streamQuery` 遇错误帧先发出错误、`observer.onError`
        后直接 `return`，收齐的中断不再经 `normalizeInterrupts` 发出；执行异常那一支同样只发
        错误。`A2AAgentExecutor` 随后落 `FAILED`，而自定义 REST 桥
        `CustomRestA2ABridge.executeBlocking`／`executeStream` 走同一个执行器，故本入口也落
        失败：Task 为 `FAILED`，同步信封 `success` 为假，流式不出等待帧、只出失败帧。本仓标准
        协议入口执行器同样处置（本轮进入终态时收齐的中断不再投影为等待点）。先落等待点再出
        失败帧会让 Task 停在要求输入态、下一条消息被当成续接，与标准协议入口分叉。
        沿革见台账 NAR-0171。
        """
        self.failed = True
        self.chunks.clear()

    async def commit(self, plan: "_RequestPlan", report: CooperativeCancelReport) -> Optional[QueryChunk]:
        """把已收齐的中断合成一个等待点落下；没有待落的返回空，否则返回对外投影用的那一帧。

        先取走再写：写入失败上抛后不在收尾处重试第二次。

        **本轮已被取消时整个等待点都不要**：不登记、不写 Task，也不返回投影用的那一帧——
        照上游 `JiuwenCoreAgentHandler.streamQuery` 的
        `if (!observer.isCancelled() && !interrupts.isEmpty())`，取消时收齐的中断根本不发出，
        宿主投影不到它。登记必须挡：取消端点先清了等待态，写回会让下一条消息续接已取消的交互；
        投影也必须挡：流式出等待帧、同步信封写「等待输入」并带提示，而 Task 已是取消态，
        客户端回答了也不会被续接。调用方据返回空把本轮按未中断结算。沿革见台账 NAR-0172。
        """
        if not self.chunks:
            return None
        chunks, self.chunks = self.chunks, []
        if report.cancelled:
            return None
        wait = wait_chunk_of(chunks)
        if plan.binding is not None:
            await plan.binding.remember_interrupts(
                plan.conversation_id, chunks, turn_cancelled=report.cancelled
            )
        else:
            # 退化路径（未接任务存储）：登记的锚点与写进 Task 时续接读回的同一个——
            # 批量等待点为空串，续接不绑到任何一个交互上（与 A2A 执行器一致）。
            plan.waiting[plan.conversation_id] = wait.interaction_id
        return wait

    async def flush(
        self, plan: "_RequestPlan", report: CooperativeCancelReport, project: Any
    ) -> Optional[str]:
        """落下并投影出那一帧（流式路径用）；没有待落的或投影不出帧时返回空。"""
        wait = await self.commit(plan, report)
        return project(wait) if wait is not None else None


async def _perform_cancel(orchestrator: Any, binding: Any, conversation_id: str, waiting: Any) -> None:
    """取消的四步动作，`/cancel` 端点与取消帧分派**共用同一份**（详设 Feat-DFX-003b §4.2.5）。

    两个入口必须同构：取消帧若只做其中一部分，客户端取消与执行方取消的落态就会分叉，
    而分叉的表现是「一端落取消态、另一端静默完成」，从 wire 上看不出是同一件事。

    次序不可调换：

    1. **置位在最前，且同步**：`mark_cancelled` 之后那两步带 `await`，在让出点上在途轮次
       可能收到中断帧，它据取消标志判断「本轮是否已被取消」——标志未置位就判错，
       中断锚点照落，取消之后会话仍显示要求输入态。
    2. **先落终态、再通知处理器**：反过来写，`cancel_active` 的让出点上在途轮次正常退出、
       其 `finally` 按「主动取消照常结算」落 `COMPLETED`；端点随后才推终态，而那一步经
       终态寻址过滤发现 Task 已终态，什么都不写——客户端调了取消却看到「已完成」，且随调度
       时序而变。
    3. **最后清等待态**：早清的话，`commit` 阶段可能把已收齐的中断重新登记回去。

    未注入任务存储的退化形态（`binding is None`）只做置位与通知：没有 Task 可迁、
    也没有待决清单（详设 §4.2.5 第三条，T97 钉住）。沿革见台账 NAR-0173。
    """
    orchestrator.mark_cancelled(conversation_id)
    if binding is not None:
        # 推 Task 终态 + 解除寻址：标准取消语义须被复用（`CL-9aaf216e24fc`、`:208`）。
        await binding.cancel(conversation_id)
    # 通知处理器去停底层执行；对已置位的流重复置位是幂等的。
    await orchestrator.cancel_active(conversation_id)
    # 取消即清等待态，避免下条消息被误判为续接
    waiting.pop(conversation_id, None)


def _settle_waiting(waiting, conversation_id: str, *, interrupted: bool, failed: bool) -> None:
    """按本轮执行结果决定等待态的去留。**只作用于退化路径**（未注入任务存储时）。

    | 本轮结果 | 处置 | 理由 |
    |---|---|---|
    | 产生新中断 | 保留（写回时已覆盖为新锚点） | 下一条消息续接的是新等待点 |
    | 失败 | **保留原锚点** | 失败没有推进那个等待点，客户端该能再试 |
    | 正常完成 | 清 | 等待点已被这一轮推进完，留着会让下条消息被误判为续接 |

    接了任务存储时不走这里——那条路的状态由标准 Task 承载，本函数不该插手。
    """
    if interrupted or failed:
        return
    waiting.pop(conversation_id, None)


async def _aggregate(plan: _RequestPlan) -> Any:
    """阻塞路径的聚合：drain 执行流，投影为存量对外形态。

    **失败也要产出信封，不能让异常穿到框架**。执行链路的失败**由异常驱动**——SPI 契约要求
    处理器先产出错误块、再让异常传播（权威对失败终态的强制项）。列表推导式的 drain 在异常时
    连同已经收到的块一起丢弃，异常穿到框架变成 500 与一句 `Internal Server Error`；而存量
    捕获异常后照常返回 200 与聚合信封，集成方按 200 加信封写的解析逻辑会崩在状态码判断上。
    故逐块收集，异常时保留**已经收到的块**再走投影：错误块里的码与文案是调用方唯一能拿到的
    诊断信息，丢掉它等于让失败变成哑的。500 与 `Internal Server Error` 不是存量的形态，
    也不在任何裁定的保护范围内。

    **`success` 位**：失败态为假（用户裁定的有意偏离，登记在册），取消与执行中态与存量同为真。
    信封的形态由通道投影，见 `sync_envelope.py`。沿革见台账 NAR-0174。
    """
    channel, orchestrator, ctx = plan.channel, plan.orchestrator, plan.ctx
    agent_id, conversation_id = plan.agent_id, plan.conversation_id
    waiting, recovery_id, binding = plan.waiting, plan.recovery_id, plan.binding

    answer = ""
    failed = False
    error_text = ""
    error_chunk_message = ""
    # **与流式入口共用 `_drive`**，不各自拼装续接与新轮两条分支：协作式取消的出参要在每个
    # 消费点都接上（详设的「一个终态都不落」不限路径），合流到一个驱动件之后，新增消费点
    # 默认就带上它。沿革见台账 NAR-0175。
    report = CooperativeCancelReport()
    # 阻塞入口同样在请求级登记身份，读完即撤销（§4.8.1）。
    identity_scope = _guardrail_scope_for(plan)
    stream = _drive(orchestrator, ctx, recovery_id, report.mark)
    results = []
    try:
        async for r in stream:
            results.append(r)
    except Exception as exc:  # noqa: BLE001  失败要产出信封，不能穿到框架变成 500
        _logger.exception("执行链路失败，按存量形态产出聚合信封")
        failed = True
        error_text = str(exc)
    finally:
        # 流已读完（或读失败），请求级身份登记在此撤销（§4.8.1）。
        if identity_scope is not None:
            identity_scope.close()

    # **答案的取值来源与优先级逐字对齐存量**（存量 `dispatch.py` 的
    # `_extract_answer_from_events`，末行 `return final_answer_chunk or final_answer_end or
    # completed_answer`）。存量以 `final_answer_chunk` / `final_answer_end` 为**首选**来源：
    # 流式增量发 `final_answer_chunk`、终态 `completed` 不带内容是存量最典型的事件形态，
    # 只认 `completed` 会让阻塞式接口恒返回空答案，而阻塞式响应体的 `answer` 就是全部业务载荷。
    #
    # 三个来源各自记，最后按存量的优先级取——**不能就地覆盖**：
    # 后到的 `completed` 会把先到的 `final_answer_chunk` 冲掉，而存量的优先级恰好相反。
    # 沿革见台账 NAR-0176。
    interrupted = False
    interrupt_message = ""
    from_chunk = from_end = from_completed = ""
    waits = _TurnWaits()
    for result in results:
        if waits.failed:
            # 错误帧之后到达的一概不计（照上游遇错误帧即停止读取，理由同流式路径 `_sse_frames`）。
            break
        if result.type == QueryChunk.TYPE_CANCEL:
            # 与流式路径同一处置（详设 §4.2.5）：丢弃收齐的中断（理由见 `_sse_frames`
            # 同处的说明——`commit` 的 `report.cancelled` 守卫在这里不触发）、
            # 执行与 `/cancel` 端点同一组动作，然后停止消费——取消帧本身不投影。
            waits.fail()
            interrupted = False
            await _perform_cancel(orchestrator, binding, conversation_id, waiting)
            # 原因只进日志（详设 §4.2.3）：阻塞路径与流式路径同一句措辞，来自同一常量。
            _logger.info(CANCEL_REASON_LOG, conversation_id, result.cancel_reason)
            if failed:
                _logger.warning(
                    "取消帧到达时失败终态已发出，本轮按失败结算：会话=%s", conversation_id
                )
            break
        if result.type == QueryChunk.TYPE_INTERRUPT:
            # 一轮的中断收齐后合成一个等待点，一次登记（与流式路径同一件 `_TurnWaits`）。
            # 错误帧之后到达的中断不再收。
            if waits.collect(result):
                interrupted = True
        elif result.type == QueryChunk.TYPE_ERROR:
            failed = True
            # 出现错误帧即丢弃收齐的中断，本轮按失败结算（照上游，见 `_TurnWaits.fail`）。
            waits.fail()
            interrupted = False
            # **错误帧的诊断文案在 `message` 里，不在 `content` 里**：`QueryChunk.of_error`
            # 只写 `message` 与 `code` 两键，而 `content` 读的是 `data["content"]`——对错误帧
            # 恒空串，取它的话错误块自带的文案永远落不进来。沿革见台账 NAR-0177。
            error_text = result.message or error_text
            error_chunk_message = result.message or error_chunk_message
        elif result.is_completion:
            # 完成信号（宿主的 `completed` 事件、远端 COMPLETED 状态正文）——存量取的是
            # 它状态消息里的文本，优先级最低。**按事件名判，不按旧标记**（Feat-Func-002b §4.4）：
            # 终答块（`final_answer_chunk`）走下面那一支，按名字进 `from_chunk`，优先级最高。
            from_completed = result.content or from_completed
        elif result.type == QueryChunk.TYPE_CHUNK:
            event_type = str(result.data.get("event_type") or "")
            content = result.content
            if not content:
                continue
            if event_type == _FINAL_ANSWER_CHUNK:
                from_chunk = content
            elif event_type == _FINAL_ANSWER_END:
                from_end = content
    answer = from_chunk or from_end or from_completed
    if failed:
        # 执行异常（没有错误帧、处理器直接抛出）同样丢弃收齐的中断，与流式兜底失败帧那一支一致。
        waits.fail()
        interrupted = False
    # 等待点落盘失败上抛，理由见流式路径 `_TurnWaits` 的说明。中断正文交通道投影
    # （Feat-Func-022b §4.7 的 `SyncOutcome.interrupt_message`），取合成后的那一个等待点的正文：
    # 只有一个中断时即它的提示，多个时即批量信封的正文。
    wait = await waits.commit(plan, report)
    # **只认 `report.cancelled`，不写 `cancelled or ...`**：本分支先把 `interrupted` 置假、
    # 又清空了收齐的中断，`cancelled` 在这里不承担任何判据——加上它就是第二个等价条件，
    # 留着只会让后来人以为两者缺一不可。沿革见台账 NAR-0178。
    if report.cancelled:
        # 取消时收齐的中断已被丢弃（`_TurnWaits.commit`），本轮不按中断结算：信封状态回读
        # 外置 Task（取消态），不写「等待输入」、不带提示。
        interrupted = False
    interrupt_payload = None
    if wait is not None:
        interrupt_message = wait.content
        # 交互载荷一并交给宿主（待修清单 N116）：批量等待点的各提示只在它的 `items` 里。
        interrupt_payload = wait.interaction
    if failed:
        # **异常原文只进日志，不上 wire**；上 wire 的是错误块自带的文案或固定文案（见下）。
        #
        # 存量失败时 `answer` **恒空串**：它的 answer 只能来自那三个事件来源（存量
        # `dispatch.py` 的 `generate`），而执行异常在同文件 `run` 里被捕获、转成
        # `state=FAILED` 状态事件入队，**该事件不喂 answer**。把 `str(exc)` 当 answer 返回
        # 既是对外兼容的逐字节偏离，也会把内部实现细节送上 wire；与 A2A 侧
        # `INTERNAL_ERROR_MESSAGE`（`agent_runtime/adapters/inbound/a2a/executor.py`）同一条
        # 纪律。沿革见台账 NAR-0179。
        _logger.warning("执行失败，按存量形态返回空答案（诊断只进日志）：%s", error_text)

    # `success` 位由通道投影：失败态为假（用户裁定），其余与存量同为真。
    # `answer` 的取值按存量三来源规则，失败时也不清空。
    # **退化路径的等待态按本轮结果结算**（理由见 `_settle_waiting`）。
    #
    # **协作式取消时不动等待态**：与下面接了任务存储那一支同一条规则，守护覆盖两支。
    # 清掉等待态会让下一轮把用户对智能体那句提问的回答当成新问题重新执行。
    # 沿革见台账 NAR-0180。
    settled = None
    if not report.settles_normally:
        _logger.info(
            "本轮被协作式取消，等待态不动（Task 停在执行中）：会话=%s", conversation_id
        )
    elif binding is None:
        _settle_waiting(
            waiting, conversation_id, interrupted=interrupted, failed=failed
        )
    else:
        # 接了任务存储时落标准 Task 的终态——与流式路径同一条规则，落盘失败上抛。
        #
        # **这里不再判取消**：上面第一支已经把「不正常结算」的轮次全接走了，
        # 进到本支时 `settles_normally` 恒真，再判一次是死代码。沿革见台账 NAR-0181。
        settled = await binding.settle_turn(
            conversation_id, interrupted=interrupted, failed=failed
        )
    # **同步信封的投影点交通道**（Feat-Func-022b §4.7，用户裁定）——与上游
    # `CustomRestProtocolAdapter.fromA2ATask` 同构：路由层只把这一轮的结果与状态交出去，
    # 信封长什么样由宿主装配的通道对象决定；通道必须实现投影点，返回空即投影失败。
    #
    # **状态取结算回读值**：接了任务存储时是 `settle_turn` 回读的外置 Task 状态；未接存储或
    # 存储里没有这个 Task 时，用与结算同一份规则 `turn_outcome_state` 兜底——不由接入层
    # 另推一份，否则会分叉（取消途中投完成态、同轮先中断后失败投失败态）。沿革见台账 NAR-0182。
    state = settled or turn_outcome_state(report, interrupted=interrupted, failed=failed)
    # **失败上 wire 的文案只取错误块自带的**（适配件产出，与流式失败帧的 `error` 位同源）；
    # 没有错误块、只有异常时给固定文案——异常原文含内部实现细节，只进日志
    # （与 A2A 侧 `INTERNAL_ERROR_MESSAGE` 同一条纪律）。
    wire_error = (error_chunk_message or INTERNAL_ERROR_MESSAGE) if failed else ""
    return _project_sync_response(channel, SyncOutcome(
        answer=answer, state=state,
        interrupt_message=interrupt_message, error_message=wire_error,
        conversation_id=conversation_id, task_id=ctx.task_id or "", agent_id=agent_id,
        interrupt=interrupt_payload,
    ))


def _project_sync_response(channel: Any, outcome: SyncOutcome) -> Any:
    """交通道投影（`RestChannel.format_response`，必须实现）；返回空即投影失败。

    与上游 `CustomRestA2ABridge.projectTask` 同法：宿主投影返回空按 `adapter_execution_failed`
    以 500 报出，不发 `null`、不静默回落——回落会把「宿主写错了」藏成「另一种信封」。
    `channel` 为空只出现在判据直接调用本函数时，此时给基础形态。
    """
    if channel is None:
        return legacy_sync_envelope(outcome)
    projected = channel.format_response(outcome)
    if projected is None:
        _logger.error("通道的同步投影返回空：channel=%s", getattr(channel, "name", type(channel).__name__))
        return JSONResponse(
            status_code=500,
            content=channel.format_error("format_response returned no envelope", stage="response_projection"),
        )
    return projected


#: 本版固定的那一条路由，形态取自存量注册器的默认路由
#: （`{项目}/agents/{智能体}/conversations/{会话}`）。
_ROUTE_SEGMENTS = ("agents", "conversations")


def _match_channel_path(channel_path: str) -> Optional[tuple[str, str, str]]:
    """按存量默认路由的形态匹配通配路径；不匹配返回 None。

    **返回类型写死三元组**：调用处按 `handle(*matched, request)` 解包，
    不注明元数时静态检查只知道「是个元组」，随即报参数过多——那是误报，
    但它与真实的签名漂移长得一模一样，留着会让人学会忽略这一族报错。

    存量的匹配交给通道注册器按注册的路由模板做；本版不交付可配置路由，
    直接匹配那一条模板。**匹配失败要返回存量的信封而非框架默认 404**。
    """
    parts = [p for p in channel_path.strip("/").split("/") if p]
    if len(parts) != 5:
        return None
    project_id, kw_agents, agent_id, kw_convs, conversation_id = parts
    if (kw_agents, kw_convs) != _ROUTE_SEGMENTS:
        return None
    return project_id, agent_id, conversation_id


def _stamp_heartbeat_seq(envelope: dict, counter) -> None:  # noqa: ANN001
    """给心跳帧的内层载荷补一个递增序号（存量对外形态）。

    **只补心跳、只在缺失时补**：宿主自己注入了 `seq` 就不覆盖——
    存量同法（「若上游未注入」才兜底）。
    """
    inner = envelope.get("custom_rsp_data")
    if not isinstance(inner, dict) or inner.get("event") != "heartbeat":
        return
    data = inner.get("data")
    if not isinstance(data, dict):
        data = {}
        inner["data"] = data
    if not isinstance(data.get("seq"), int):
        data["seq"] = next(counter)
