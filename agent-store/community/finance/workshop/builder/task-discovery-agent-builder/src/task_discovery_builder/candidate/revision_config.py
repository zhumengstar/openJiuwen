"""Bounded, data-only Agent configuration assets for Runtime Candidates.

Packaging validates integrity, not delegated approval. The Developer must check
the supervisor receipt before constructing a revised Candidate. This module
does not activate a Candidate or permit code, ACL or evaluation changes.
"""

from __future__ import annotations

from pathlib import Path
import re
from typing import Literal

from finance_builder_base.runtime import io_path, resolve_workspace_path
from pydantic import BaseModel, ConfigDict, Field, StrictFloat, StrictStr, model_serializer, model_validator

from .canonical import canonical_bytes, sha256_bytes
from .safety import validate_public_safe

REVISION_CONFIG_PATH = "config/agent-revision.json"
MAX_REVISION_CONFIG_BYTES = 32768
_SOURCE_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")


class RevisionConfigModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class AnswerRevisionConfig(RevisionConfigModel):
    system_prompt: StrictStr | None = None
    missing_information_policy: Literal["report_insufficient", "ask_for_missing_fact"] | None = None

    @model_serializer(mode="wrap")
    def legacy_serialization(self, handler):
        payload = handler(self)
        if self.missing_information_policy is None:
            payload.pop("missing_information_policy", None)
        return payload

    @model_validator(mode="after")
    def bounded_prompt(self) -> AnswerRevisionConfig:
        prompt = self.system_prompt
        if prompt is not None:
            if not prompt.strip() or len(prompt.encode("utf-8")) > 16384:
                raise ValueError("bounded non-empty prompt required")
            for word in ("private_oracle", "expected_answer", "标准答案", "私有oracle"):
                if word in prompt.casefold():
                    raise ValueError("private evaluation material cannot enter prompts")
        return self


class ModelRevisionConfig(RevisionConfigModel):
    temperature: StrictFloat | None = Field(default=None, ge=0, le=1, allow_inf_nan=False)


class RoutingRevisionConfig(RevisionConfigModel):
    preferred_sources: tuple[StrictStr, ...] = Field(default=(), max_length=16)
    system_prompt: StrictStr | None = None

    @model_serializer(mode="wrap")
    def legacy_serialization(self, handler):
        payload = handler(self)
        if self.system_prompt is None:
            payload.pop("system_prompt", None)
        return payload

    @model_validator(mode="after")
    def bounded_preferences(self) -> RoutingRevisionConfig:
        # Guidance has the same bounded public-material boundary as answer text,
        # but its application is independently restricted to source selection.
        AnswerRevisionConfig(system_prompt=self.system_prompt)
        if len(set(self.preferred_sources)) != len(self.preferred_sources):
            raise ValueError("duplicate source preference")
        if any(not _SOURCE_ID.fullmatch(value) for value in self.preferred_sources):
            raise ValueError("safe logical source identifiers required")
        return self


class AgentRevisionConfig(RevisionConfigModel):
    """Approved bounded configuration surfaces; absent values retain defaults."""

    schema_version: Literal["agent-revision-config-v1"] = "agent-revision-config-v1"
    answer: AnswerRevisionConfig = Field(default_factory=AnswerRevisionConfig)
    model: ModelRevisionConfig = Field(default_factory=ModelRevisionConfig)
    routing: RoutingRevisionConfig = Field(default_factory=RoutingRevisionConfig)

    @model_validator(mode="after")
    def public_and_bounded(self) -> AgentRevisionConfig:
        validate_public_safe(self)
        if len(canonical_bytes(self)) > MAX_REVISION_CONFIG_BYTES:
            raise ValueError("revision config too large")
        return self


class AgentRevisionAsset(RevisionConfigModel):
    schema_version: Literal["agent-revision-config-v1"] = "agent-revision-config-v1"
    path: Literal["config/agent-revision.json"] = REVISION_CONFIG_PATH
    sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    size_bytes: int = Field(gt=0, le=MAX_REVISION_CONFIG_BYTES, strict=True)


def revision_asset(config: AgentRevisionConfig) -> AgentRevisionAsset:
    """Create the content declaration; revalidate even a model_copy input."""
    config = AgentRevisionConfig.model_validate(config.model_dump(mode="json"))
    payload = canonical_bytes(config)
    return AgentRevisionAsset(sha256=sha256_bytes(payload), size_bytes=len(payload))


def revision_payload(
    asset: AgentRevisionAsset | None, config: AgentRevisionConfig | None,
) -> bytes | None:
    """A package must declare and provide the exact same asset, or neither."""
    if asset is None and config is None:
        return None
    if asset is None or config is None:
        raise ValueError("revision asset and content must be supplied together")
    validated = AgentRevisionConfig.model_validate(config.model_dump(mode="json"))
    if AgentRevisionAsset.model_validate(asset.model_dump()) != revision_asset(validated):
        raise ValueError("revision asset digest or size differs")
    return canonical_bytes(validated)


def verify_revision_asset(package: Path, manifest) -> AgentRevisionConfig | None:
    """Read a bounded declared asset, independent of (and without) activation."""
    asset = manifest.core.revision_asset
    entries = [item for item in manifest.files if item.path == REVISION_CONFIG_PATH]
    if asset is None:
        if entries or io_path(package / REVISION_CONFIG_PATH).exists():
            raise ValueError("undeclared revision asset")
        return None
    asset = AgentRevisionAsset.model_validate(asset.model_dump())
    if len(entries) != 1:
        raise ValueError("revision asset declaration missing or duplicated")
    entry = entries[0]
    if (entry.sha256, entry.size_bytes, entry.media_type) != (
        asset.sha256, asset.size_bytes, "application/json",
    ):
        raise ValueError("revision file declaration differs from core")
    path = resolve_workspace_path(package, asset.path, required_type="file", must_exist=True)
    if io_path(path).is_symlink() or io_path(path).stat().st_size != asset.size_bytes:
        raise ValueError("revision asset size or path differs")
    with io_path(path).open("rb") as stream:
        data = stream.read(MAX_REVISION_CONFIG_BYTES + 1)
    if len(data) != asset.size_bytes or sha256_bytes(data) != asset.sha256:
        raise ValueError("revision asset integrity differs")
    config = AgentRevisionConfig.model_validate_json(data)
    if canonical_bytes(config) != data:
        raise ValueError("revision asset is not canonical")
    return config
