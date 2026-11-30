"""Build a read-only Intent tree and report deterministic structure issues."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from typing import TypeVar

from ..models import IntentRecord
from ..principles import LayerPrinciples

KeyT = TypeVar("KeyT")
ValueT = TypeVar("ValueT")


def _required_value(
    mapping: Mapping[KeyT, ValueT],
    key: KeyT,
    *,
    context: str,
) -> ValueT:
    try:
        return mapping[key]
    except KeyError as exc:
        raise ValueError(f"missing required {context}: {key}") from exc


@dataclass(frozen=True, slots=True)
class StructureFinding:
    """One deterministic problem tied to an Intent and its original path."""

    code: str
    intent_name: str
    layer: str
    requirement: str
    evidence: str


@dataclass(frozen=True, slots=True)
class LayerNode:
    """One explicit Intent node in the reconstructed read-only tree."""

    intent_name: str
    layer: str
    depth: int
    children: tuple[LayerNode, ...] = ()


@dataclass(frozen=True, slots=True)
class LayerTreeSummary:
    """Observable structural facts; the implicit task root is not an Intent."""

    implicit_root: bool
    root_paths: tuple[str, ...]
    node_count: int
    nodes_by_level: tuple[int, ...]


@dataclass(frozen=True, slots=True)
class StructureCheckResult:
    """The baseline, tree summary, findings, and stable pass/fail conclusion."""

    principles: LayerPrinciples
    roots: tuple[LayerNode, ...]
    summary: LayerTreeSummary
    findings: tuple[StructureFinding, ...]

    @property
    def passed(self) -> bool:
        return not self.findings


def check_intent_structure(
    intents: list[IntentRecord] | tuple[IntentRecord, ...],
    principles: LayerPrinciples,
) -> StructureCheckResult:
    """Check path syntax, depth, explicit parents, and same-name placement."""

    findings: list[StructureFinding] = []
    paths: dict[str, IntentRecord] = {}
    parsed_paths: dict[str, tuple[str, ...]] = {}
    name_paths: dict[str, set[str]] = {}

    for intent in intents:
        name_paths.setdefault(intent.intent_name, set()).add(intent.layer)
        parts = tuple(segment.strip() for segment in intent.layer.split("."))
        if any(not segment for segment in parts):
            findings.append(
                StructureFinding(
                    code="empty_path_segment",
                    intent_name=intent.intent_name,
                    layer=intent.layer,
                    requirement="layer 路径的每一段都必须非空",
                    evidence=f"原始路径包含空段：{intent.layer}",
                )
            )
            continue
        if len(parts) > principles.depth:
            findings.append(
                StructureFinding(
                    code="path_too_deep",
                    intent_name=intent.intent_name,
                    layer=intent.layer,
                    requirement=f"路径深度不得超过 {principles.depth} 层",
                    evidence=f"实际深度为 {len(parts)}",
                )
            )
        if intent.layer in paths:
            existing = paths[intent.layer]
            findings.append(
                StructureFinding(
                    code="duplicate_layer_path",
                    intent_name=intent.intent_name,
                    layer=intent.layer,
                    requirement="每个完整 Layer 路径只能对应一个 Intent",
                    evidence=(f"该路径同时对应 {existing.intent_name!r} 和 {intent.intent_name!r}"),
                )
            )
            continue
        parsed_paths[intent.layer] = parts
        paths[intent.layer] = intent

    for intent_name, locations in name_paths.items():
        if len(locations) > 1:
            ordered = tuple(sorted(locations))
            for layer in ordered:
                findings.append(
                    StructureFinding(
                        code="same_intent_multiple_paths",
                        intent_name=intent_name,
                        layer=layer,
                        requirement="同名 Intent 只能位于一个 Layer 路径",
                        evidence=f"同名 Intent 出现在：{', '.join(ordered)}",
                    )
                )

    for layer, parts in parsed_paths.items():
        if len(parts) <= 1:
            continue
        parent_path = ".".join(parts[:-1])
        if parent_path not in paths:
            intent = paths[layer]
            findings.append(
                StructureFinding(
                    code="missing_parent",
                    intent_name=intent.intent_name,
                    layer=layer,
                    requirement="非第一层 Intent 必须存在对应的父路径 Intent",
                    evidence=f"缺少父路径：{parent_path}",
                )
            )

    roots = _build_roots(paths, parsed_paths)
    node_counts: list[int] = []
    for level in range(1, principles.depth + 1):
        count = 0
        for parts in parsed_paths.values():
            if len(parts) == level:
                count += 1
        node_counts.append(count)
    summary = LayerTreeSummary(
        implicit_root=True,
        root_paths=tuple(node.layer for node in roots),
        node_count=len(parsed_paths),
        nodes_by_level=tuple(node_counts),
    )
    return StructureCheckResult(
        principles=principles,
        roots=roots,
        summary=summary,
        findings=tuple(
            sorted(
                findings,
                key=lambda finding: (
                    finding.code,
                    finding.layer,
                    finding.intent_name,
                ),
            )
        ),
    )


def _build_roots(
    paths: dict[str, IntentRecord],
    parsed_paths: dict[str, tuple[str, ...]],
) -> tuple[LayerNode, ...]:
    children: dict[str, list[str]] = {path: [] for path in parsed_paths}
    for path, parts in parsed_paths.items():
        if len(parts) > 1:
            parent = ".".join(parts[:-1])
            if parent in children:
                children[parent].append(path)

    def build(path: str) -> LayerNode:
        intent = _required_value(paths, path, context="Intent path")
        child_paths = sorted(_required_value(children, path, context="Intent child path"))
        child_nodes: list[LayerNode] = []
        for child in child_paths:
            child_nodes.append(build(child))
        return LayerNode(
            intent_name=intent.intent_name,
            layer=path,
            depth=len(_required_value(parsed_paths, path, context="parsed Intent path")),
            children=tuple(child_nodes),
        )

    roots: list[LayerNode] = []
    for path, parts in sorted(parsed_paths.items()):
        if len(parts) == 1:
            roots.append(build(path))
    return tuple(roots)
