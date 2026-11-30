"""FEAT-004 VER-001 前段（T001/TEST-001）：NextAction 模型与归因词汇表契约。

合法四动作构造通过；非法输出（未知动作 / 目标 Agent 白名单外 / 缺必填字段）
显式拒绝——模型构造层与 ``parse_next_action`` 解析层各有真实断言。
"""

from __future__ import annotations

import pytest
from finance_builder_base.contracts import ResourceRef
from pydantic import ValidationError

from orchestrator.decision import (
    REROUTE_TARGETS,
    AttributionCategory,
    InvalidDecisionOutputError,
    NextAction,
    NextActionKind,
    classify_attribution,
    parse_next_action,
    reroute_target,
)
from orchestrator.session.state import (
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_EVALUATION,
    AGENT_ID_INTENT_AGENT_DEVELOPER,
    AGENT_ID_INTENT_INGESTION,
    PendingQuestion,
)
from tests.test_identifiers import DECISION_WORK_ID

ARTIFACT = ResourceRef.model_validate({"kind": "workspace-path", "locator": "agents/dev/out/agent-v1/"})


# ------------------------------------------------------------- 合法构造


def test_bulk_decisions_field_contract():
    """decisions 数组：合法批量构造通过；与单条 finding_id/decision 互斥； 非 intent-ingestion 目标非法。"""

    legal = NextAction.model_validate(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "继续修订/处理：登记两条裁决",
            "decisions": [
                {
                    "finding_id": "semantic-ba34591a88a96e22",
                    "decision": "confirm",
                    "note": "两个 Intent 均保留并双边改写，定投操作优先",
                },
                {"finding_id": "semantic-0123456789abcdef", "decision": "reject"},
            ],
            "work_id": DECISION_WORK_ID,
        }
    )
    assert [item.decision for item in legal.decisions] == ["confirm", "reject"]
    assert legal.decisions[0].note == "两个 Intent 均保留并双边改写，定投操作优先"
    assert legal.work_id == DECISION_WORK_ID

    with pytest.raises(ValidationError, match="mutually exclusive"):
        NextAction.model_validate(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_INTENT_INGESTION,
                "goal": "混用单条与批量",
                "finding_id": "semantic-ba34591a88a96e22",
                "decision": "confirm",
                "decisions": [{"finding_id": "semantic-0123456789abcdef", "decision": "confirm"}],
            }
        )

    with pytest.raises(ValidationError):
        NextAction.model_validate(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_DATA_FACTORY,
                "goal": "批量字段用在 data-factory 上",
                "decisions": [{"finding_id": "semantic-0123456789abcdef", "decision": "confirm"}],
            }
        )


def test_parse_rejects_empty_bulk_decisions():
    """空 decisions 数组在解析层显式拒绝（fail-closed），不静默当普通 continue。"""
    payload = {
        "kind": "call_agent",
        "target_agent": AGENT_ID_INTENT_INGESTION,
        "goal": "空批裁决",
        "decisions": [],
    }
    with pytest.raises(InvalidDecisionOutputError) as excinfo:
        parse_next_action(payload)
    assert excinfo.value.code == "orchestrator.decision_empty_decisions"


def test_bulk_decisions_min_length_at_model_layer():
    """模型层兜底：空 decisions 即便绕过解析预检也无法构造。"""
    with pytest.raises(ValidationError):
        NextAction.model_validate(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_INTENT_INGESTION,
                "goal": "空批裁决",
                "decisions": [],
            }
        )


def test_bulk_decisions_survive_parse_next_action():
    payload = {
        "kind": "call_agent",
        "target_agent": AGENT_ID_INTENT_INGESTION,
        "goal": "继续修订/处理：登记三条裁决",
        "decisions": [
            {"finding_id": "semantic-ba34591a88a96e22", "decision": "confirm"},
            {"finding_id": "semantic-0123456789abcdef", "decision": "reject"},
            {"finding_id": "semantic-deadbeef12345678", "decision": "confirm"},
        ],
    }
    action = parse_next_action(payload)
    assert len(action.decisions) == 3
    assert action.decisions[0].finding_id == "semantic-ba34591a88a96e22"


def test_ingestion_work_id_contract_is_target_scoped():
    action = parse_next_action(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "继续既有目录复核",
            "work_id": DECISION_WORK_ID,
        }
    )
    assert action.work_id == DECISION_WORK_ID

    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_DATA_FACTORY,
                "goal": "不允许借用 Ingestion 工作项身份",
                "work_id": DECISION_WORK_ID,
            }
        )


def test_single_ingestion_decision_keeps_its_own_note():
    action = parse_next_action(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "登记基金边界裁决",
            "finding_id": "semantic-ba34591a88a96e22",
            "decision": "confirm",
            "note": "保留两个 Intent，双边改写，定投操作优先",
        }
    )
    assert action.note == "保留两个 Intent，双边改写，定投操作优先"

    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_INTENT_INGESTION,
                "goal": "备注不能脱离裁决",
                "note": "孤立备注",
            }
        )


def test_ingestion_current_review_contract_is_target_scoped_and_atomic():
    action = parse_next_action(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "复核当前目录中的基金边界",
            "work_id": DECISION_WORK_ID,
            "ingestion_operation": "review_current",
            "review_targets": [
                {
                    "intent_names": [" 基金定投 ", "偏债基金"],
                    "boundary_rule": "查询定投计划也属于基金定投",
                }
            ],
        }
    )

    assert action.ingestion_operation == "review_current"
    assert action.work_id == DECISION_WORK_ID
    assert action.review_targets[0].intent_names == ("基金定投", "偏债基金")

    invalid_payloads = (
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "复核目标但缺少工作项身份",
            "ingestion_operation": "review_current",
            "review_targets": [{"intent_names": ["A", "B"], "boundary_rule": "边界"}],
        },
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "缺少目标",
            "work_id": "existing-work",
            "ingestion_operation": "review_current",
        },
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_DATA_FACTORY,
            "goal": "错误目标 Agent",
            "work_id": "existing-work",
            "ingestion_operation": "review_current",
            "review_targets": [{"intent_names": ["A", "B"], "boundary_rule": "边界"}],
        },
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "复核与裁决不能混传",
            "work_id": "existing-work",
            "ingestion_operation": "review_current",
            "review_targets": [{"intent_names": ["A", "B"], "boundary_rule": "边界"}],
            "finding_id": "semantic-ba34591a88a96e22",
            "decision": "confirm",
        },
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "同名不是 Intent 对",
            "work_id": "existing-work",
            "ingestion_operation": "review_current",
            "review_targets": [{"intent_names": ["基金定投", "基金定投"], "boundary_rule": "边界"}],
        },
    )
    for payload in invalid_payloads:
        with pytest.raises(InvalidDecisionOutputError):
            parse_next_action(payload)


@pytest.mark.parametrize(
    "goal",
    [
        "继续修订/处理：ingestion_operation=review_current",
        "按 review_current 复核当前目录",
        "review_targets 以混淆对为来源",
    ],
)
def test_ingestion_review_markers_cannot_replace_structured_envelope(goal):
    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_INTENT_INGESTION,
                "goal": goal,
            }
        )


def test_ingestion_work_id_marker_cannot_replace_structured_field():
    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_INTENT_INGESTION,
                "goal": "继续既有工作项，work_id=existing-work",
            }
        )


def test_four_action_kinds_construct_legally():
    """四种动作各自携带必填字段与依据后可合法构造。"""
    call = NextAction(
        kind=NextActionKind.CALL_AGENT,
        target_agent=AGENT_ID_INTENT_INGESTION,
        goal="校验 Intent 清单",
        reason="用户材料含清单草稿",
    )
    launch = NextAction(
        kind=NextActionKind.LAUNCH_FOR_EVALUATION,
        artifact_ref=ARTIFACT,
        reason="产物已生成，转交评测",
    )
    ask = NextAction(
        kind=NextActionKind.ASK_USER,
        questions=[PendingQuestion(question="验收阈值是多少？", reason="缺验收目标")],
    )
    finish = NextAction(kind=NextActionKind.FINISH_TURN, reply="本轮结束。", passed=None)
    assert call.kind is NextActionKind.CALL_AGENT and call.reason
    assert launch.artifact_ref == ARTIFACT
    assert ask.questions[0].question
    assert finish.passed is None


# --------------------------------------------------------- 非法构造拒绝


@pytest.mark.parametrize(
    "kwargs",
    [
        # call_agent 缺目标 Agent
        {"kind": NextActionKind.CALL_AGENT, "goal": "做点什么"},
        # call_agent 缺工作目标
        {"kind": NextActionKind.CALL_AGENT, "target_agent": AGENT_ID_DATA_FACTORY},
        # call_agent 目标 Agent 白名单外
        {
            "kind": NextActionKind.CALL_AGENT,
            "target_agent": "no-such-agent",
            "goal": "做点什么",
        },
        # launch_for_evaluation 缺待测产物引用
        {"kind": NextActionKind.LAUNCH_FOR_EVALUATION},
        # ask_user 缺问题
        {"kind": NextActionKind.ASK_USER},
        # finish_turn 缺结论回复
        {"kind": NextActionKind.FINISH_TURN},
        # 非 call_agent 携带目标 Agent
        {"kind": NextActionKind.FINISH_TURN, "reply": "结束", "target_agent": AGENT_ID_EVALUATION},
        # finish_turn 自称评测结论（passed 只能由循环从有效 Evaluation 结果设置）
        {"kind": NextActionKind.FINISH_TURN, "reply": "达标", "passed": True},
        {"kind": NextActionKind.FINISH_TURN, "reply": "未达标", "passed": False},
    ],
)
def test_invalid_action_construction_rejected(kwargs):
    """缺必填字段 / 白名单外目标 / 目标误挂 / 自称评测结论：构造期即显式拒绝。"""
    with pytest.raises(ValidationError):
        NextAction(**kwargs)


# ------------------------------------------------------- parse 层显式拒绝


def test_parse_next_action_accepts_legal_payloads():
    """合法载荷解析为对应动作（含依据字段）。"""
    action = parse_next_action(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_AGENT_DEVELOPER,
            "goal": "组装 Intent Agent",
            "reason": "数据就绪",
            "material_refs": [{"kind": "workspace-path", "locator": "agents/df/out/data.json"}],
        }
    )
    assert action.kind is NextActionKind.CALL_AGENT
    assert action.target_agent == AGENT_ID_INTENT_AGENT_DEVELOPER
    assert action.material_refs[0].locator == "agents/df/out/data.json"


def test_parse_next_action_accepts_structured_ingestion_finding_decision():
    action = parse_next_action(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "继续修订/处理：登记业务裁决",
            "reason": "用户已裁决当前 finding",
            "finding_id": "semantic-ba34591a88a96e22",
            "decision": "confirm",
        }
    )

    assert action.finding_id == "semantic-ba34591a88a96e22"
    assert action.decision == "confirm"


def test_parse_next_action_accepts_data_factory_lineage_operation():
    action = parse_next_action(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_DATA_FACTORY,
            "goal": "仅检查目录与数据 lineage",
            "lineage_operation": "inspect_lineage",
        }
    )

    assert action.lineage_operation == "inspect_lineage"


def test_parse_next_action_accepts_data_factory_diagnosis_operation():
    action = parse_next_action(
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_DATA_FACTORY,
            "goal": "验证普通错路由的数据假设",
            "diagnosis_operation": "diagnose_wrong_routes",
        }
    )

    assert action.diagnosis_operation == "diagnose_wrong_routes"


def test_data_factory_control_operations_are_mutually_exclusive():
    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_DATA_FACTORY,
                "goal": "错误地混合两个控制动作",
                "lineage_operation": "inspect_lineage",
                "diagnosis_operation": "diagnose_wrong_routes",
            }
        )


def test_parse_next_action_accepts_evaluation_policy_and_switches():
    action = parse_next_action(
        {
            "kind": "launch_for_evaluation",
            "artifact_ref": ARTIFACT.model_dump(mode="json"),
            "acceptance_rules": {
                "version": "task-1.0",
                "logic": "all",
                "conditions": [
                    {
                        "testset_ref": {
                            "kind": "workspace-path",
                            "locator": "testsets/regression.json",
                        },
                        "metric": "accuracy",
                        "operator": ">=",
                        "threshold": 0.95,
                    }
                ],
            },
            "switches": {
                "badcase_analysis": True,
                "diagnostic_mode": False,
            },
        }
    )

    assert action.acceptance_rules is not None
    assert action.acceptance_rules.conditions[0].threshold == 0.95
    assert action.switches is not None and action.switches.badcase_analysis


def test_evaluation_policy_rejected_for_non_launch_action():
    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_DATA_FACTORY,
                "goal": "检查数据",
                "switches": {"badcase_analysis": True},
            }
        )


def test_lineage_operation_rejected_for_non_data_factory_agent():
    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_INTENT_AGENT_DEVELOPER,
                "goal": "构建 Agent",
                "lineage_operation": "reconcile_affected_data",
            }
        )


@pytest.mark.parametrize(
    "payload",
    [
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_INGESTION,
            "goal": "继续修订/处理",
            "finding_id": "semantic-ba34591a88a96e22",
        },
        {
            "kind": "call_agent",
            "target_agent": AGENT_ID_INTENT_AGENT_DEVELOPER,
            "goal": "组装 Agent",
            "finding_id": "semantic-ba34591a88a96e22",
            "decision": "confirm",
        },
    ],
)
def test_parse_next_action_rejects_partial_or_misrouted_finding_decision(payload):
    with pytest.raises(InvalidDecisionOutputError):
        parse_next_action(payload)


@pytest.mark.parametrize(
    ("payload", "code"),
    [
        ("not-a-mapping", "orchestrator.decision_invalid_payload"),
        ({"kind": "restart_everything"}, "orchestrator.decision_unknown_action"),
        ({"kind": "call_agent", "goal": "做点什么"}, "orchestrator.decision_missing_field"),
        (
            {"kind": "call_agent", "target_agent": "ghost-agent", "goal": "做点什么"},
            "orchestrator.decision_unknown_agent",
        ),
        ({"kind": "ask_user", "questions": []}, "orchestrator.decision_missing_field"),
        (
            {"kind": "launch_for_evaluation", "artifact_ref": {"kind": "workspace-path", "locator": "/etc/abs"}},
            "orchestrator.decision_invalid_payload",
        ),
        (
            {"kind": "finish_turn", "reply": "达标", "passed": True},
            "orchestrator.decision_forbidden_field",
        ),
    ],
)
def test_parse_next_action_rejects_invalid_payloads(payload, code):
    """未知动作/目标不存在/缺必填字段/非法引用：显式拒绝且错误码稳定。"""
    with pytest.raises(InvalidDecisionOutputError) as excinfo:
        parse_next_action(payload)
    assert excinfo.value.detail.code == code


# ------------------------------------------------------- 归因词汇表与重路由


def test_reroute_mapping_covers_all_categories():
    """重路由映射：清单→Ingestion、数据→Data Factory、产物→Developer。"""
    assert REROUTE_TARGETS[AttributionCategory.INTENT_MANIFEST] == AGENT_ID_INTENT_INGESTION
    assert REROUTE_TARGETS[AttributionCategory.DATA] == AGENT_ID_DATA_FACTORY
    assert REROUTE_TARGETS[AttributionCategory.ARTIFACT] == AGENT_ID_INTENT_AGENT_DEVELOPER
    assert reroute_target(AttributionCategory.DATA) == AGENT_ID_DATA_FACTORY


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("标准 Intent 清单存在语义冲突，需重新校验层级", AttributionCategory.INTENT_MANIFEST),
        ("训练数据集质量不达标，数据覆盖不足", AttributionCategory.DATA),
        ("生成的 agent 产物组装错误，配置缺失", AttributionCategory.ARTIFACT),
    ],
)
def test_classify_attribution_deterministic(text, expected):
    """报告内容分类确定性：同输入同输出，命中唯一类别。"""
    assert classify_attribution(text) is expected
    assert classify_attribution(text) is classify_attribution(text)


@pytest.mark.parametrize("text", ["", "原因不明，需要人工判断", "清单与数据同时存在严重问题并存"])
def test_classify_attribution_unclassifiable_returns_none(text):
    """无命中或多类别并列命中：不可分类返回 None（调用方不得随机重试）。"""
    assert classify_attribution(text) is None


def test_parse_next_action_keeps_strict_goal_contract():
    """通用解析器不接受 dict/list goal（契约严格；规整只在 LLM 引擎边界）。"""
    with pytest.raises(InvalidDecisionOutputError) as excinfo:
        parse_next_action(
            {
                "kind": "call_agent",
                "target_agent": AGENT_ID_DATA_FACTORY,
                "goal": {"operation": "submit_task", "payload": {}},
                "reason": "结构化 goal 对象",
            }
        )
    assert excinfo.value.detail.code == "orchestrator.decision_invalid_payload"
