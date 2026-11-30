"""本轮工作上下文组装与三时点写回入口（FEAT-002 / T004）。

职责（L1 §3.3）：每次 query 进入时先创建或装载 Agent Session，再把用户最新
query、必要的历史消息（压缩窗口 + 规则式摘要）、已有材料与专业 Agent 结果引用
合并为本轮工作上下文；本轮执行过程中持续更新，并在三个时点写回 Session——

1. **本轮结束**（``finish_turn``）：追加助手回复，状态写回"等待用户输入"，
   停止位置记 ``round-end``；
2. **等待输入**（``pause_for_input``）：登记待用户回答的问题，状态写回
   "等待用户输入"，停止位置记当前步骤（反问由 FEAT-004 决策层发起，本期提供
   写回入口）；
3. **取消**（``cancel_turn``）：状态写回"已取消"，停止位置记被取消时的步骤；
   已写入的工作区文件与历史保留，不做清理。

所有写回路径都在 ``agent.py`` 的按 Session 临界区内调用本模块入口，随后经
``compact_session_history``（超阈值压缩）与 ``SessionStateStore.save``（统一
纪律入口）持久化；崩溃/断连后恢复到最近写回点（行为确认③）。

``WorkingContext`` 是本轮工作上下文的只读视图，供决策层（FEAT-004）消费；
本期只定义视图与组装，不引入决策基类。视图是**深度只读**的快照：所有嵌套
模型使用本模块的 frozen 快照 DTO（继承对应状态模型，``frozen=True``，内部
集合一律 tuple），由 ``build_working_context`` 深拷贝重建——经视图的任何修改
尝试（字段重赋值、集合追加、嵌套字段改写）都会被拒绝，而不是只做到"不影响
原 Session"。base 的 ``ContractModel`` 语义不动（快照 DTO 均为子类化实现）。
"""

from __future__ import annotations

from finance_builder_base.contracts import ContractModel, ResourceRef
from pydantic import ConfigDict, Field

from orchestrator.session.state import (
    AgentResultRefs,
    AgentResultSummary,
    CompactedSummary,
    ConversationMessage,
    CorrectionBudget,
    EvaluationAttribution,
    PendingQuestion,
    SessionState,
    SessionStatus,
    truncate_state_text,
)

#: 本轮结束写回的停止位置标记。
STOP_ROUND_END = "round-end"

_FROZEN_CONFIG = ConfigDict(extra="forbid", frozen=True)


class FrozenResourceRef(ResourceRef):
    """只读快照：工作区相对引用（冻结赋值，仍是 ``ResourceRef``）。"""

    model_config = _FROZEN_CONFIG


class FrozenConversationMessage(ConversationMessage):
    """只读快照：对话消息（冻结赋值）。"""

    model_config = _FROZEN_CONFIG


class FrozenPendingQuestion(PendingQuestion):
    """只读快照：待答问题（冻结赋值）。"""

    model_config = _FROZEN_CONFIG


class FrozenCompactedSummary(CompactedSummary):
    """只读快照：规则式摘要（冻结赋值，摘录集合为 tuple）。"""

    model_config = _FROZEN_CONFIG
    user_queries: tuple[str, ...] = ()
    assistant_notes: tuple[str, ...] = ()


class FrozenCorrectionBudget(CorrectionBudget):
    """只读快照：修正预算（冻结赋值；``effective_limit`` 语义继承）。"""

    model_config = _FROZEN_CONFIG


class FrozenEvaluationAttribution(EvaluationAttribution):
    """只读快照：Evaluation 归因（冻结赋值，维度集合为 tuple）。"""

    model_config = _FROZEN_CONFIG
    categories: tuple[str, ...] = ()


class FrozenAgentResultRefs(AgentResultRefs):
    """只读快照：四专业 Agent 结果引用（冻结赋值，槽位集合为 tuple）。"""

    model_config = _FROZEN_CONFIG
    intent_ingestion: tuple[FrozenResourceRef, ...] = ()
    data_factory: tuple[FrozenResourceRef, ...] = ()
    intent_agent_developer: tuple[FrozenResourceRef, ...] = ()
    evaluation: tuple[FrozenResourceRef, ...] = ()


class FrozenAgentResultSummary(AgentResultSummary):
    """一次专业 Agent 完成结果的只读有界摘要。

    ``payload_json`` 由决策循环从 A2A Data Part 规整生成。该模型只注入
    ``WorkingContext``；Session 只保留最近三个同形摘要，避免把大体量评审
    结果或无界历史带入持久化状态。
    """

    model_config = _FROZEN_CONFIG

    agent_id: str
    state: str
    payload_json: str


def _freeze_ref(ref: ResourceRef) -> FrozenResourceRef:
    return FrozenResourceRef.model_validate(ref.model_dump())


class WorkingContext(ContractModel):
    """本轮工作上下文（最新 query + 必要历史 + 材料与结果引用 + Session State）。

    深度只读视图：自身 ``frozen=True``；全部嵌套模型为 frozen 快照 DTO（冻结
    赋值、内部集合为 tuple），由 ``build_working_context`` 深拷贝重建，与
    Session State 不共享任何可变引用。会话更新一律经本模块的 turn 入口显式写回。
    """

    model_config = ConfigDict(extra="forbid", frozen=True)

    session_id: str
    status: SessionStatus
    latest_query: str = ""
    user_goal: str = ""
    acceptance_goal: str = ""
    history: tuple[FrozenConversationMessage, ...] = ()
    summary: FrozenCompactedSummary | None = None
    material_refs: tuple[FrozenResourceRef, ...] = ()
    agent_result_refs: FrozenAgentResultRefs = Field(default_factory=FrozenAgentResultRefs)
    artifact_refs: tuple[FrozenResourceRef, ...] = ()
    current_step: str = ""
    next_step_candidates: tuple[str, ...] = ()
    stop_position: str = ""
    evaluation_attribution: FrozenEvaluationAttribution | None = None
    correction_budget: FrozenCorrectionBudget = Field(default_factory=FrozenCorrectionBudget)
    best_candidate_artifact: FrozenResourceRef | None = None
    pending_questions: tuple[FrozenPendingQuestion, ...] = ()
    # 本轮已执行动作序列（决策循环每轮决策前注入，瞬态不持久化）——
    # 决策层需要知道自己本轮已经做过什么（真实实验：LLM 看不到 start 已成功，
    # 反复重复同一操作直到触发熔断）。
    turn_actions: tuple[str, ...] = ()
    # 本轮专业 Agent 的结构化完成结果（瞬态、不持久化、有界规整）。下一轮
    # 决策必须能看到业务状态与待处理 finding，而不只看到“调用过哪个 Agent”。
    turn_agent_results: tuple[FrozenAgentResultSummary, ...] = ()


def build_working_context(state: SessionState, *, latest_query: str = "") -> WorkingContext:
    """组装本轮工作上下文：最新 query + 必要历史（含压缩摘要）+ 材料/结果引用。

    全部嵌套对象深拷贝为 frozen 快照 DTO（集合落成 tuple）：视图与 Session
    State 不共享任何可变引用，经视图的修改尝试被拒绝（抛错）。
    """
    result_refs = state.agent_result_refs
    summary = state.summary
    attribution = state.evaluation_attribution
    best_candidate = state.best_candidate_artifact
    return WorkingContext(
        session_id=state.session_id,
        status=state.status,
        latest_query=latest_query,
        user_goal=state.user_goal,
        acceptance_goal=state.acceptance_goal,
        history=tuple(FrozenConversationMessage.model_validate(message.model_dump()) for message in state.history),
        summary=(None if summary is None else FrozenCompactedSummary.model_validate(summary.model_dump())),
        material_refs=tuple(_freeze_ref(ref) for ref in state.material_refs),
        agent_result_refs=FrozenAgentResultRefs(
            intent_ingestion=tuple(_freeze_ref(ref) for ref in result_refs.intent_ingestion),
            data_factory=tuple(_freeze_ref(ref) for ref in result_refs.data_factory),
            intent_agent_developer=tuple(_freeze_ref(ref) for ref in result_refs.intent_agent_developer),
            evaluation=tuple(_freeze_ref(ref) for ref in result_refs.evaluation),
        ),
        artifact_refs=tuple(_freeze_ref(ref) for ref in state.artifact_refs),
        current_step=state.current_step,
        next_step_candidates=tuple(state.next_step_candidates),
        stop_position=state.stop_position,
        evaluation_attribution=(
            None if attribution is None else FrozenEvaluationAttribution.model_validate(attribution.model_dump())
        ),
        correction_budget=FrozenCorrectionBudget.model_validate(state.correction_budget.model_dump()),
        best_candidate_artifact=None if best_candidate is None else _freeze_ref(best_candidate),
        pending_questions=tuple(
            FrozenPendingQuestion.model_validate(question.model_dump()) for question in state.pending_questions
        ),
    )


def begin_turn(state: SessionState, query: str, *, step: str = "orchestrate") -> None:
    """本轮开始：登记用户 query，状态转"运行中"。

    用户目标在首次提供时建立，后续轮次不覆盖（目标变更属 FEAT-004 决策）。
    列表字段一律重新赋值（ContractModel 的 in-place 变更不触发校验）。
    工作上下文一律从写回（规范化）后的状态经 ``build_working_context`` 组装，
    不在本入口返回（规范化前的瞬态内容不得经视图外泄）。
    """
    message = ConversationMessage(role="user", content=truncate_state_text(query.strip()))
    state.history = [*state.history, message]
    if not state.user_goal and message.content:
        state.user_goal = message.content
    state.status = SessionStatus.RUNNING
    state.current_step = step
    state.stop_position = ""


def finish_turn(state: SessionState, reply: str) -> None:
    """时点一·本轮结束：追加助手回复，写回"等待用户输入"与停止位置。"""
    message = ConversationMessage(role="assistant", content=truncate_state_text(reply.strip()))
    state.history = [*state.history, message]
    state.status = SessionStatus.WAITING_INPUT
    state.stop_position = STOP_ROUND_END


def pause_for_input(state: SessionState, questions: list[PendingQuestion], *, at_step: str | None = None) -> None:
    """时点二·等待输入：登记待用户回答的问题并写回状态与停止位置。"""
    state.pending_questions = list(questions)
    state.status = SessionStatus.WAITING_INPUT
    state.stop_position = at_step if at_step is not None else state.current_step


def cancel_turn(state: SessionState, *, at_step: str | None = None) -> None:
    """时点三·取消：写回"已取消"与被取消时的停止位置；历史与产物保留。"""
    state.status = SessionStatus.CANCELLED
    state.stop_position = at_step if at_step is not None else state.current_step
