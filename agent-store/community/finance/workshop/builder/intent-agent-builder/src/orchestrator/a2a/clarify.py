"""反问转达与答轮路由（FEAT-003 / T002，VER-002）。

语义（L1 §3.4 + US-002）：专业 Agent 返回 INPUT_REQUIRED/结构化反问时——

1. 问题经 FEAT-002 ``request_user_input`` 正式入口转达为待用户回答的问题
   （临界区 + 清理代际复检 + 超阈值压缩 + 统一纪律入口，与结束/取消同等级
   链路）；专业 Agent 之间不直接编排，反问一律经 Orchestrator 转达用户；
2. 路由表（待答问题 → 下游 Agent + 原 A2A ``taskId`` + ``contextId``）作为
   Session State 的兼容演进字段随三时点写回持久化（行为确认②），崩溃/重启
   恢复后答轮仍可路由回原 Task；
3. 用户答轮（同一 Builder Session 的后续 query）按路由表续答原 Task
   （``message.task_id`` 指向原 Task）；路由缺失时显式报错，**绝不新开任务
   冒充续答**。
"""

from __future__ import annotations

from typing import TYPE_CHECKING, Any

from finance_builder_base.contracts import ErrorDetail

from orchestrator.session.state import (
    ClarifyRoute,
    PendingQuestion,
    SessionState,
)

if TYPE_CHECKING:  # 避免运行期循环导入（agent.py 消费本模块）
    from orchestrator.agent import OrchestratorAgent


class ClarifyRoutingError(RuntimeError):
    """反问答轮路由失败；显式报错，不新开任务冒充续答。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


def _reject(code: str, message: str, field: str | None = None) -> ClarifyRoutingError:
    try:
        detail = ErrorDetail(code=code, message=message, field=field)
    except ValueError:
        detail = ErrorDetail(code=code, message="clarify routing failed (details redacted)")
    return ClarifyRoutingError(detail)


def build_pending_questions(
    *,
    agent_id: str,
    task_id: str,
    context_id: str,
    questions: list[str],
    reason: str = "",
) -> tuple[list[PendingQuestion], list[ClarifyRoute]]:
    """把下游反问构造为待答问题 + 路由表条目（question_id 关联两侧）。"""
    if not questions:
        raise _reject(
            "orchestrator.clarify_empty",
            "downstream asked for input but carried no concrete question",
            "questions",
        )
    pending: list[PendingQuestion] = []
    routes: list[ClarifyRoute] = []
    for index, question in enumerate(questions):
        question_id = f"{task_id}-{index}"
        pending.append(
            PendingQuestion(
                question=question.strip() or "（下游请求补充材料）",
                reason=reason,
                question_id=question_id,
            )
        )
        routes.append(
            ClarifyRoute(
                question_id=question_id,
                agent_id=agent_id,
                task_id=task_id,
                context_id=context_id,
            )
        )
    return pending, routes


async def forward_clarification(
    agent: OrchestratorAgent,
    session_key: str,
    *,
    agent_id: str,
    task_id: str,
    context_id: str,
    questions: list[str],
    reason: str = "",
    at_step: str | None = None,
    expected_generation: int | None = None,
) -> bool:
    """反问转达的正式入口：待答问题 + 路由表随 Session 三时点写回持久化。

    走 FEAT-002 ``request_user_input`` 同一条临界区/代际/压缩/纪律链路；
    代际已推进（Session 已清理）时写回被丢弃并返回 False。
    """
    pending, routes = build_pending_questions(
        agent_id=agent_id,
        task_id=task_id,
        context_id=context_id,
        questions=questions,
        reason=reason,
    )
    return await agent.request_user_input(
        session_key,
        pending,
        at_step=at_step,
        expected_generation=expected_generation,
        routes=routes,
    )


def resolve_answer_route(
    state: SessionState,
) -> tuple[PendingQuestion, ClarifyRoute] | None:
    """答轮路由解析：找到首个来自下游的待答问题及其路由。

    - 无下游来源的待答问题（``question_id`` 为空）→ 返回 None（该问题是
      Orchestrator 自身提出的，按普通新 query 处理）；
    - 有下游来源问题但路由表缺失对应条目 → 显式 ``ClarifyRoutingError``，
      绝不回退为"新开任务冒充续答"。
    """
    routed = [question for question in state.pending_questions if question.question_id]
    if not routed:
        return None
    question = routed[0]
    for route in state.clarify_routes:
        if route.question_id == question.question_id:
            return question, route
    raise _reject(
        "orchestrator.clarify_route_missing",
        "no route back to the original downstream task for the pending question; "
        "refusing to open a new task as a fake continuation",
        "question_id",
    )


def questions_from_event(event: Any) -> list[str]:
    """从下游 INPUT_REQUIRED 事件提取用户可读问题（text 摘录；无文本时用通用问句）。"""
    text = (getattr(event, "text", "") or "").strip()
    if text:
        return [line for line in text.splitlines() if line.strip()] or [text]
    return ["下游 Agent 请求补充材料或业务判断，请回复后继续。"]
