from __future__ import annotations

import json
import shutil
from collections.abc import Mapping
from pathlib import Path
from urllib.parse import urlunsplit

import pytest
import yaml
from intent_agent.descriptor import RouterDescriptor
from intent_agent.schema_contract import (
    RouterConfigContract,
    RouterContractError,
    _freeze_json,
    _thaw_json,
)

FIXTURE_ROUTER = Path(__file__).parent / "fixtures" / "routers" / "valid"


def _copy_router(tmp_path: Path) -> Path:
    destination = tmp_path / "valid"
    shutil.copytree(FIXTURE_ROUTER, destination)
    return destination


def _load_contract(router_root: Path = FIXTURE_ROUTER) -> RouterConfigContract:
    return RouterConfigContract.from_descriptor(RouterDescriptor.from_directory(router_root))


def test_loads_strict_schema_and_matching_template() -> None:
    contract = _load_contract()
    assert contract.template["endpoint"] == "https://router.example.internal"
    assert contract.validate(contract.template) == dict(contract.template)
    with pytest.raises(TypeError):
        contract.schema["type"] = "string"  # type: ignore[index]


def test_json_conversion_preserves_snapshot_and_validation_boundaries() -> None:
    source = {
        "options": {
            "strategies": ["fast", {"name": "accurate"}],
        },
    }

    frozen = _freeze_json(source)

    assert isinstance(frozen, Mapping)
    assert isinstance(frozen["options"], Mapping)
    assert isinstance(frozen["options"]["strategies"], tuple)
    assert isinstance(frozen["options"]["strategies"][1], Mapping)
    with pytest.raises(TypeError):
        frozen["options"]["strategies"][1]["name"] = "changed"  # type: ignore[index]

    thawed = _thaw_json(frozen)

    assert thawed == source
    assert isinstance(thawed["options"], dict)
    assert isinstance(thawed["options"]["strategies"], list)
    thawed["options"]["strategies"][1]["name"] = "changed"
    assert frozen["options"]["strategies"][1]["name"] == "accurate"


@pytest.mark.parametrize(
    ("value", "path"),
    [
        ({"api_key": "${ROUTER_API_KEY}"}, r"\$\.endpoint"),
        (
            {
                "endpoint": "https://router.example",
                "api_key": "${ROUTER_API_KEY}",
                "extra": True,
            },
            r"\$\.extra",
        ),
        (
            {"endpoint": 1, "api_key": "${ROUTER_API_KEY}"},
            r"\$\.endpoint",
        ),
        (
            {
                "endpoint": urlunsplit(("http", "router.example", ", ", "")),
                "api_key": "${ROUTER_API_KEY}",
            },
            r"\$\.endpoint",
        ),
        (
            {
                "endpoint": "https://router.example",
                "api_key": "${ROUTER_API_KEY}",
                "threshold": 2,
            },
            r"\$\.threshold",
        ),
        (
            {
                "endpoint": "https://router.example",
                "api_key": "${ROUTER_API_KEY}",
                "options": {"strategy": "unknown"},
            },
            r"\$\.options\.strategy",
        ),
        (
            {
                "endpoint": "https://router.example",
                "api_key": "${ROUTER_API_KEY}",
                "options": {"unknown": True},
            },
            r"\$\.options\.unknown",
        ),
    ],
)
def test_reports_field_path_for_runtime_violation(
    value: dict[str, object],
    path: str,
) -> None:
    with pytest.raises(RouterContractError, match=path):
        _load_contract().validate(value)


def test_rejects_template_that_does_not_match_schema(tmp_path: Path) -> None:
    router_root = _copy_router(tmp_path)
    (router_root / "config.template.yaml").write_text(
        yaml.safe_dump({"api_key": "${ROUTER_API_KEY}"}),
        encoding="utf-8",
    )
    with pytest.raises(RouterContractError, match=r"\$\.endpoint"):
        _load_contract(router_root)


def test_rejects_unsupported_schema_keyword(tmp_path: Path) -> None:
    router_root = _copy_router(tmp_path)
    schema_path = router_root / "config.schema.json"
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    schema["unevaluatedProperties"] = False
    schema_path.write_text(json.dumps(schema), encoding="utf-8")

    with pytest.raises(RouterContractError, match="unsupported schema keyword"):
        _load_contract(router_root)


def test_rejects_non_strict_nested_object(tmp_path: Path) -> None:
    router_root = _copy_router(tmp_path)
    schema_path = router_root / "config.schema.json"
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    del schema["properties"]["options"]["additionalProperties"]
    schema_path.write_text(json.dumps(schema), encoding="utf-8")

    with pytest.raises(RouterContractError, match="additionalProperties"):
        _load_contract(router_root)


@pytest.mark.parametrize(
    "schema_patch",
    [
        {"type": "number", "x-env-placeholder": True},
        {"type": "string", "x-env-placeholder": False},
    ],
)
def test_env_extension_is_explicit_string_only(
    tmp_path: Path,
    schema_patch: dict[str, object],
) -> None:
    router_root = _copy_router(tmp_path)
    schema_path = router_root / "config.schema.json"
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    schema["properties"]["api_key"] = schema_patch
    schema_path.write_text(json.dumps(schema), encoding="utf-8")

    with pytest.raises(RouterContractError, match="x-env-placeholder"):
        _load_contract(router_root)
