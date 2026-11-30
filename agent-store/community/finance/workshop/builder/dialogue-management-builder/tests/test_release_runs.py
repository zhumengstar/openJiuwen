"""FEAT-001 T004：发布闭包、运行绑定与确定性解析回归。

覆盖 VER-012（只有完整 approved 闭包可发布）、VER-013（运行绑定五层追溯）、
VER-014（运行开始后新版本/默认切换不影响绑定，重放一致）、
VER-015（绑定依赖缺失/损坏失败关闭，不回退最新版本）。
"""

from __future__ import annotations

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.catalog import DefaultFlowDirectory
from dialogue_management_builder.errors import (
    OUT_OF_MANIFEST, RESOLUTION_FAILED, UNKNOWN_REF, DialogueGovernanceError,
)
from dialogue_management_builder.models import (
    AssetRef, CallFlow, NodeRef, ReusableNode, ScriptAsset,
)
from dialogue_management_builder.release import RunManager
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


def build_manager(tmp_path):
    store = build_store(tmp_path)
    manager = RunManager(store)
    flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
    binding = manager.bind("run-001", flow)
    return store, manager, binding


class TestPublishAndBind:
    """TEST-011：只有完整 approved 闭包可发布并绑定。"""

    @staticmethod
    def test_bind_approved_flow(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        assert binding.flow_ref.flow_id == "FL-COLLECT"
        assert binding.manifest.flow_ref.version == 1
        assert binding.manifest.content_sha256

    @staticmethod
    def test_draft_dependency_blocks_freeze(tmp_path):
        store = build_store(tmp_path)
        node = ReusableNode.model_validate(store.get("node", "ND-REMIND", 1))
        draft = store.get("script", "SK-CLAR-002", 1)  # draft 话术
        bad_node = node.model_copy(update={
            "version": 2, "content_sha256": "",
            "asset_refs": node.asset_refs + [
                {"asset_id": draft["script_id"],
                 "version": draft["version"], "kind": "script"}]})
        store.register("node", bad_node)
        flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
        flow = flow.model_copy(deep=True)
        flow.stages[0] = flow.stages[0].model_copy(update={
            "node_ref": NodeRef(node_id="ND-REMIND", version=2)})
        manager = RunManager(store)
        with pytest.raises(DialogueGovernanceError) as excinfo:
            manager.bind("run-bad", flow)
        assert excinfo.value.code == PUBLISH_VALIDATION_FAILED_CODE


class TestTraceabilityAndPinning:
    """TEST-012/013：五层版本追溯；绑定后新版本/默认切换不影响运行。"""

    @staticmethod
    def test_resolution_trace_has_five_layers(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        node = manager.resolve_node(
            binding, NodeRef(node_id="ND-COMPLAINT", version=1))
        script = manager.resolve_script(
            binding, AssetRef(asset_id="SK-CMP-001", version=1))
        voice = manager.resolve_voice(binding, script)
        trace = {
            "flow": binding.flow_ref, "node": (node.node_id, node.version),
            "script": (script.script_id, script.version),
            "voice": (voice.voice_id, voice.version),
            "text": script.text,
        }
        assert trace["flow"].flow_id == "FL-COLLECT"
        assert trace["script"] == ("SK-CMP-001", 1)
        assert trace["voice"] == ("V-CMP-001", 1)
        assert "非常抱歉给您带来了不好的体验" in trace["text"]

    @staticmethod
    def test_new_version_and_default_switch_do_not_change_run(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        before = manager.resolve_script(
            binding, AssetRef(asset_id="SK-CMP-001", version=1)).text

        # 运行开始后：节点出 v2、流程出 v2、默认版本切到 v2
        node = ReusableNode.model_validate(store.get("node", "ND-COMPLAINT", 1))
        store.register("node", node.model_copy(update={
            "version": 2, "content_sha256": ""}))
        old_flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
        stages = [s.model_copy(update={
            "node_ref": NodeRef(node_id=s.node_ref.node_id, version=2)})
            if s.node_ref.node_id == "ND-COMPLAINT" else s
            for s in old_flow.stages]
        store.register("flow", old_flow.model_copy(update={
            "version": 2, "stages": stages, "content_sha256": ""}))
        directory = DefaultFlowDirectory(store)
        directory.set_default(CallFlow.model_validate(
            store.get("flow", "FL-COLLECT", 2)))

        after = manager.resolve_script(
            binding, AssetRef(asset_id="SK-CMP-001", version=1)).text
        assert before == after, "进行中运行必须沿原 Manifest 解析"

        # 按 Manifest 重放：新建 manager 加载同一持久化 Manifest，解析一致
        replay_manager = RunManager(store)
        replay_binding = replay_manager.bind("replay", CallFlow.model_validate(
            store.get("flow", "FL-COLLECT", 1)))
        assert replay_manager.resolve_script(
            replay_binding,
            AssetRef(asset_id="SK-CMP-001", version=1)).text == before


class TestFailClosed:
    """TEST-014：绑定依赖缺失/损坏失败关闭，不回退最新版本。"""

    @staticmethod
    def test_out_of_manifest_reference_rejected(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        with pytest.raises(DialogueGovernanceError) as excinfo:
            manager.resolve_script(
                binding, AssetRef(asset_id="SK-CLAR-002", version=1))
        assert excinfo.value.code == OUT_OF_MANIFEST

    @staticmethod
    def test_missing_dependency_fails_closed(tmp_path, monkeypatch):
        store, manager, binding = build_manager(tmp_path)
        # 模拟公开读取接口返回指定版本缺失，保持存储封装。
        original_get = store.get

        def missing_script(kind, entity_id, version):
            if (kind, entity_id, version) == ("script", "SK-CMP-001", 1):
                raise DialogueGovernanceError(UNKNOWN_REF, "模拟依赖缺失")
            return original_get(kind, entity_id, version)

        monkeypatch.setattr(store, "get", missing_script)
        with pytest.raises(DialogueGovernanceError) as excinfo:
            manager.resolve_script(
                binding, AssetRef(asset_id="SK-CMP-001", version=1))
        assert excinfo.value.code == RESOLUTION_FAILED
        # 不回退最新版本：即使存在更高版本也不允许顶替
        store.register("script", ScriptAsset.model_validate({
            "script_id": "SK-CMP-001", "version": 2,
            "cluster_id": "CL-COMPLAINT", "action": "handle_complaint",
            "status": "approved", "text": "最新版本的替代文本",
            "data_marker": "synthetic"}))
        with pytest.raises(DialogueGovernanceError) as excinfo:
            manager.resolve_script(
                binding, AssetRef(asset_id="SK-CMP-001", version=1))
        assert excinfo.value.code == RESOLUTION_FAILED

    @staticmethod
    def test_corrupted_dependency_fails_closed(tmp_path):
        store, manager, binding = build_manager(tmp_path)
        # 通过公开读取接口模拟内容损坏，摘要保持不变。
        store.get("script", "SK-CMP-001", 1)["text"] = "被篡改的未审核文本"
        with pytest.raises(DialogueGovernanceError) as excinfo:
            manager.resolve_script(
                binding, AssetRef(asset_id="SK-CMP-001", version=1))
        assert excinfo.value.code == RESOLUTION_FAILED


PUBLISH_VALIDATION_FAILED_CODE = "PUBLISH_VALIDATION_FAILED"
