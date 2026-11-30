"""发布依赖闭包、运行绑定与确定性解析（FEAT-001 US-005）。

- 发布：依赖闭包完整且全部 approved 才能固化不可变 DependencyManifest；
- 运行绑定：运行创建时固定唯一流程版本与完整 Manifest；此后一切解析只沿
  Manifest 的精确版本进行，新版本发布或默认版本切换都不改变进行中运行；
- 失败关闭：绑定依赖缺失、损坏或无法完整解析时返回稳定错误码
  （RESOLUTION_FAILED），绝不自动改用任何最新版本。
"""

from __future__ import annotations

import json
from dataclasses import dataclass

from .catalog import publish_flow
from .errors import (
    NOT_APPROVED, OUT_OF_MANIFEST, RESOLUTION_FAILED, RETIRED,
    DialogueGovernanceError,
)
from .models import (
    AssetRef, AssetStatus, CallFlow, DependencyManifest, FlowRef, NodeRef,
    ReusableNode, ScriptAsset, VoiceAsset,
)
from .render import resolve_voice, verified_asset
from .store import VersionedStore


@dataclass
class RunBinding:
    """一次运行的不可变绑定：运行 ID + 流程版本 + 完整依赖 Manifest。"""

    run_id: str
    flow_ref: FlowRef
    manifest: DependencyManifest


class RunManager:
    """运行绑定与沿 Manifest 的解析入口。"""

    def __init__(self, store: VersionedStore) -> None:
        self._store = store
        self._manifests: dict[str, DependencyManifest] = {}
        self._runs: dict[str, RunBinding] = {}
        self._load_manifests()

    @property
    def store(self) -> VersionedStore:
        """只读存储视图（渲染/语音解析使用）。"""
        return self._store

    # -- 发布与绑定 ----------------------------------------------------------

    def freeze(self, flow: CallFlow) -> DependencyManifest:
        """发布校验并固化流程版本的依赖快照（幂等：同内容同 sha）。"""
        manifest = publish_flow(self._store, flow)
        self._manifests[manifest.content_sha256] = manifest
        self._persist_manifests()
        return manifest

    def bind(self, run_id: str, flow: CallFlow) -> RunBinding:
        """创建运行：绑定唯一流程版本与完整依赖 Manifest。"""
        manifest = self.freeze(flow)
        binding = RunBinding(run_id=run_id, flow_ref=manifest.flow_ref,
                             manifest=manifest)
        self._runs[run_id] = binding
        return binding

    def binding(self, run_id: str) -> RunBinding:
        if run_id not in self._runs:
            raise DialogueGovernanceError(
                RESOLUTION_FAILED, f"运行 {run_id} 不存在")
        return self._runs[run_id]

    # -- 沿 Manifest 解析 ----------------------------------------------------

    def resolve_node(self, binding: RunBinding, node_ref: NodeRef) -> ReusableNode:
        if not self._pinned(binding.manifest.node_refs,
                            node_ref.node_id, node_ref.version):
            raise DialogueGovernanceError(
                OUT_OF_MANIFEST,
                f"节点 {node_ref.node_id} v{node_ref.version} 不在运行 "
                f"{binding.run_id} 的依赖快照内")
        record = self._verified("node", node_ref.node_id, node_ref.version)
        node = ReusableNode.model_validate(record)
        if node.status == AssetStatus.RETIRED:
            raise DialogueGovernanceError(RETIRED, f"节点 {node.node_id} v{node.version} 已停用")
        if node.status != AssetStatus.APPROVED:
            raise DialogueGovernanceError(NOT_APPROVED, f"节点 {node.node_id} v{node.version} 未经审核")
        return node

    def resolve_script(self, binding: RunBinding, asset_ref: AssetRef) -> ScriptAsset:
        record = self._bound_asset(binding, "script", asset_ref.asset_id, asset_ref.version)
        script = ScriptAsset.model_validate(record)
        if script.status == AssetStatus.RETIRED:
            raise DialogueGovernanceError(
                RETIRED,
                f"话术 {script.script_id} v{script.version} 已停用")
        if script.status != AssetStatus.APPROVED:
            raise DialogueGovernanceError(
                NOT_APPROVED,
                f"话术 {script.script_id} v{script.version} 状态为 "
                f"{script.status.value}，未经审核")
        if script.template_ref is not None:
            self._bound_asset(binding, "template", script.template_ref.asset_id,
                              script.template_ref.version)
        if script.voice is not None:
            self._bound_asset(binding, "voice", script.voice.voice_id, script.voice.version)
        return script

    def resolve_voice(self, binding: RunBinding, script: ScriptAsset) -> VoiceAsset:
        if script.voice is not None:
            self._bound_asset(binding, "voice", script.voice.voice_id, script.voice.version)
        return resolve_voice(self._store, script)

    # -- 内部 ---------------------------------------------------------------

    def _bound_asset(self, binding: RunBinding, kind: str, entity_id: str,
                      version: int) -> dict:
        ref = next((item for item in binding.manifest.asset_refs
                    if (item.kind, item.asset_id, item.version) == (kind, entity_id, version)), None)
        if ref is None:
            raise DialogueGovernanceError(
                OUT_OF_MANIFEST, f"{kind}/{entity_id} v{version} 不在运行依赖快照内")
        record = self._verified(kind, entity_id, version)
        if ref.content_sha256 and ref.content_sha256 != record["content_sha256"]:
            raise DialogueGovernanceError(
                RESOLUTION_FAILED, f"绑定依赖 {kind}/{entity_id} v{version} 与发布摘要不一致")
        return record

    @staticmethod
    def _pinned(refs, entity_id: str, version: int) -> bool:
        """NodeRef/AssetRef 通用的精确版本钉住判断。"""
        for r in refs:
            rid = getattr(r, "asset_id", None) or getattr(r, "node_id", None)
            if rid == entity_id and getattr(r, "version", None) == version:
                return True
        return False

    def _verified(self, kind: str, entity_id: str, version: int) -> dict:
        """读取并完整性校验一条绑定依赖；缺失/损坏一律 RESOLUTION_FAILED。"""
        return verified_asset(self._store, kind, entity_id, version)

    def _persist_manifests(self) -> None:
        path = self._store.root / "manifests.json"
        payload = {sha: m.model_dump(exclude={"content_sha256"})
                   for sha, m in self._manifests.items()}
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(payload, ensure_ascii=False, indent=2),
                        encoding="utf-8")

    def _load_manifests(self) -> None:
        path = self._store.root / "manifests.json"
        if not path.exists():
            return
        payload = json.loads(path.read_text(encoding="utf-8"))
        for sha, item in payload.items():
            self._manifests[sha] = DependencyManifest.model_validate(
                {**item, "content_sha256": sha})
