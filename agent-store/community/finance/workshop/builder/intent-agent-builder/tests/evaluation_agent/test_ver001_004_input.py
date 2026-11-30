"""VER-001~004：输入数量/内容/规则校验、不可变快照、读取约束与反问。"""

from __future__ import annotations

import json

import pytest

from evaluation_agent.input import (
    EvaluationInputError,
    build_snapshot,
    validate_evaluation_task,
)
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)

ENDPOINT = "http://127.0.0.1:9/a2a/jsonrpc/"


def _fields(error: EvaluationInputError) -> str:
    return json.dumps(
        [{"field": item.field, "reason": item.reason} for item in error.items],
        ensure_ascii=False,
    )


# ------------------------------------------------------------------ VER-001


def test_ver_001_zero_agents_rejected(tmp_path):
    """VER-001：0 个待测 Agent 校验失败并说明原因。"""
    catalog = write_catalog(tmp_path)
    testset = write_testset(tmp_path, "ts.json", [make_sample("s1", "q", ["账单查询"])])
    task = make_task_input(ENDPOINT, [testset], catalog, agents=[])
    with pytest.raises(EvaluationInputError) as excinfo:
        validate_evaluation_task(task)
    assert "agents" in _fields(excinfo.value)


def test_ver_001_two_agents_rejected(tmp_path):
    """VER-001：2 个待测 Agent 校验失败（同一 Run 只允许 1 个）。"""
    catalog = write_catalog(tmp_path)
    testset = write_testset(tmp_path, "ts.json", [make_sample("s1", "q", ["账单查询"])])
    two = [
        {
            "agent_id": f"agent-{index}",
            "source": {"kind": "workspace-path", "locator": f"agents/a{index}"},
            "config": {},
        }
        for index in (1, 2)
    ]
    task = make_task_input(ENDPOINT, [testset], catalog, agents=two)
    with pytest.raises(EvaluationInputError) as excinfo:
        validate_evaluation_task(task)
    assert "agent" in _fields(excinfo.value)


def test_ver_001_zero_testsets_rejected(tmp_path):
    """VER-001：0 个测试集校验失败并说明原因。"""
    catalog = write_catalog(tmp_path)
    task = make_task_input(ENDPOINT, [], catalog)
    with pytest.raises(EvaluationInputError) as excinfo:
        validate_evaluation_task(task)
    assert "testsets" in _fields(excinfo.value)


# ------------------------------------------------------------------ VER-002


@pytest.mark.parametrize(
    ("samples", "missing_field"),
    [
        ([{**make_sample("s1", "查账单", ["账单查询"]), "sample_id": ""}], "sample_id"),
        ([make_sample("s1", "", ["账单查询"])], "query"),
        ([{**make_sample("s1", "查账单", ["账单查询"]), "expected_intents": []}], "expected_intents"),
    ],
)
async def test_ver_002_testset_missing_content_clarifies(tmp_path, samples, missing_field):
    """VER-002：测试集缺样本标识/Query/期望 Intent 时判定输入缺失并反问。"""
    catalog = write_catalog(tmp_path)
    testset = write_testset(tmp_path, "ts.json", samples)
    task = make_task_input(ENDPOINT, [testset], catalog)
    validated = validate_evaluation_task(task)
    with pytest.raises(EvaluationInputError) as excinfo:
        await build_snapshot(validated, tmp_path)
    fields = _fields(excinfo.value)
    assert missing_field in fields
    assert excinfo.value.items, "必须给出具体缺失项作为反问内容"


async def test_ver_002_testset_missing_id_clarifies(tmp_path):
    """VER-002：测试集缺标识时判定输入缺失并反问。"""
    catalog = write_catalog(tmp_path)
    testset = write_testset(tmp_path, "ts.json", [make_sample("s1", "查账单", ["账单查询"])], testset_id=None)
    task = make_task_input(ENDPOINT, [testset], catalog)
    validated = validate_evaluation_task(task)
    with pytest.raises(EvaluationInputError) as excinfo:
        await build_snapshot(validated, tmp_path)
    assert "testset_id" in _fields(excinfo.value)


def test_ver_002_missing_catalog_clarifies_instead_of_fabricating(tmp_path):
    """VER-002/US-002：缺标准清单时反问，不伪造默认清单。"""
    testset = write_testset(tmp_path, "ts.json", [make_sample("s1", "查账单", ["账单查询"])])
    task = make_task_input(ENDPOINT, [testset], None)
    with pytest.raises(EvaluationInputError) as excinfo:
        validate_evaluation_task(task)
    fields = _fields(excinfo.value)
    assert "intent_catalog" in fields
    assert "清单" in fields


async def test_ver_002_duplicate_sample_ids_rejected(tmp_path):
    """VER-002：样本标识在测试集内必须唯一。"""
    catalog = write_catalog(tmp_path)
    testset = write_testset(
        tmp_path,
        "ts.json",
        [make_sample("s1", "查账单", ["账单查询"]), make_sample("s1", "再查", ["转账"])],
    )
    task = make_task_input(ENDPOINT, [testset], catalog)
    validated = validate_evaluation_task(task)
    with pytest.raises(EvaluationInputError) as excinfo:
        await build_snapshot(validated, tmp_path)
    assert excinfo.value.items


# ------------------------------------------------------------------ VER-003


async def test_ver_003_snapshot_records_identity_and_is_immutable(tmp_path):
    """VER-003：快照记录 Agent 配置、测试集版本/摘要、规则版本与开关； 固定后修改测试集文件不影响本次快照。"""
    catalog = write_catalog(tmp_path)
    locator = write_testset(
        tmp_path,
        "ts.json",
        [make_sample("s1", "原始查询", ["账单查询"])],
        testset_id="ts-1",
        version="v9",
    )
    switches = {"badcase_analysis": True, "diagnostic_mode": False}
    task = make_task_input(ENDPOINT, [locator], catalog, switches=switches)
    validated = validate_evaluation_task(task)
    snapshot = await build_snapshot(validated, tmp_path)

    # 快照内容：Agent 配置、测试集版本/摘要、规则版本、开关状态
    assert snapshot.agent.config == {"model": "fixture-model", "temperature": 0}
    assert snapshot.testsets[0].version == "v9"
    assert len(snapshot.testsets[0].digest) == 64
    assert snapshot.rules.version, "快照必须记录生效规则版本"
    assert snapshot.switches.badcase_analysis is True
    assert snapshot.snapshot_id

    # 固定后修改测试集文件：快照内容与身份不受影响
    (tmp_path / "testsets" / "ts.json").write_text(
        json.dumps(
            {
                "testset_id": "ts-1",
                "version": "v9-篡改",
                "samples": [make_sample("s1", "篡改后的查询", ["转账"])],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    assert snapshot.testsets[0].testset.samples[0].query == "原始查询"
    assert snapshot.testsets[0].version == "v9"
    rebuilt = await build_snapshot(validate_evaluation_task(task), tmp_path)
    assert rebuilt.snapshot_id != snapshot.snapshot_id, "内容变化必须形成新的快照身份"


async def test_ver_003_version_defaults_to_content_digest(tmp_path):
    """VER-003：未声明版本时以内容摘要作为测试集版本身份。"""
    catalog = write_catalog(tmp_path)
    locator = write_testset(
        tmp_path,
        "ts.json",
        [make_sample("s1", "q", ["账单查询"])],
        testset_id="ts-1",
        version=None,
    )
    task = make_task_input(ENDPOINT, [locator], catalog)
    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
    assert snapshot.testsets[0].version.startswith("sha256:")


async def test_formal_csv_intent_catalog_is_normalized(tmp_path):
    """正式 Ingestion CSV 清单可直接进入 Evaluation 输入快照。"""
    catalog_path = tmp_path / "requirements" / "intents.csv"
    catalog_path.parent.mkdir(parents=True)
    catalog_path.write_text(
        "intent_name,intent_description,layer\n财富,财富业务顶层入口,财富\n贷款计算器,贷款额度与月供测算,贷款\n",
        encoding="utf-8",
    )
    testset = write_testset(
        tmp_path,
        "ts.json",
        [make_sample("s1", "我要看财富服务", ["财富"])],
        testset_id="ts-1",
    )
    task = make_task_input(ENDPOINT, [testset], "requirements/intents.csv")

    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)

    intents = snapshot.intent_catalog.intents
    assert [intent.name for intent in intents] == ["财富", "贷款计算器"]
    assert intents[0].description == "财富业务顶层入口"
    assert intents[0].boundary == "财富"


async def test_ver_003_rules_with_noncomputable_metric_rejected(tmp_path):
    """VER-003：引用本次不可计算指标的验收规则被拒绝。"""
    catalog = write_catalog(tmp_path)
    locator = write_testset(tmp_path, "ts.json", [make_sample("s1", "q", ["账单查询"])], testset_id="ts-1")
    rules = {
        "version": "r1",
        "logic": "all",
        "conditions": [{"testset_id": "ts-1", "metric": "bleu", "operator": ">=", "threshold": 0.5}],
    }
    task = make_task_input(ENDPOINT, [locator], catalog, acceptance_rules=rules)
    validated = validate_evaluation_task(task)
    with pytest.raises(EvaluationInputError) as excinfo:
        await build_snapshot(validated, tmp_path)
    fields = _fields(excinfo.value)
    assert "metric" in fields and "bleu" in fields


async def test_ver_003_rules_referencing_foreign_testset_rejected(tmp_path):
    """VER-003：规则引用的测试集必须属于本次任务。"""
    catalog = write_catalog(tmp_path)
    locator = write_testset(tmp_path, "ts.json", [make_sample("s1", "q", ["账单查询"])], testset_id="ts-1")
    rules = {
        "version": "r1",
        "conditions": [{"testset_id": "other-ts", "metric": "accuracy", "operator": ">=", "threshold": 0.5}],
    }
    task = make_task_input(ENDPOINT, [locator], catalog, acceptance_rules=rules)
    validated = validate_evaluation_task(task)
    with pytest.raises(EvaluationInputError) as excinfo:
        await build_snapshot(validated, tmp_path)
    assert "testset_id" in _fields(excinfo.value)


# ------------------------------------------------------------------ VER-004


@pytest.mark.parametrize(
    "locator",
    ["C:/abs/path/ts.json", "C:\\abs\\path\\ts.json", "/etc/passwd", "../escape.json"],
)
def test_ver_004_absolute_or_escaping_paths_rejected(tmp_path, locator):
    """VER-004：输入包含服务端绝对路径（或越界路径）时被拒绝。"""
    catalog = write_catalog(tmp_path)
    task = make_task_input(ENDPOINT, [locator], catalog)
    with pytest.raises(EvaluationInputError) as excinfo:
        validate_evaluation_task(task)
    assert excinfo.value.items


def test_ver_004_rpc_envelope_rejected(tmp_path):
    """VER-004：`{operation, payload}` RPC 信封输入被拒绝。"""
    catalog = write_catalog(tmp_path)
    testset = write_testset(tmp_path, "ts.json", [make_sample("s1", "q", ["账单查询"])])
    envelope = {
        "operation": "run_evaluation",
        "payload": make_task_input(ENDPOINT, [testset], catalog),
    }
    with pytest.raises(EvaluationInputError) as excinfo:
        validate_evaluation_task(envelope)
    assert excinfo.value.detail.code == "evaluation.input.rpc_envelope"
