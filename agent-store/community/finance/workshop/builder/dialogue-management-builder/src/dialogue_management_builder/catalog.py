"""节点与流程目录（FEAT-001 US-003/004/006）：登记、引用校验、比较与回滚。

- 可复用节点（投诉、非本人等）独立版本，多流程通过精确引用复用，不复制定义；
- 流程版本 = 业务阶段骨架 + 精确 NodeRef 引用；采用节点新版本必须创建新流程版本；
- 版本比较输出结构化变化；回滚只切换后续运行的默认流程版本。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional

from .errors import (
    NOT_APPROVED, PUBLISH_VALIDATION_FAILED, UNKNOWN_REF,
    DialogueGovernanceError,
)
from .models import (
    AssetRef, AssetStatus, CallFlow, DependencyManifest, FlowRef, NodeRef,
    ReusableNode, ScriptAsset,
)
from .render import verified_asset
from .store import VersionedStore


@dataclass
class Problem:
    """一条发布前提问题：code 稳定可审计，message 面向操作者。"""

    code: str
    message: str


@dataclass
class VersionDiff:
    """结构化版本差异。"""

    added: list = field(default_factory=list)
    removed: list = field(default_factory=list)
    changed: list = field(default_factory=list)

    def as_dict(self) -> dict:
        return {"added": self.added, "removed": self.removed,
                "changed": self.changed}


def resolve_asset(store: VersionedStore, ref: AssetRef) -> Optional[dict]:
    """资产引用解析：在已登记的资产种类中定位精确版本。"""
    return _lookup(store, ref.kind, ref.asset_id, ref.version)


def _collect_asset_refs(store: VersionedStore, refs: list[AssetRef],
                        collected: dict, problems: list[Problem], owner: str) -> None:
    """收集话术的模板/语音传递依赖，按种类和精确版本去重。"""
    for ref in refs:
        key = (ref.kind, ref.asset_id, ref.version)
        if key in collected:
            continue
        asset = resolve_asset(store, ref)
        if asset is None:
            problems.append(Problem(
                UNKNOWN_REF, f"节点 {owner} 引用的资产 {ref.asset_id} v{ref.version} 不存在"))
            continue
        if asset.get("status", AssetStatus.APPROVED.value) != AssetStatus.APPROVED.value:
            problems.append(Problem(NOT_APPROVED,
                                    f"资产 {ref.asset_id} v{ref.version} 未经审核"))
        try:
            verified_asset(store, ref.kind, ref.asset_id, ref.version)
        except DialogueGovernanceError as exc:
            problems.append(Problem(exc.code, exc.message))
            continue
        collected[key] = ref.model_copy(update={"content_sha256": asset["content_sha256"]})
        if ref.kind != "script":
            continue
        script = ScriptAsset.model_validate(asset)
        dependencies = []
        if script.template_ref is not None:
            dependencies.append(AssetRef(asset_id=script.template_ref.asset_id,
                                         version=script.template_ref.version, kind="template"))
        if script.voice is not None:
            dependencies.append(AssetRef(asset_id=script.voice.voice_id,
                                         version=script.voice.version, kind="voice"))
        _collect_asset_refs(store, dependencies, collected, problems, owner)


def collect_flow_problems(store: VersionedStore, flow: CallFlow) -> list[Problem]:
    """流程发布前提问题清单：引用存在、可运行（approved）、闭包完整。"""
    problems: list[Problem] = []
    if not flow.stages:
        problems.append(Problem(PUBLISH_VALIDATION_FAILED, "流程没有任何业务阶段"))
    if flow.entry_stage not in {s.stage for s in flow.stages}:
        problems.append(Problem(PUBLISH_VALIDATION_FAILED,
                                f"入口阶段 {flow.entry_stage} 不在骨架中"))
    for binding in flow.stages:
        node_record = _lookup(store, "node", binding.node_ref.node_id,
                              binding.node_ref.version)
        if node_record is None:
            problems.append(Problem(
                UNKNOWN_REF,
                f"阶段 {binding.stage} 引用的节点 "
                f"{binding.node_ref.node_id} v{binding.node_ref.version} 不存在"))
            continue
        if node_record["status"] != AssetStatus.APPROVED.value:
            problems.append(Problem(
                NOT_APPROVED,
                f"节点 {node_record['node_id']} v{node_record['version']} "
                f"状态为 {node_record['status']}，不可运行"))
        node = ReusableNode.model_validate(node_record)
        _collect_asset_refs(store, node.asset_refs, {}, problems, node.node_id)
    return problems


def _lookup(store: VersionedStore, kind: str, entity_id: str,
            version: int) -> Optional[dict]:
    try:
        return store.get(kind, entity_id, version)
    except DialogueGovernanceError as exc:
        if exc.code != UNKNOWN_REF:
            raise
        return None


def publish_flow(store: VersionedStore, flow: CallFlow) -> DependencyManifest:
    """发布流程版本：校验全部前提后固化不可变依赖快照。

    流程版本本身在登记时已入存储；这里只做发布前提校验并返回 Manifest
    （Manifest 的持久化与运行绑定由 release.py 负责）。
    """
    problems = collect_flow_problems(store, flow)
    if problems:
        raise DialogueGovernanceError(
            PUBLISH_VALIDATION_FAILED,
            "；".join(f"[{p.code}] {p.message}" for p in problems))
    node_refs = [NodeRef(node_id=s.node_ref.node_id, version=s.node_ref.version)
                 for s in flow.stages]
    collected: dict = {}
    dependency_problems: list[Problem] = []
    for binding in flow.stages:
        node = ReusableNode.model_validate(
            store.get("node", binding.node_ref.node_id, binding.node_ref.version))
        _collect_asset_refs(store, node.asset_refs, collected, dependency_problems, node.node_id)
    if dependency_problems:
        raise DialogueGovernanceError(
            PUBLISH_VALIDATION_FAILED,
            "；".join(f"[{p.code}] {p.message}" for p in dependency_problems))
    asset_refs = list(collected.values())
    asset_refs.sort(key=lambda r: (r.asset_id, r.version, r.kind))
    manifest = DependencyManifest(
        flow_ref=FlowRef(flow_id=flow.flow_id, version=flow.version),
        node_refs=sorted(node_refs, key=lambda n: (n.node_id, n.version)),
        asset_refs=asset_refs)
    return manifest.model_copy(update={
        "content_sha256": manifest.content_digest()})


class DefaultFlowDirectory:
    """后续运行的默认流程版本表（回滚的落点）。

    只记录 flow_id → version 的当前默认；不含任何运行绑定信息——运行绑定
    与历史不可变性由 release.py（FEAT-001 US-005）保证。
    """

    def __init__(self, store: VersionedStore) -> None:
        self._store = store
        self._defaults: dict[str, int] = {}

    def set_default(self, flow: CallFlow) -> None:
        """设置/回滚默认流程版本；目标必须是存在且可运行的流程版本。"""
        problems = collect_flow_problems(self._store, flow)
        if problems:
            raise DialogueGovernanceError(
                PUBLISH_VALIDATION_FAILED,
                "不可运行流程版本不能成为默认版本："
                + "；".join(f"[{p.code}] {p.message}" for p in problems))
        self._defaults[flow.flow_id] = flow.version

    def get_default(self, flow_id: str) -> Optional[int]:
        return self._defaults.get(flow_id)


def diff_node_versions(store: VersionedStore, node_id: str,
                       v1: int, v2: int) -> dict:
    """节点版本比较：用途、动作与资产引用变化（VER-016）。"""
    a = ReusableNode.model_validate(store.get("node", node_id, v1))
    b = ReusableNode.model_validate(store.get("node", node_id, v2))
    diff = VersionDiff()
    if a.purpose != b.purpose:
        diff.changed.append({"field": "purpose",
                             "from": a.purpose, "to": b.purpose})
    if a.actions != b.actions:
        diff.changed.append({"field": "actions",
                             "from": a.actions, "to": b.actions})
    old_refs = {f"{r.asset_id}@v{r.version}" for r in a.asset_refs}
    new_refs = {f"{r.asset_id}@v{r.version}" for r in b.asset_refs}
    diff.added.extend(sorted(new_refs - old_refs))
    diff.removed.extend(sorted(old_refs - new_refs))
    return diff.as_dict()


def diff_flow_versions(store: VersionedStore, flow_id: str,
                       v1: int, v2: int) -> dict:
    """流程版本比较：业务阶段骨架与节点版本引用的新增/修改/移除（VER-016）。"""
    a = CallFlow.model_validate(store.get("flow", flow_id, v1))
    b = CallFlow.model_validate(store.get("flow", flow_id, v2))
    old_map = {s.stage: s.node_ref for s in a.stages}
    new_map = {s.stage: s.node_ref for s in b.stages}
    diff = VersionDiff()
    diff.added.extend(sorted(set(new_map) - set(old_map)))
    diff.removed.extend(sorted(set(old_map) - set(new_map)))
    for stage in sorted(set(old_map) & set(new_map)):
        old_ref, new_ref = old_map[stage], new_map[stage]
        if (old_ref.node_id, old_ref.version) != (new_ref.node_id, new_ref.version):
            diff.changed.append({
                "stage": stage,
                "from": {"node_id": old_ref.node_id, "version": old_ref.version},
                "to": {"node_id": new_ref.node_id, "version": new_ref.version}})
    return diff.as_dict()
