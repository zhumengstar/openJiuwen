"""Evaluation 输入与快照管理：校验、加载、固定快照与反问。"""

from evaluation_agent.input.loader import (
    LoadedMaterial,
    load_intent_catalog,
    load_material,
    load_testset,
)
from evaluation_agent.input.models import (
    COMPUTABLE_METRICS,
    DEFAULT_RULE_VERSION,
    AcceptanceRuleSet,
    AgentUnderTest,
    AnalysisSwitches,
    ClarificationItem,
    ContextTurn,
    EvaluationInputError,
    EvaluationSample,
    EvaluationTaskInput,
    ExecutionConstraints,
    IntentCatalog,
    IntentDefinition,
    MaterialSource,
    MetricCondition,
    TestSet,
)
from evaluation_agent.input.snapshot import (
    EvaluationSnapshot,
    TestsetSnapshot,
    build_snapshot,
    default_acceptance_rules,
)
from evaluation_agent.input.validate import (
    reject_rpc_envelope,
    validate_acceptance_rules,
    validate_evaluation_task,
)

__all__ = [
    "COMPUTABLE_METRICS",
    "DEFAULT_RULE_VERSION",
    "AcceptanceRuleSet",
    "AgentUnderTest",
    "AnalysisSwitches",
    "ClarificationItem",
    "ContextTurn",
    "EvaluationInputError",
    "EvaluationSample",
    "EvaluationSnapshot",
    "EvaluationTaskInput",
    "ExecutionConstraints",
    "IntentCatalog",
    "IntentDefinition",
    "LoadedMaterial",
    "MaterialSource",
    "MetricCondition",
    "TestSet",
    "TestsetSnapshot",
    "build_snapshot",
    "default_acceptance_rules",
    "load_intent_catalog",
    "load_material",
    "load_testset",
    "reject_rpc_envelope",
    "validate_acceptance_rules",
    "validate_evaluation_task",
]
