"""FEAT-001 T005：审核资产输出门禁回归。

覆盖 VER-018（未知/未审核/绑定外引用拒绝）、VER-019（反样本矩阵未经审核
输出数为 0，每个拒绝有原因码）、VER-020（成功输出仅结构化依据，无隐藏推理
与敏感信息）。
"""

from __future__ import annotations

import re

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.errors import (
    OUT_OF_MANIFEST, VAR_MISSING, VAR_UNKNOWN,
    DialogueGovernanceError,
)
from dialogue_management_builder.gate import (
    GateRequest, gate_output, gate_output_checked,
)
from dialogue_management_builder.models import CallFlow
from dialogue_management_builder.release import RunManager
from dialogue_management_builder.store import VersionedStore

SAMPLE_FILES = {
    "cluster": "clusters.json", "template": "templates.json",
    "script": "scripts.json", "voice": "voices.json",
    "node": "nodes.json", "flow": "flows.json",
}


def build_manager(tmp_path):
    store = VersionedStore(tmp_path / "store")
    for kind, filename in SAMPLE_FILES.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    manager = RunManager(store)
    flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
    binding = manager.bind("run-001", flow)
    return store, manager, binding


def gate_request(node_id="ND-COMPLAINT", node_v=1,
                 script_id="SK-CMP-001", script_v=1,
                 variables=None, basis="投诉倾向→受控安抚",
                 run_id="run-001") -> GateRequest:
    return GateRequest.model_validate({
        "run_id": run_id,
        "node_ref": {"node_id": node_id, "version": node_v},
        "script_ref": {"asset_id": script_id, "version": script_v,
                       "kind": "script"},
        "variables": variables or {},
        "basis": basis,
    })


class TestGatePositive:
    """TEST-015：正样本 → 可审计输出记录（五层版本 + 结构化依据）。"""

    @staticmethod
    def test_released_record_is_auditable(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        record = gate_output(manager, gate_request(
            variables={"callback_hours": 4}))
        assert record.flow_id == "FL-COLLECT" and record.flow_version == 1
        assert (record.node_id, record.node_version) == ("ND-COMPLAINT", 1)
        assert (record.script_id, record.script_version) == ("SK-CMP-001", 1)
        assert record.voice_id == "V-CMP-001"
        assert "4小时" in record.rendered_text
        assert record.basis == "投诉倾向→受控安抚"


class TestGateNegativeMatrix:
    """TEST-016：反样本矩阵——全部拒绝、零可播放输出、原因码可审计。"""

    @staticmethod
    def test_matrix(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        cases = [
            ("绑定外话术", gate_request(script_id="SK-CLAR-002",
                                        script_v=1), OUT_OF_MANIFEST),
            ("未知节点", gate_request(node_id="ND-GHOST"), OUT_OF_MANIFEST),
            ("话术不属于该节点", gate_request(
                node_id="ND-COMPLAINT", script_id="SK-REM-001",
                script_v=1, variables={"customer_name": "客户甲"}),
             OUT_OF_MANIFEST),
            ("变量缺失", gate_request(variables={}), VAR_MISSING),
            ("未声明变量", gate_request(
                variables={"callback_hours": 4, "bonus": "x"}), VAR_UNKNOWN),
        ]
        denied = 0
        playable = 0
        for name, request, expected_code in cases:
            result = gate_output_checked(manager, request)
            assert result["outcome"] == "denied", name
            denial = result["denial"]
            assert denial["code"] == expected_code, name
            assert denial["message"], name
            assert "rendered_text" not in result, \
                f"{name}：拒绝结果不得携带可播放文本"
            denied += 1
            _ = denial
        assert denied == len(cases)
        assert playable == 0

    @staticmethod
    def test_draft_script_never_reaches_output(tmp_path):
        """草稿话术（SK-CLAR-002）在绑定外，门禁必须拒绝且零输出。"""
        store, manager, binding = build_manager(tmp_path)
        result = gate_output_checked(manager, gate_request(
            node_id="ND-REMIND", script_id="SK-CLAR-002", script_v=1))
        assert result["outcome"] == "denied"
        assert result["denial"]["code"] == OUT_OF_MANIFEST
        assert "rendered_text" not in result

    @staticmethod
    def test_retired_script_rejected(tmp_path):
        """已停用话术（绑定内被置为 retired）被门禁拒绝。"""
        store, manager, binding = build_manager(tmp_path)
        store.get("script", "SK-CMP-001", 1)["status"] = "retired"
        with pytest.raises(DialogueGovernanceError) as excinfo:
            gate_output(manager, gate_request(variables={"callback_hours": 4}))
        assert excinfo.value.code == "RETIRED"


class TestOutputHygiene:
    """TEST-017：成功输出只含结构化依据，无隐藏推理与敏感信息。"""

    @staticmethod
    def test_output_record_fields_are_structural(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        record = gate_output(manager, gate_request(
            variables={"callback_hours": 4}))
        blob = record.model_dump_json()
        assert "隐藏推理" not in blob
        assert not re.search(r"[A-Za-z]:\\\\", blob), "不得包含宿主绝对路径"
        assert not re.search(r"(?i)(api[_-]?key|password|secret)", blob)
        assert record.basis == "投诉倾向→受控安抚"
