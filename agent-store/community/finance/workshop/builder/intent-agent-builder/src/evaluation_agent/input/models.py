"""Evaluation 输入契约模型：任务输入、材料来源、测试集、清单、规则与执行约束。

输入只接受工作区相对路径、URL 或 File/Data Part；拒绝服务端绝对路径与
``{operation, payload}`` RPC 信封。所有校验失败都转化为明确的反问项
（``ClarificationItem``），不伪造默认材料。
"""

from __future__ import annotations

from typing import Any, Literal

from finance_builder_base.contracts import ContractModel, ErrorDetail, ResourceKind, ResourceRef
from finance_builder_base.evaluation.models import RuleOperator
from pydantic import Field, model_validator

#: 本次 Run 可计算的指标全集（FEAT-003 计算；规则只允许引用这些指标）。
COMPUTABLE_METRICS = frozenset({"coverage", "accuracy", "precision", "recall", "f1"})

DEFAULT_RULE_VERSION = "default-1.0"


class ClarificationItem(ContractModel):
    """单条反问项：具体缺失/无效字段与原因（公共安全，不含敏感信息）。"""

    field: str = Field(min_length=1)
    reason: str = Field(min_length=1)


class EvaluationInputError(ValueError):
    """输入校验/加载失败；携带结构化反问项，经 Orchestrator 转达用户。"""

    def __init__(self, detail: ErrorDetail, items: tuple[ClarificationItem, ...]) -> None:
        super().__init__(detail.message)
        self.detail = detail
        self.items = items


class MaterialSource(ContractModel):
    """输入材料来源：工作区相对路径、URL 或内联 File/Data Part。"""

    kind: Literal["workspace-path", "url", "file-part"]
    locator: str | None = None
    content: dict[str, Any] | None = None
    name: str | None = None

    @model_validator(mode="after")
    def validate_source(self) -> MaterialSource:
        if self.kind == "file-part":
            if self.content is None:
                raise ValueError("file-part material requires inline content")
            return self
        if not self.locator:
            raise ValueError(f"{self.kind} material requires a locator")
        # 复用 base 的可移植引用校验：拒绝服务端绝对路径与越界相对路径。
        kind = ResourceKind.WORKSPACE_PATH if self.kind == "workspace-path" else ResourceKind.HTTP
        ResourceRef(kind=kind, locator=self.locator)
        return self


class ContextTurn(ContractModel):
    """多轮上下文中的一个回合（作为消息内容传入，不依赖目标 Agent 会话记忆）。"""

    role: Literal["user", "agent"]
    content: str = Field(min_length=1)


class EvaluationSample(ContractModel):
    """测试集样本：唯一样本标识、Query、可选 Context、期望 Intent。"""

    sample_id: str = Field(min_length=1)
    query: str = Field(min_length=1)
    context: tuple[ContextTurn, ...] = ()
    expected_intents: tuple[str, ...] = Field(min_length=1)


class TestSet(ContractModel):
    """评测测试集：标识、版本或内容摘要、唯一样本集合。"""

    testset_id: str = Field(min_length=1)
    version: str | None = None
    samples: tuple[EvaluationSample, ...] = Field(min_length=1)

    @model_validator(mode="after")
    def validate_unique_sample_ids(self) -> TestSet:
        ids = [sample.sample_id for sample in self.samples]
        if len(set(ids)) != len(ids):
            raise ValueError("sample_id must be unique within a testset")
        return self


class IntentDefinition(ContractModel):
    """标准 Intent 清单条目：类别名称、描述与可选层级边界。"""

    name: str = Field(min_length=1)
    description: str = ""
    boundary: str | None = None


class IntentCatalog(ContractModel):
    """标准 Intent 清单（一次任务恰好 1 份）。"""

    version: str | None = None
    intents: tuple[IntentDefinition, ...] = Field(min_length=1)


class MetricCondition(ContractModel):
    """单条验收条件：测试集引用 + 指标 + 比较运算 + 阈值。"""

    testset_id: str = Field(min_length=1)
    metric: str = Field(min_length=1)
    operator: RuleOperator
    threshold: float


class AcceptanceRuleSet(ContractModel):
    """验收规则：有版本号，只引用本次可计算指标，不执行任意代码。"""

    version: str = Field(default=DEFAULT_RULE_VERSION, min_length=1)
    logic: Literal["all", "any"] = "all"
    conditions: tuple[MetricCondition, ...] = Field(min_length=1)


class AnalysisSwitches(ContractModel):
    """分析与诊断开关（默认关闭；快照记录其状态）。"""

    badcase_analysis: bool = False
    diagnostic_mode: bool = False


class ExecutionConstraints(ContractModel):
    """执行约束（可选输入；缺省值按规格固定）。"""

    max_concurrency: int = Field(default=4, ge=1, le=64)
    sample_timeout_seconds: float = Field(default=60.0, gt=0)
    transient_retry_backoff_seconds: float = Field(default=1.0, ge=0)
    continue_on_sample_failure: bool = True


class AgentUnderTest(ContractModel):
    """待测 Intent Agent：标识、产物来源与实际生效配置。"""

    agent_id: str = Field(min_length=1)
    source: MaterialSource
    config: dict[str, Any] = Field(default_factory=dict)


class EvaluationTaskInput(ContractModel):
    """Orchestrator 转交的评测任务输入。

    数量约束：恰好 1 个待测 Agent、1..N 个测试集、1 份标准 Intent 清单。
    """

    agents: tuple[AgentUnderTest, ...] = Field(min_length=1)
    testsets: tuple[MaterialSource, ...] = Field(min_length=1)
    intent_catalog: MaterialSource | None = None
    target_endpoint: str = Field(min_length=1)
    agent_app_endpoint: str | None = None
    acceptance_rules: AcceptanceRuleSet | None = None
    switches: AnalysisSwitches = Field(default_factory=AnalysisSwitches)
    constraints: ExecutionConstraints = Field(default_factory=ExecutionConstraints)

    @model_validator(mode="after")
    def validate_quantities(self) -> EvaluationTaskInput:
        if len(self.agents) != 1:
            raise ValueError("exactly one agent under test is required")
        ResourceRef(kind=ResourceKind.HTTP, locator=self.target_endpoint)
        if self.agent_app_endpoint is not None:
            ResourceRef(kind=ResourceKind.HTTP, locator=self.agent_app_endpoint)
        return self
