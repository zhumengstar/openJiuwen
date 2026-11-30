"""不可变输入快照：固定 Agent 配置、测试集版本/摘要、验收规则版本与开关。

快照在加载时把全部输入内容固定在内存中；固定之后修改测试集文件不影响本次 Run。
``snapshot_id`` 是全部快照内容的规范摘要，内容变化必然形成新的快照身份。
"""

from __future__ import annotations

import json
from hashlib import sha256
from pathlib import Path

from finance_builder_base.contracts import ContractModel, ErrorDetail
from pydantic import Field

from evaluation_agent.input.loader import load_intent_catalog, load_testset
from evaluation_agent.input.models import (
    AcceptanceRuleSet,
    AgentUnderTest,
    AnalysisSwitches,
    ClarificationItem,
    EvaluationInputError,
    EvaluationTaskInput,
    ExecutionConstraints,
    IntentCatalog,
    MetricCondition,
    TestSet,
)
from evaluation_agent.input.validate import validate_acceptance_rules


class TestsetSnapshot(ContractModel):
    """单个测试集的固定快照（含完整样本内容与版本/摘要）。"""

    testset_id: str = Field(min_length=1)
    version: str = Field(min_length=1)
    digest: str = Field(min_length=1)
    testset: TestSet


class EvaluationSnapshot(ContractModel):
    """一次 Evaluation Run 的不可变输入快照。"""

    snapshot_id: str = Field(min_length=1)
    agent: AgentUnderTest
    target_endpoint: str = Field(min_length=1)
    agent_app_endpoint: str | None = None
    testsets: tuple[TestsetSnapshot, ...] = Field(min_length=1)
    intent_catalog: IntentCatalog
    intent_catalog_digest: str = Field(min_length=1)
    rules: AcceptanceRuleSet
    switches: AnalysisSwitches
    constraints: ExecutionConstraints


def default_acceptance_rules(testset_ids: tuple[str, ...]) -> AcceptanceRuleSet:
    """有版本号的默认验收规则：每个测试集准确率不低于 0.8。"""
    return AcceptanceRuleSet(
        logic="all",
        conditions=tuple(
            MetricCondition(testset_id=testset_id, metric="accuracy", operator=">=", threshold=0.8)
            for testset_id in testset_ids
        ),
    )


def _snapshot_identity(payload: dict) -> str:
    canonical = json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")
    return sha256(canonical).hexdigest()


async def build_snapshot(task: EvaluationTaskInput, workspace_root: Path) -> EvaluationSnapshot:
    """加载全部输入材料并固定为不可变快照；规则语义校验在此完成。"""
    testset_snapshots: list[TestsetSnapshot] = []
    for source in task.testsets:
        testset, digest = await load_testset(source, workspace_root)
        version = testset.version or f"sha256:{digest[:16]}"
        testset_snapshots.append(
            TestsetSnapshot(
                testset_id=testset.testset_id,
                version=version,
                digest=digest,
                testset=testset,
            )
        )
    ids = [snapshot.testset_id for snapshot in testset_snapshots]
    if len(set(ids)) != len(ids):
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.input.invalid",
                message="testset ids must be unique within one run",
            ),
            (
                ClarificationItem(
                    field="testsets",
                    reason="多个测试集使用了相同标识，无法区分指标来源",
                ),
            ),
        )

    if task.intent_catalog is None:
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.input.invalid",
                message="intent catalog is required",
                field="intent_catalog",
            ),
            (ClarificationItem(field="intent_catalog", reason="缺少标准 Intent 清单"),),
        )
    catalog, catalog_digest = await load_intent_catalog(task.intent_catalog, workspace_root)

    testset_id_set = frozenset(ids)
    rules = task.acceptance_rules or default_acceptance_rules(tuple(ids))
    validate_acceptance_rules(rules, testset_ids=testset_id_set)

    agent = task.agents[0]
    identity = _snapshot_identity(
        {
            "agent": agent.model_dump(mode="json"),
            "target_endpoint": task.target_endpoint,
            "agent_app_endpoint": task.agent_app_endpoint,
            "testsets": [snapshot.model_dump(mode="json") for snapshot in testset_snapshots],
            "intent_catalog": catalog.model_dump(mode="json"),
            "intent_catalog_digest": catalog_digest,
            "rules": rules.model_dump(mode="json"),
            "switches": task.switches.model_dump(mode="json"),
            "constraints": task.constraints.model_dump(mode="json"),
        }
    )
    return EvaluationSnapshot(
        snapshot_id=identity,
        agent=agent,
        target_endpoint=task.target_endpoint,
        agent_app_endpoint=task.agent_app_endpoint,
        testsets=tuple(testset_snapshots),
        intent_catalog=catalog,
        intent_catalog_digest=catalog_digest,
        rules=rules,
        switches=task.switches,
        constraints=task.constraints,
    )
