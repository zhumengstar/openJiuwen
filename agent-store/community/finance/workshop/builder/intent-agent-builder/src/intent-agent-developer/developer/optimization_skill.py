"""Configuration-only optimization from normalized Evaluation findings."""

from __future__ import annotations

import copy
import hashlib
import json
import re
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Any, ClassVar

import yaml  # type: ignore[import-untyped]

from .assembly_skill import (
    ArtifactAssemblySkill,
    ArtifactOutput,
    AssemblyRequest,
    _resolve_artifact_root,
    _resolve_template_root,
)
from .configuration_skill import ConfigurationRequest, RouterConfigurationSkill
from .skills import SkillName, SkillResult, SkillStatus
from .trusted_context import WORKSPACE_REFERENCE_MAX_BYTES


@dataclass(frozen=True, slots=True)
class EvaluationFinding:
    issue: str
    evidence: str
    proposed_changes: Mapping[str, Any]


@dataclass(frozen=True, slots=True)
class OptimizationRequest:
    baseline_artifact: Path
    artifact_root: Path
    template_root: Path
    findings: tuple[EvaluationFinding, ...]
    user_confirmed_connection_fields: tuple[str, ...] = ()


@dataclass(frozen=True, slots=True)
class ConfigurationChange:
    path: str
    before: Any
    after: Any
    evidence: str


@dataclass(frozen=True, slots=True)
class OptimizationOutput:
    artifact: ArtifactOutput
    changes: tuple[ConfigurationChange, ...]
    unresolved_items: tuple[str, ...]
    evaluation_executed: bool = False


_CONNECTION_MARKERS = (".endpoint", ".headers", "api_base", "api_key")
_OUT_OF_SCOPE_MARKERS = (
    "embedding",
    "reranker_model",
    "algorithm",
    "source",
    "schema",
    "router.type",
    "standard_intents",
)
_WORKSPACE_EVIDENCE_PATTERN = re.compile(r"@workspace:([^\s+,，；;]+)")
_SUPPORTED_EVIDENCE_SUFFIXES = frozenset({".json", ".jsonl"})


def _baseline_hash(path: Path) -> str:
    digest = hashlib.sha256()
    for file in sorted(path.rglob("*")):
        if file.is_file():
            digest.update(str(file.relative_to(path)).encode())
            digest.update(file.read_bytes())
    return digest.hexdigest()


def _list_index(part: str, size: int, path: str) -> int:
    if not part.isdecimal():
        raise KeyError(path)
    index = int(part)
    if index >= size:
        raise KeyError(path)
    return index


def _set_path(target: dict[str, Any], path: str, value: Any) -> Any:
    parts = path.split(".")
    current: Any = target
    for part in parts[:-1]:
        if isinstance(current, dict):
            child = current.get(part)
        elif isinstance(current, list):
            child = current[_list_index(part, len(current), path)]
        else:
            raise KeyError(path)
        if not isinstance(child, (dict, list)):
            raise KeyError(path)
        current = child

    leaf = parts[-1]
    if isinstance(current, dict):
        if leaf not in current:
            raise KeyError(path)
        previous = copy.deepcopy(current[leaf])
        current[leaf] = copy.deepcopy(value)
        return previous
    if not isinstance(current, list):
        raise KeyError(path)
    index = _list_index(leaf, len(current), path)
    previous = copy.deepcopy(current[index])
    current[index] = copy.deepcopy(value)
    return previous


def _same_json_value(left: Any, right: Any) -> bool:
    try:
        return json.dumps(left, sort_keys=True) == json.dumps(right, sort_keys=True)
    except (TypeError, ValueError):
        return False


def _document_authorizes_change(document: Any, path: str, value: Any) -> bool:
    pending = [document]
    while pending:
        current = pending.pop()
        if isinstance(current, Mapping):
            proposed = current.get("proposed_changes")
            if isinstance(proposed, Mapping) and path in proposed:
                if _same_json_value(proposed[path], value):
                    return True
            if current.get("path") == path:
                for key in ("after", "value"):
                    if key in current and _same_json_value(current[key], value):
                        return True
            pending.extend(current.values())
        elif isinstance(current, list):
            pending.extend(current)
    return False


def _evidence_documents(evidence: str) -> tuple[Any, ...]:
    from .configuration_skill import _resolve_workspace_reference

    documents: list[Any] = []
    for relative in _WORKSPACE_EVIDENCE_PATTERN.findall(evidence):
        relative = relative.rstrip(")]}>\"'。.:")
        try:
            target = _resolve_workspace_reference(f"@workspace:{relative}")
            is_file = target.is_file()
            is_supported = target.suffix.lower() in _SUPPORTED_EVIDENCE_SUFFIXES
            is_within_limit = is_file and target.stat().st_size <= WORKSPACE_REFERENCE_MAX_BYTES
            if not all((is_file, is_supported, is_within_limit)):
                continue
            text = target.read_text(encoding="utf-8")
            if target.suffix.lower() == ".jsonl":
                parsed = tuple(json.loads(line) for line in text.splitlines() if line.strip())
                documents.extend(parsed)
            else:
                documents.append(json.loads(text))
        except (OSError, ValueError, RecursionError):
            continue
    return tuple(documents)


def _unauthorized_evidence_changes(
    findings: tuple[EvaluationFinding, ...],
) -> tuple[str, ...]:
    unauthorized: list[str] = []
    for finding in findings:
        if not finding.proposed_changes:
            continue
        documents = _evidence_documents(finding.evidence)
        for path, value in finding.proposed_changes.items():
            if not any(_document_authorizes_change(document, str(path), value) for document in documents):
                unauthorized.append(f"{path}: proposed value is not authorized by structured evidence")
    return tuple(unauthorized)


class ConfigurationOptimizationSkill:
    name = SkillName.OPTIMIZE
    description = "Apply evidence-backed, Schema-authorized configuration changes."
    input_schema: ClassVar[Mapping[str, Any]] = {
        "type": "object",
        "properties": {
            "baseline_artifact": {"type": "string"},
            "artifact_root": {"type": "string"},
            "template_root": {"type": "string"},
            "findings": {
                "type": "array",
                "description": (
                    "Evidence-backed findings translated into existing Schema-authorized configuration paths."
                ),
                "items": {
                    "type": "object",
                    "properties": {
                        "issue": {
                            "type": "string",
                            "description": "The observed configuration-level problem.",
                        },
                        "evidence": {
                            "type": "string",
                            "description": (
                                "One or more trusted @workspace: JSON/JSONL evidence "
                                "references. Every proposed path/value must be explicitly "
                                "authorized by a proposed_changes mapping or a path with "
                                "an after/value field."
                            ),
                        },
                        "proposed_changes": {
                            "type": "object",
                            "description": (
                                "Dotted paths of existing Router configuration fields "
                                "mapped to proposed values. Use numeric indexes for array "
                                "items, for example "
                                "knowledge_service.retrieval.routes.0.top_k. Use an empty "
                                "object when no Schema-authorized change is supported."
                            ),
                        },
                    },
                    "required": ["issue", "evidence", "proposed_changes"],
                    "additionalProperties": False,
                },
            },
            "user_confirmed_connection_fields": {
                "type": "array",
                "items": {"type": "string"},
            },
        },
        "required": ["baseline_artifact", "artifact_root", "template_root", "findings"],
        "additionalProperties": False,
    }

    def __init__(
        self,
        configuration_skill: RouterConfigurationSkill,
        assembly_skill: ArtifactAssemblySkill,
    ) -> None:
        self._configuration = configuration_skill
        self._assembly = assembly_skill

    @staticmethod
    def missing_inputs(state: Any) -> tuple[str, ...]:
        missing = []
        if getattr(state, "artifact_path", None) is None:
            missing.append("previous_artifact")
        if getattr(state, "evaluation_materials", None) is None:
            missing.append("evaluation_materials")
        return tuple(missing)

    async def invoke(self, state: Any) -> SkillResult:
        request = getattr(state, "optimization_request", None)
        if not isinstance(request, OptimizationRequest):
            return SkillResult(SkillStatus.NEEDS_INPUT, missing_inputs=("optimization_request",))
        return self.optimize(request)

    async def invoke_tool(
        self,
        *,
        baseline_artifact: str,
        artifact_root: str,
        template_root: str,
        findings: list[Mapping[str, Any]],
        user_confirmed_connection_fields: list[str] | None = None,
    ) -> SkillResult:
        try:
            normalized = tuple(
                EvaluationFinding(
                    issue=str(finding["issue"]),
                    evidence=str(finding["evidence"]),
                    proposed_changes=finding["proposed_changes"],
                )
                for finding in findings
            )
        except (KeyError, TypeError):
            return SkillResult(
                SkillStatus.ERROR,
                error="findings: invalid tool input",
            )
        unauthorized = _unauthorized_evidence_changes(normalized)
        if unauthorized:
            return SkillResult(
                SkillStatus.ERROR,
                error="optimization: proposed changes lack structured evidence",
                output={"unresolved_items": unauthorized},
            )
        try:
            request = OptimizationRequest(
                baseline_artifact=_resolve_artifact_root(baseline_artifact),
                artifact_root=_resolve_artifact_root(artifact_root),
                template_root=Path(_resolve_template_root(template_root)),
                findings=normalized,
                user_confirmed_connection_fields=tuple(user_confirmed_connection_fields or ()),
            )
        except ValueError:
            return SkillResult(
                SkillStatus.ERROR,
                error="optimization: invalid tool path",
            )
        return self.optimize(request)

    def optimize(self, request: OptimizationRequest) -> SkillResult:
        baseline = request.baseline_artifact.resolve()
        manifest_path = baseline / "artifact-manifest.yaml"
        config_path = baseline / "config" / "intent-agent.yaml"
        intents_path = baseline / "data" / "standard-intents.jsonl"
        if not all(path.is_file() for path in (manifest_path, config_path, intents_path)):
            return SkillResult(SkillStatus.ERROR, error="baseline: required artifact files missing")
        try:
            manifest = yaml.safe_load(manifest_path.read_text(encoding="utf-8"))
            public = yaml.safe_load(config_path.read_text(encoding="utf-8"))
        except (OSError, yaml.YAMLError):
            return SkillResult(SkillStatus.ERROR, error="baseline: manifest or config invalid")
        if not isinstance(manifest, Mapping) or not isinstance(public, Mapping):
            return SkillResult(SkillStatus.ERROR, error="baseline: manifest or config invalid")
        router = public.get("router")
        if not isinstance(router, Mapping) or router.get("type") != manifest.get("router_type"):
            return SkillResult(SkillStatus.ERROR, error="baseline: Router identity mismatch")
        router_config = router.get("config")
        if not isinstance(router_config, Mapping):
            return SkillResult(SkillStatus.ERROR, error="baseline: Router config invalid")

        before_hash = _baseline_hash(baseline)
        updated = copy.deepcopy(dict(router_config))
        changes: list[ConfigurationChange] = []
        unresolved: list[str] = []
        confirmed = set(request.user_confirmed_connection_fields)
        for finding in request.findings:
            if not finding.issue.strip() or not finding.evidence.strip():
                unresolved.append("evaluation finding lacks issue or evidence")
                continue
            for path, value in finding.proposed_changes.items():
                lowered = path.lower()
                if any(marker in lowered for marker in _OUT_OF_SCOPE_MARKERS):
                    unresolved.append(f"{path}: outside configuration-only capability")
                    continue
                if any(marker in lowered for marker in _CONNECTION_MARKERS) and path not in confirmed:
                    unresolved.append(f"{path}: requires explicit user connection input")
                    continue
                try:
                    previous = _set_path(updated, path, value)
                except KeyError:
                    unresolved.append(f"{path}: not an existing Schema-authorized field")
                    continue
                if previous != value:
                    changes.append(ConfigurationChange(path, previous, copy.deepcopy(value), finding.evidence))
        if not changes:
            return SkillResult(
                SkillStatus.ERROR,
                error="optimization: no authorized configuration change",
                output={"unresolved_items": tuple(unresolved)},
            )

        configured = self._configuration.generate(
            ConfigurationRequest(
                router_type=str(router["type"]),
                mode=str(public.get("mode", "")),
                standard_intents_jsonl=intents_path.read_text(encoding="utf-8"),
                supplied_config=updated,
            )
        )
        if configured.status is not SkillStatus.SUCCESS:
            return SkillResult(
                SkillStatus.ERROR,
                error="optimization: changed configuration is invalid",
                output={"validation": configured},
            )
        assembled = self._assembly.assemble(
            AssemblyRequest(
                request.template_root,
                request.artifact_root,
                configured.output,
                base_artifact_id=str(manifest.get("artifact_id")),
            )
        )
        if assembled.status is not SkillStatus.SUCCESS:
            return assembled
        if _baseline_hash(baseline) != before_hash:
            return SkillResult(SkillStatus.ERROR, error="baseline: artifact was modified")
        summary = {
            "base_artifact_id": manifest.get("artifact_id"),
            "changes": [
                {
                    "path": item.path,
                    "before": item.before,
                    "after": item.after,
                    "evidence": item.evidence,
                }
                for item in changes
            ],
            "unresolved_items": unresolved,
            "evaluation_executed": False,
        }
        (assembled.output.artifact_path / "optimization-summary.json").write_text(
            json.dumps(summary, indent=2), encoding="utf-8"
        )
        return SkillResult(
            SkillStatus.SUCCESS,
            output=OptimizationOutput(
                assembled.output,
                tuple(changes),
                tuple(unresolved),
            ),
        )
