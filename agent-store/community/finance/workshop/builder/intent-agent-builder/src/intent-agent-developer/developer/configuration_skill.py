"""Deterministic Schema-driven Router configuration Skill."""

from __future__ import annotations

import copy
import csv
import hashlib
import io
import json
import re
from collections.abc import Mapping
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Any, ClassVar

import yaml  # type: ignore[import-untyped]
from intent_agent import IntentCatalog, IntentMode
from intent_agent.descriptor import RouterDescriptorError, RouterDescriptorRegistry
from intent_agent.schema_contract import RouterConfigContract, RouterContractError
from openpyxl import load_workbook  # type: ignore[import-untyped]

from .skills import SkillName, SkillResult, SkillStatus


def _merge(base: Mapping[str, Any], update: Mapping[str, Any]) -> dict[str, Any]:
    result = copy.deepcopy(dict(base))
    for key, value in update.items():
        if isinstance(value, Mapping) and isinstance(result.get(key), Mapping):
            result[key] = _merge(result[key], value)
        else:
            result[key] = copy.deepcopy(value)
    return result


def _missing(schema: Mapping[str, Any], value: object, path: str = "") -> list[str]:
    if not isinstance(value, Mapping):
        return [path or "$"]
    missing: list[str] = []
    properties = schema.get("properties", {})
    for name in schema.get("required", ()):
        child_path = f"{path}.{name}" if path else str(name)
        if name not in value:
            missing.append(child_path)
            continue
        property_schema = properties.get(name) if isinstance(properties, Mapping) else None
        is_nested_object = isinstance(property_schema, Mapping) and (
            property_schema.get("type") == "object" or "properties" in property_schema
        )
        if is_nested_object:
            missing.extend(_missing(property_schema, value.get(name), child_path))
    reranker = value.get("reranker")
    is_knowledge_service = path == "knowledge_service"
    is_reranker_mapping = isinstance(reranker, Mapping)
    is_reranker_enabled = is_reranker_mapping and reranker.get("enabled") is True
    if all((is_knowledge_service, is_reranker_mapping, is_reranker_enabled)):
        for name in ("endpoint", "timeout", "input_limit", "output_limit"):
            if name not in reranker:
                missing.append(f"{path}.reranker.{name}")
    return missing


_ENV = re.compile(r"^\$\{[A-Z_][A-Z0-9_]*\}$")
_PUBLIC_PLACEHOLDERS = frozenset(
    {
        "__YOUR_API_KEY__",
        "__YOUR_BASE_URL__",
        "__YOUR_LLM_PROVIDER__",
        "__YOUR_MODEL_ID__",
        "__YOUR_TOKEN__",
    }
)
_PUBLIC_SAFE_VALUES = frozenset({"/path/to/cert.pem"})


def _invalid_placeholders(schema: Mapping[str, Any], value: object, path: str = "") -> list[str]:
    if schema.get("x-env-placeholder") is True:
        is_public_value = isinstance(value, str) and (value in _PUBLIC_PLACEHOLDERS or value in _PUBLIC_SAFE_VALUES)
        return [] if isinstance(value, str) and (_ENV.fullmatch(value) or is_public_value) else [path]
    if not isinstance(value, Mapping):
        return []
    properties = schema.get("properties", {})
    if not isinstance(properties, Mapping):
        return []
    invalid: list[str] = []
    for name, item in value.items():
        nested = properties.get(name)
        if isinstance(nested, Mapping):
            child = f"{path}.{name}" if path else str(name)
            invalid.extend(_invalid_placeholders(nested, item, child))
    return invalid


def _resolve_workspace_reference(value: str) -> Path:
    """Resolve one trusted ``@workspace:`` file or directory reference."""

    from .trusted_context import TrustedWorkspaceRootMissing, trusted_workspace_root

    text = str(value or "")
    if not text.startswith("@workspace:"):
        raise ValueError("workspace reference must start with @workspace:")
    relative = text[len("@workspace:"):].strip()
    try:
        root = trusted_workspace_root()
    except TrustedWorkspaceRootMissing as exc:
        raise ValueError("workspace reference requires the per-call trusted workspace root") from exc
    path = Path(relative)
    if path.is_absolute() or ".." in path.parts:
        raise ValueError("workspace reference must be a safe relative path")
    target = (root / relative).resolve()
    root_resolved = root.resolve()
    if target != root_resolved and root_resolved not in target.parents:
        raise ValueError("workspace reference escapes the trusted workspace")
    return target


def _catalog_jsonl(rows: list[Mapping[str, Any]]) -> str:
    records: list[str] = []
    for row_number, row in enumerate(rows, start=2):
        name = row.get("intent_name")
        description = row.get("intent_description")
        if not isinstance(name, str) or not name.strip():
            raise ValueError(f"catalog row {row_number}: intent_name is required")
        if not isinstance(description, str) or not description.strip():
            raise ValueError(f"catalog row {row_number}: intent_description is required")
        records.append(
            json.dumps(
                {
                    "intent_name": name.strip(),
                    "intent_description": description.strip(),
                },
                ensure_ascii=False,
                separators=(",", ":"),
            )
        )
    if not records:
        raise ValueError("catalog must contain at least one data row")
    return "\n".join(records)


def _catalog_file_value(path: Path) -> str:
    """Normalize accepted Ingestion CSV/XLSX or native JSONL into strict JSONL."""
    suffix = path.suffix.lower()
    if suffix in {".jsonl", ".json"}:
        return path.read_text(encoding="utf-8")
    if suffix == ".csv":
        text = path.read_text(encoding="utf-8-sig")
        return _catalog_jsonl(list(csv.DictReader(io.StringIO(text))))
    if suffix == ".xlsx":
        workbook = load_workbook(path, read_only=True, data_only=True)
        try:
            sheet = workbook.active
            values = sheet.iter_rows(values_only=True)
            header = next(values, ())
            names = [str(value or "").strip() for value in header]
            rows = [dict(zip(names, row, strict=False)) for row in values]
        finally:
            workbook.close()
        return _catalog_jsonl(rows)
    raise ValueError(f"unsupported catalog format: {suffix or '<none>'}")


def _resolve_intents_value(value: str) -> str:
    """``@workspace:<相对路径>`` 引用 → 受信工作区文件内容（有界读取）。

    大清单无法经 LLM 工具参数内联（输出 token 上限截断），引用形态经
    调用作用域的受信工作区根解析（``trusted_context``，评审 Major 1 修复：
    不再读进程级环境变量，避免多 Session 并发串档）；拒绝绝对路径、
    ``..`` 逃逸与越出受信根的解析结果（与绑定层 ``_resolve_materials``
    同一深度的包含校验）。其余值原样返回（内联 JSONL 内容形态不变）。
    """
    from .trusted_context import WORKSPACE_REFERENCE_MAX_BYTES

    text = str(value or "")
    if not text.startswith("@workspace:"):
        return text
    relative = text[len("@workspace:"):].strip()
    target = _resolve_workspace_reference(text)
    if not target.is_file() or target.stat().st_size > WORKSPACE_REFERENCE_MAX_BYTES:
        raise ValueError(f"workspace reference not found or too large: {relative}")
    return _catalog_file_value(target)


def _baseline_configuration(value: str) -> tuple[str, str, Mapping[str, Any], str]:
    target = _resolve_workspace_reference(value)
    artifact_root = target if target.is_dir() else target.parent.parent
    config_path = artifact_root / "config" / "intent-agent.yaml"
    manifest_path = artifact_root / "artifact-manifest.yaml"
    if not config_path.is_file():
        raise ValueError("baseline artifact config/intent-agent.yaml is missing")
    if not manifest_path.is_file():
        raise ValueError("baseline artifact manifest is missing")
    try:
        public = yaml.safe_load(config_path.read_text(encoding="utf-8"))
        manifest = yaml.safe_load(manifest_path.read_text(encoding="utf-8"))
        router = public["router"]
        router_type = router["type"]
        router_config = router["config"]
        mode = public["mode"]
        artifact_id = manifest["artifact_id"]
    except (KeyError, OSError, TypeError, yaml.YAMLError) as exc:
        raise ValueError("baseline artifact configuration is invalid") from exc
    if not all(isinstance(item, str) and item.strip() for item in (router_type, mode, artifact_id)):
        raise ValueError("baseline artifact Router identity is invalid")
    if not isinstance(router_config, Mapping):
        raise ValueError("baseline artifact Router config is invalid")
    if manifest.get("router_type") != router_type:
        raise ValueError("baseline artifact Router identity is inconsistent")
    return router_type, mode, router_config, artifact_id


@dataclass(frozen=True, slots=True)
class ConfigurationRequest:
    router_type: str
    mode: str
    standard_intents_jsonl: str
    supplied_config: Mapping[str, Any]
    existing_config: Mapping[str, Any] | None = None


@dataclass(frozen=True, slots=True)
class ConfigurationOutput:
    public_config: Mapping[str, Any]
    standard_intents_jsonl: str
    router_type: str
    contract_version: str
    summary: Mapping[str, Any]
    base_artifact_id: str | None = None


@dataclass(frozen=True, slots=True)
class ConfigurationToolOutput:
    configuration_ref: str
    summary: Mapping[str, Any]


def _persist_configuration_bundle(output: ConfigurationOutput) -> ConfigurationToolOutput:
    from .trusted_context import trusted_workspace_root

    payload = {
        "public_config": output.public_config,
        "standard_intents_jsonl": output.standard_intents_jsonl,
        "router_type": output.router_type,
        "contract_version": output.contract_version,
        "summary": output.summary,
        "base_artifact_id": output.base_artifact_id,
    }
    serialized = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    identity = hashlib.sha256(serialized.encode("utf-8")).hexdigest()
    relative = Path("builder-state") / "developer" / "configurations" / f"{identity}.json"
    target = trusted_workspace_root() / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_suffix(".tmp")
    temporary.write_text(serialized, encoding="utf-8")
    temporary.replace(target)
    locator = str(relative).replace("\\", "/")
    return ConfigurationToolOutput(
        configuration_ref=f"@workspace:{locator}",
        summary=output.summary,
    )


class RouterConfigurationSkill:
    name = SkillName.CONFIGURE
    description = "Validate inputs and generate one Schema-authorized Router configuration."
    input_schema: ClassVar[Mapping[str, Any]] = {
        "type": "object",
        "properties": {
            "router_type": {
                "type": "string",
                "description": "Required without baseline_artifact; omit to inherit a baseline.",
            },
            "mode": {
                "type": "string",
                "enum": [mode.value for mode in IntentMode],
                "description": "Required without baseline_artifact; omit to inherit a baseline.",
            },
            "standard_intents_jsonl": {
                "type": "string",
                "description": "Accepted catalog content or an @workspace: CSV/XLSX/JSONL reference.",
            },
            "supplied_config": {
                "type": "object",
                "description": "Schema-authorized Router overrides; use {} to preserve a baseline.",
            },
            "existing_config": {"type": ["object", "null"]},
            "baseline_artifact": {
                "type": ["string", "null"],
                "description": (
                    "Optional @workspace: artifact directory whose Router identity and config are inherited."
                ),
            },
        },
        "required": [
            "standard_intents_jsonl",
            "supplied_config",
        ],
        "additionalProperties": False,
    }

    def __init__(self, registry: RouterDescriptorRegistry) -> None:
        self._registry = registry
        schema = copy.deepcopy(dict(type(self).input_schema))
        schema["properties"]["router_type"]["enum"] = list(registry.registered_types)
        self.input_schema = schema

    @staticmethod
    def missing_inputs(state: Any) -> tuple[str, ...]:
        return () if getattr(state, "router_type", None) else ("router.type",)

    async def invoke(self, state: Any) -> SkillResult:
        request = getattr(state, "configuration_request", None)
        if not isinstance(request, ConfigurationRequest):
            return SkillResult(
                SkillStatus.NEEDS_INPUT,
                missing_inputs=("configuration_request",),
            )
        return self.generate(request)

    async def invoke_tool(
        self,
        *,
        standard_intents_jsonl: str,
        supplied_config: Mapping[str, Any],
        router_type: str = "",
        mode: str = "",
        existing_config: Mapping[str, Any] | None = None,
        baseline_artifact: str | None = None,
    ) -> SkillResult:
        if baseline_artifact:
            try:
                (
                    baseline_router,
                    baseline_mode,
                    baseline_config,
                    inherited_artifact_id,
                ) = _baseline_configuration(baseline_artifact)
            except ValueError as exc:
                return SkillResult(SkillStatus.ERROR, error=f"baseline_artifact: {exc}")
            if router_type and router_type != baseline_router:
                return SkillResult(
                    SkillStatus.ERROR,
                    error=f"router.type: must match baseline {baseline_router}",
                )
            normalized_mode = mode.replace("-", "_").upper() if mode else ""
            if normalized_mode and normalized_mode != baseline_mode.replace("-", "_").upper():
                return SkillResult(
                    SkillStatus.ERROR,
                    error=f"mode: must match baseline {baseline_mode}",
                )
            existing_config = baseline_config
            router_type = baseline_router
            mode = baseline_mode
        result = self.generate(
            ConfigurationRequest(
                router_type=router_type,
                mode=mode,
                standard_intents_jsonl=_resolve_intents_value(standard_intents_jsonl),
                supplied_config=supplied_config,
                existing_config=existing_config,
            )
        )
        if result.status is SkillStatus.SUCCESS and baseline_artifact:
            result = SkillResult(
                SkillStatus.SUCCESS,
                output=replace(
                    result.output,
                    base_artifact_id=inherited_artifact_id,
                ),
            )
        did_succeed = result.status is SkillStatus.SUCCESS
        uses_workspace_intents = str(standard_intents_jsonl).startswith("@workspace:")
        should_persist_bundle = uses_workspace_intents or baseline_artifact
        if did_succeed and should_persist_bundle:
            return SkillResult(
                SkillStatus.SUCCESS,
                output=_persist_configuration_bundle(result.output),
            )
        return result

    def generate(self, request: ConfigurationRequest) -> SkillResult:
        try:
            descriptor = self._registry.get(request.router_type)
            contract = RouterConfigContract.from_descriptor(descriptor)
        except (RouterDescriptorError, RouterContractError) as exc:
            return SkillResult(
                SkillStatus.ERROR,
                error=f"router.type: {exc}; available={','.join(self._registry.registered_types)}",
            )
        try:
            mode = IntentMode(request.mode.replace("-", "_").upper())
        except (AttributeError, ValueError):
            available = ",".join(mode.value for mode in IntentMode)
            return SkillResult(
                SkillStatus.ERROR,
                error=f"mode: unsupported value; available={available}",
            )
        try:
            IntentCatalog.from_lines(request.standard_intents_jsonl.splitlines())
        except (TypeError, ValueError) as exc:
            return SkillResult(SkillStatus.ERROR, error=f"standard_intents.jsonl: {exc}")

        merged = _merge(request.existing_config or {}, request.supplied_config)
        missing = tuple(_missing(contract.schema, merged))
        if missing:
            return SkillResult(SkillStatus.NEEDS_INPUT, missing_inputs=missing)
        invalid_placeholders = _invalid_placeholders(contract.schema, merged)
        if invalid_placeholders:
            return SkillResult(
                SkillStatus.ERROR,
                error=f"{invalid_placeholders[0]}: environment placeholder required",
            )
        try:
            validated = contract.validate(merged)
        except RouterContractError as exc:
            return SkillResult(SkillStatus.ERROR, error=str(exc))

        public_config = {
            "schema_version": descriptor.contract_version,
            "mode": mode.value,
            "router": {"type": request.router_type, "config": validated},
        }
        return SkillResult(
            SkillStatus.SUCCESS,
            output=ConfigurationOutput(
                public_config=public_config,
                standard_intents_jsonl=request.standard_intents_jsonl,
                router_type=request.router_type,
                contract_version=descriptor.contract_version,
                summary={
                    "router.type": request.router_type,
                    "mode": mode.value,
                    "configured_fields": tuple(sorted(validated)),
                    "secrets": "environment-placeholders-only",
                },
            ),
        )
