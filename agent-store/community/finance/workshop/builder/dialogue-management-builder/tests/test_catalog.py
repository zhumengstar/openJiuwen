"""FEAT-001 T003：节点/流程目录回归。

覆盖 VER-006~011（节点/流程版本化与引用语义）与 VER-016/017（比较与回滚）。
"""

from __future__ import annotations

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.catalog import (
    DefaultFlowDirectory, collect_flow_problems, diff_flow_versions,
    diff_node_versions, publish_flow,
)
from dialogue_management_builder.errors import (
    DialogueGovernanceError, PUBLISH_VALIDATION_FAILED,
)
from dialogue_management_builder.models import (
    CallFlow, ReusableNode, StageBinding,
)
from dialogue_management_builder.store import VersionedStore

SAMPLE_FILES = {
    "cluster": "clusters.json", "template": "templates.json",
    "script": "scripts.json", "voice": "voices.json",
    "node": "nodes.json", "flow": "flows.json",
}


def build_store(tmp_path) -> VersionedStore:
    store = VersionedStore(tmp_path / "store")
    for kind, filename in SAMPLE_FILES.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    return store


def get_flow(store, flow_id, version=1) -> CallFlow:
    return CallFlow.model_validate(store.get("flow", flow_id, version))


class TestNodeVersions:
    """TEST-006/007：节点版本化、不可变、跨流程复用。"""

    @staticmethod
    def test_published_node_immutable_new_version_required(tmp_path):
        store = build_store(tmp_path)
        node = ReusableNode.model_validate(store.get("node", "ND-REMIND", 1))
        changed = node.model_copy(update={"purpose": "改造后的用途"})
        with pytest.raises(DialogueGovernanceError) as excinfo:
            store.register("node", changed)  # 同版本重登记被拒
        assert excinfo.value.code == "IMMUTABLE_VIOLATION"
        new_version = changed.model_copy(update={"version": 2,
                                                 "content_sha256": ""})
        store.register("node", new_version)
        old = store.get("node", "ND-REMIND", 1)
        assert old["purpose"] == "还款提醒主阶段：提醒欠款并处理常见回应"

    @staticmethod
    def test_two_flows_share_one_node_version(tmp_path):
        store = build_store(tmp_path)
        collect = get_flow(store, "FL-COLLECT")
        marketing = get_flow(store, "FL-MARKETING")
        collect_refs = {(s.node_ref.node_id, s.node_ref.version)
                        for s in collect.stages}
        marketing_refs = {(s.node_ref.node_id, s.node_ref.version)
                          for s in marketing.stages}
        shared = collect_refs & marketing_refs
        assert {("ND-COMPLAINT", 1), ("ND-NOT-OWNER", 1)} <= shared
        # 引用不复制：两个流程解析到同一份节点记录
        a = store.get("node", "ND-COMPLAINT", 1)
        b = store.get("node", "ND-COMPLAINT", 1)
        assert a == b


class TestFlowValidationAndPublish:
    """TEST-008/009：发布前提校验与版本演进语义。"""

    @staticmethod
    def test_publish_sample_flows_ok(tmp_path):
        store = build_store(tmp_path)
        manifest = publish_flow(store, get_flow(store, "FL-COLLECT"))
        assert manifest.flow_ref.flow_id == "FL-COLLECT"
        assert {n.node_id for n in manifest.node_refs} == {
            "ND-REMIND", "ND-COMPLAINT", "ND-NOT-OWNER", "ND-HANGUP",
            "ND-VOICEMAIL", "ND-WRONG-NUMBER", "ND-ID-UNCONFIRMED"}
        assert manifest.content_sha256

    @staticmethod
    def test_missing_node_reference_rejected(tmp_path):
        store = build_store(tmp_path)
        flow = get_flow(store, "FL-COLLECT").model_copy(deep=True)
        flow.stages.append(StageBinding(
            stage="ghost", node_ref={"node_id": "ND-GHOST", "version": 1}))
        problems = collect_flow_problems(store, flow)
        assert any(p.code == "UNKNOWN_REF" for p in problems)
        with pytest.raises(DialogueGovernanceError) as excinfo:
            publish_flow(store, flow)
        assert excinfo.value.code == PUBLISH_VALIDATION_FAILED

    @staticmethod
    def test_not_approved_reference_rejected(tmp_path):
        store = build_store(tmp_path)
        draft_script = store.get("script", "SK-CLAR-002", 1)  # draft 话术
        node = ReusableNode.model_validate(store.get("node", "ND-REMIND", 1))
        node = node.model_copy(update={"asset_refs": node.asset_refs + [
            {"asset_id": draft_script["script_id"],
             "version": draft_script["version"], "kind": "script"}]})
        store.register("node", node.model_copy(update={
            "version": 2, "content_sha256": ""}))
        flow = get_flow(store, "FL-COLLECT").model_copy(deep=True)
        flow.stages[0] = StageBinding(stage="remind",
                                      node_ref={"node_id": "ND-REMIND",
                                                "version": 2})
        problems = collect_flow_problems(store, flow)
        assert any(p.code == "NOT_APPROVED" for p in problems)

    @staticmethod
    def test_node_new_version_requires_new_flow_version(tmp_path):
        store = build_store(tmp_path)
        node = ReusableNode.model_validate(store.get("node", "ND-REMIND", 1))
        store.register("node", node.model_copy(update={
            "version": 2, "purpose": "升级后的还款提醒",
            "content_sha256": ""}))
        old_flow = get_flow(store, "FL-COLLECT", 1)
        # 旧流程版本继续解析到原节点版本（v1）
        problems = collect_flow_problems(store, old_flow)
        assert problems == []
        old_node = store.get("node", "ND-REMIND", 1)
        assert old_node["purpose"] == "还款提醒主阶段：提醒欠款并处理常见回应"


class TestDiffAndRollback:
    """TEST-010：结构化 diff 与默认版本回滚。"""

    @staticmethod
    def test_node_version_diff(tmp_path):
        store = build_store(tmp_path)
        node = ReusableNode.model_validate(store.get("node", "ND-REMIND", 1))
        store.register("node", node.model_copy(update={
            "version": 2, "purpose": "升级后的还款提醒",
            "actions": node.actions + ["end_call"],
            "content_sha256": ""}))
        diff = diff_node_versions(store, "ND-REMIND", 1, 2)
        assert {"field": "purpose", "from": "还款提醒主阶段：提醒欠款并处理常见回应",
                "to": "升级后的还款提醒"} in diff["changed"]
        assert {"field": "actions", "from": ["remind", "clarify"],
                "to": ["remind", "clarify", "end_call"]} in diff["changed"]
        assert diff["added"] == [] and diff["removed"] == []

    @staticmethod
    def test_flow_version_diff(tmp_path):
        store = build_store(tmp_path)
        node = ReusableNode.model_validate(store.get("node", "ND-REMIND", 1))
        store.register("node", node.model_copy(update={
            "version": 2, "content_sha256": ""}))
        old_flow = get_flow(store, "FL-COLLECT", 1)
        stages = [StageBinding(stage=s.stage, node_ref=s.node_ref)
                  for s in old_flow.stages]
        stages[0] = StageBinding(stage="remind",
                                 node_ref={"node_id": "ND-REMIND", "version": 2})
        new_flow = old_flow.model_copy(update={"version": 2, "stages": stages,
                                               "content_sha256": ""})
        store.register("flow", new_flow)
        diff = diff_flow_versions(store, "FL-COLLECT", 1, 2)
        assert diff["added"] == [] and diff["removed"] == []
        assert diff["changed"] == [{
            "stage": "remind",
            "from": {"node_id": "ND-REMIND", "version": 1},
            "to": {"node_id": "ND-REMIND", "version": 2}}]

    @staticmethod
    def test_rollback_only_switches_default(tmp_path):
        store = build_store(tmp_path)
        directory = DefaultFlowDirectory(store)
        v1 = get_flow(store, "FL-COLLECT", 1)
        directory.set_default(v1)
        assert directory.get_default("FL-COLLECT") == 1
        node = ReusableNode.model_validate(store.get("node", "ND-REMIND", 1))
        store.register("node", node.model_copy(update={
            "version": 2, "content_sha256": ""}))
        stages = [StageBinding(stage=s.stage, node_ref=s.node_ref)
                  for s in v1.stages]
        stages[0] = StageBinding(stage="remind",
                                 node_ref={"node_id": "ND-REMIND", "version": 2})
        new_flow = v1.model_copy(update={"version": 2, "stages": stages,
                                         "content_sha256": ""})
        store.register("flow", new_flow)
        directory.set_default(get_flow(store, "FL-COLLECT", 2))
        assert directory.get_default("FL-COLLECT") == 2
        # 回滚到历史版本：旧版本记录仍在，切换只影响后续运行默认
        directory.set_default(get_flow(store, "FL-COLLECT", 1))
        assert directory.get_default("FL-COLLECT") == 1
        assert store.get("flow", "FL-COLLECT", 2)["version"] == 2

    @staticmethod
    def test_non_runnable_flow_cannot_be_default(tmp_path):
        store = build_store(tmp_path)
        ghost_flow = get_flow(store, "FL-COLLECT").model_copy(deep=True)
        ghost_flow.stages.append(StageBinding(
            stage="ghost", node_ref={"node_id": "ND-GHOST", "version": 1}))
        directory = DefaultFlowDirectory(store)
        with pytest.raises(DialogueGovernanceError):
            directory.set_default(ghost_flow)
