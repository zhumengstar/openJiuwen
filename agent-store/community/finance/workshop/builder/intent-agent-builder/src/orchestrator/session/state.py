"""Agent Session 全量内容模型与 Session State 纪律统一校验入口（FEAT-002 / T001）。

模型字段按 Orchestrator L1 §3.3 全量建模：会话状态、用户目标、验收目标、对话历史、
材料工作区相对引用、四个专业 Agent 有效结果引用、当前步骤、下一步候选、停止位置、
Evaluation 归因、修正预算（系统默认值与用户覆盖值）与已用轮次、最佳候选产物引用、
待用户回答的问题。FEAT-003 新增反问答轮路由表（``clarify_routes``，兼容演进字段：
旧格式数据读取时自动补默认值，``schema_version`` 不变）；Evaluation 归因字段本期
仍只建模不消费（FEAT-004 消费，行为确认①）。

Session State 纪律（统一校验入口 ``enforce_state_discipline``，任何写回路径必经）：

- 字段白名单：全部模型继承 base ``ContractModel``（``extra="forbid"`` 且赋值校验），
  白名单外字段在构造/反序列化期即被拒绝；
- 体积上限：序列化后的 Session State 不得超过 ``MAX_STATE_BYTES``（可经参数覆盖），
  超限显式拒绝——完整测试集、产物包、大体量日志不得进入 Session State；
- 禁服务端绝对路径/凭据：材料与结果引用只允许 base ``ResourceRef``（工作区相对
  路径在模型期校验，拒绝绝对路径与 ``..`` 逃逸）；自由文本字段（目标、历史消息、
  待答问题、摘要等）在写回前经 base ``sanitize_public_text`` 规整化（脱敏），
  与 US-004"被拒绝或规整化"语义一致。

序列化版本化：``schema_version`` 随模型演进；读取侧的版本判定与 FEAT-001 占位
``turns`` 格式的一次性迁移在 ``checkpointer.py`` 完成（T003）。
"""

from __future__ import annotations

import json
from enum import Enum
from typing import Any

from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    ResourceRef,
    sanitize_public_text,
)
from pydantic import Field, field_validator

#: 当前 Session State 序列化格式版本（读取侧只接受 SUPPORTED_SCHEMA_VERSIONS）。
SESSION_SCHEMA_VERSION = "1.0"
SUPPORTED_SCHEMA_VERSIONS: tuple[str, ...] = ("1.0",)

#: 修正预算系统默认值（用户可在任务开始时覆盖；语义见 L1 §3.4）。
DEFAULT_CORRECTION_BUDGET = 3

#: 纪律默认值：持久化 Session State 序列化体积上限（小型结构化状态）。
MAX_STATE_BYTES = 128 * 1024
#: 单条自由文本（消息、目标等）写入前的确定性截断长度（规整化的一部分）。
MAX_TEXT_CHARS = 4000
#: 规则式摘要的确定性边界：摘录条数与单条摘录长度。
MAX_SUMMARY_EXCERPTS = 50
SUMMARY_EXCERPT_CHARS = 160
#: 最近专业 Agent 结果只保留极小窗口，供下一用户轮次延续动态工作流。
MAX_RECENT_AGENT_RESULTS = 3
MAX_AGENT_RESULT_PAYLOAD_CHARS = 4000

#: 四个专业 Agent 的标识白名单（结果引用只挂在这四个槽位下）。
AGENT_ID_INTENT_INGESTION = "intent-ingestion"
AGENT_ID_DATA_FACTORY = "data-factory"
AGENT_ID_INTENT_AGENT_DEVELOPER = "intent-agent-developer"
AGENT_ID_EVALUATION = "evaluation"


class SessionStateDisciplineError(ValueError):
    """Session State 违反纪律（体积超限等不可规整化的违规），显式拒绝。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


class SessionStatus(str, Enum):
    """会话状态（L1 §3.3）：运行中、等待用户输入或已取消。"""

    RUNNING = "running"
    WAITING_INPUT = "waiting-input"
    CANCELLED = "cancelled"


class ConversationMessage(ContractModel):
    """一条对话历史消息（content 为自由文本，写回前脱敏+截断规整化）。"""

    role: str = Field(pattern=r"^(user|assistant|system)$")
    content: str = ""


class PendingQuestion(ContractModel):
    """待用户回答的问题（反问）。

    ``question_id`` 非空表示该问题来自下游专业 Agent 的反问（FEAT-003），
    其答轮路由见 ``SessionState.clarify_routes``；缺省空串表示 Orchestrator
    自身向用户提出的问题（无下游路由）。
    """

    question: str = Field(min_length=1)
    reason: str = ""
    question_id: str = ""


class ClarifyRoute(ContractModel):
    """反问答轮路由表条目（FEAT-003）：待答问题 → 下游 Agent + 原 A2A Task。

    随 Session State 三时点写回持久化（行为确认②），重启后答轮仍可路由回
    原 Agent 的同一 Task；路由缺失时显式报错，绝不新开任务冒充续答。
    """

    question_id: str = Field(min_length=1)
    agent_id: str = Field(
        pattern=(
            rf"^({AGENT_ID_INTENT_INGESTION}|{AGENT_ID_DATA_FACTORY}"
            rf"|{AGENT_ID_INTENT_AGENT_DEVELOPER}|{AGENT_ID_EVALUATION})$"
        )
    )
    task_id: str = Field(min_length=1)
    context_id: str = Field(min_length=1)


class CompactedSummary(ContractModel):
    """较早但仍有效信息的确定性规则式摘要（受 Session State 纪律约束）。

    摘要本身是 Session State 的一部分：写入前同样经过统一纪律入口
    （脱敏、体积上限、白名单）。LLM 摘要扩展点见 ``compaction.py``。
    """

    covered_messages: int = Field(default=0, ge=0)
    user_queries: list[str] = Field(default_factory=list, max_length=MAX_SUMMARY_EXCERPTS)
    assistant_notes: list[str] = Field(default_factory=list, max_length=MAX_SUMMARY_EXCERPTS)
    note: str = ""


class CorrectionBudget(ContractModel):
    """修正预算：系统默认值、用户覆盖值与已用轮次（L1 §3.4 预算语义）。"""

    system_default: int = Field(default=DEFAULT_CORRECTION_BUDGET, ge=0)
    user_override: int | None = Field(default=None, ge=0)
    used_rounds: int = Field(default=0, ge=0)

    @property
    def effective_limit(self) -> int:
        """生效预算：用户覆盖值优先，否则系统默认值。"""
        return self.user_override if self.user_override is not None else self.system_default


class EvaluationAttribution(ContractModel):
    """Evaluation 问题归因（FEAT-004 消费；本期只建模不消费）。"""

    summary: str = ""
    categories: list[str] = Field(default_factory=list)
    related_agent: str | None = Field(
        default=None,
        pattern=(
            rf"^({AGENT_ID_INTENT_INGESTION}|{AGENT_ID_DATA_FACTORY}"
            rf"|{AGENT_ID_INTENT_AGENT_DEVELOPER}|{AGENT_ID_EVALUATION})$"
        ),
    )


class AgentResultRefs(ContractModel):
    """四个专业 Agent 的有效结果引用（工作区相对路径；FEAT-003 回填，本期只建模）。"""

    intent_ingestion: list[ResourceRef] = Field(default_factory=list)
    data_factory: list[ResourceRef] = Field(default_factory=list)
    intent_agent_developer: list[ResourceRef] = Field(default_factory=list)
    evaluation: list[ResourceRef] = Field(default_factory=list)


class AgentResultSummary(ContractModel):
    """可跨用户轮次恢复的专业 Agent 有界结构化结果。"""

    agent_id: str = Field(
        pattern=(
            rf"^({AGENT_ID_INTENT_INGESTION}|{AGENT_ID_DATA_FACTORY}"
            rf"|{AGENT_ID_INTENT_AGENT_DEVELOPER}|{AGENT_ID_EVALUATION})$"
        )
    )
    state: str = Field(min_length=1, max_length=64)
    payload_json: str = Field(max_length=MAX_AGENT_RESULT_PAYLOAD_CHARS)

    @field_validator("payload_json")
    @classmethod
    def _require_json_container(cls, value: str) -> str:
        try:
            payload = json.loads(value)
        except json.JSONDecodeError as exc:
            raise ValueError("payload_json must contain valid JSON") from exc
        if not isinstance(payload, (dict, list)):
            raise ValueError("payload_json must contain a JSON object or list")
        return value


class SessionState(ContractModel):
    """Agent Session 全量内容模型（L1 §3.3），经统一纪律入口校验后持久化。"""

    schema_version: str = Field(default=SESSION_SCHEMA_VERSION, pattern=r"^\d+\.\d+$")
    session_id: str = Field(min_length=1)
    status: SessionStatus = SessionStatus.WAITING_INPUT
    user_goal: str = ""
    acceptance_goal: str = ""
    history: list[ConversationMessage] = Field(default_factory=list)
    summary: CompactedSummary | None = None
    material_refs: list[ResourceRef] = Field(default_factory=list)
    agent_result_refs: AgentResultRefs = Field(default_factory=AgentResultRefs)
    recent_agent_results: list[AgentResultSummary] = Field(
        default_factory=list,
        max_length=MAX_RECENT_AGENT_RESULTS,
    )
    artifact_refs: list[ResourceRef] = Field(default_factory=list)
    current_step: str = ""
    next_step_candidates: list[str] = Field(default_factory=list)
    stop_position: str = ""
    evaluation_attribution: EvaluationAttribution | None = None
    correction_budget: CorrectionBudget = Field(default_factory=CorrectionBudget)
    best_candidate_artifact: ResourceRef | None = None
    pending_questions: list[PendingQuestion] = Field(default_factory=list)
    clarify_routes: list[ClarifyRoute] = Field(default_factory=list)

    def to_persisted_dict(self) -> dict[str, Any]:
        """序列化为可 JSON 持久化的 dict（含 schema_version）。"""
        return self.model_dump(mode="json")


def truncate_state_text(value: str, *, limit: int = MAX_TEXT_CHARS) -> str:
    """自由文本写入 Session State 前的确定性截断（规整化的一部分）。"""
    if len(value) <= limit:
        return value
    return value[:limit]


def _sanitize_strings(value: Any) -> Any:
    """递归对全部字符串做公共安全规整化（脱敏绝对路径与凭据模式）。

    对已安全的输入是恒等变换（含 ``ResourceRef`` 的合法相对 locator 与 URL）；
    违规自由文本被脱敏规整而不是放行（US-004"被拒绝或规整化"）。
    """
    if isinstance(value, str):
        return sanitize_public_text(value)
    if isinstance(value, list):
        return [_sanitize_strings(item) for item in value]
    if isinstance(value, dict):
        return {key: _sanitize_strings(item) for key, item in value.items()}
    return value


def enforce_state_discipline(state: SessionState, *, max_bytes: int = MAX_STATE_BYTES) -> SessionState:
    """Session State 纪律统一校验入口：任何写回路径必须经过本函数。

    执行字段白名单（模型重建，白名单外字段拒绝）、自由文本规整化（脱敏）、
    体积上限校验（超限显式拒绝）。返回可安全持久化的 Session State。
    """
    normalized = SessionState.model_validate(_sanitize_strings(state.model_dump(mode="json")))
    serialized_size = len(normalized.model_dump_json().encode("utf-8"))
    if serialized_size > max_bytes:
        raise SessionStateDisciplineError(
            ErrorDetail(
                code="orchestrator.session_state_too_large",
                message=(
                    "session state exceeds the size limit; only small structured "
                    "state and workspace-relative references may be persisted"
                ),
                field="session_state",
            )
        )
    return normalized
