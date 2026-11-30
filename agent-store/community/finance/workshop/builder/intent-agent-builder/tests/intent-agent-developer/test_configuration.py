from __future__ import annotations

import copy
import json
import shutil
from pathlib import Path

import pytest
import yaml
from intent_agent import IntentMode
from intent_agent.configuration import (
    IntentAgentConfigLoader,
    IntentAgentConfigurationError,
)
from intent_agent.descriptor import RouterDescriptorRegistry

FIXTURE_ROOT = Path(__file__).parent / "fixtures" / "routers"


def _loader(root: Path = FIXTURE_ROOT) -> IntentAgentConfigLoader:
    return IntentAgentConfigLoader(RouterDescriptorRegistry.discover(root))


def _config(router_type: str = "valid") -> dict[str, object]:
    return {
        "schema_version": "1",
        "mode": "gate_loop",
        "router": {
            "type": router_type,
            "config": {
                "endpoint": "https://router.example",
                "api_key": "${ROUTER_API_KEY}",
                "threshold": 0.6,
            },
        },
    }


def test_loads_public_envelope_and_resolves_copy() -> None:
    source = _config()
    original = copy.deepcopy(source)

    loaded = _loader().load(
        source,
        environment={"ROUTER_API_KEY": "resolved-secret"},
    )

    assert loaded.schema_version == "1"
    assert loaded.mode is IntentMode.GATE_LOOP
    assert loaded.router_type == "valid"
    assert loaded.router_config["api_key"] == "resolved-secret"
    assert source == original
    with pytest.raises(TypeError):
        loaded.router_config["threshold"] = 0.9  # type: ignore[index]


@pytest.mark.parametrize(
    ("mutate", "message"),
    [
        (lambda value: value.update({"extra": True}), r"\$: unknown extra"),
        (lambda value: value.update({"mode": "invalid"}), r"\$\.mode"),
        (
            lambda value: value["router"].update({"extra": True}),
            r"\$\.router: unknown extra",
        ),
        (
            lambda value: value["router"].update({"type": "absent"}),
            "not registered",
        ),
        (
            lambda value: value.update({"schema_version": "2"}),
            "unsupported version",
        ),
    ],
)
def test_rejects_invalid_public_envelope(mutate, message: str) -> None:
    value = _config()
    mutate(value)
    with pytest.raises(IntentAgentConfigurationError, match=message):
        _loader().load(value, environment={"ROUTER_API_KEY": "secret"})


def test_switching_type_revalidates_complete_config(tmp_path: Path) -> None:
    shutil.copytree(FIXTURE_ROOT / "valid", tmp_path / "valid")
    other = tmp_path / "other"
    shutil.copytree(FIXTURE_ROOT / "valid", other)
    descriptor_path = other / "router-descriptor.yaml"
    descriptor = yaml.safe_load(descriptor_path.read_text(encoding="utf-8"))
    descriptor["type"] = "other"
    descriptor_path.write_text(
        yaml.safe_dump(descriptor, sort_keys=False),
        encoding="utf-8",
    )
    schema = {
        "$schema": "https://json-schema.org/draft/2020-12/schema",
        "type": "object",
        "additionalProperties": False,
        "required": ["kind"],
        "properties": {"kind": {"type": "string"}},
    }
    (other / "config.schema.json").write_text(json.dumps(schema), encoding="utf-8")
    (other / "config.template.yaml").write_text("kind: other\n", encoding="utf-8")

    value = _config("other")
    with pytest.raises(IntentAgentConfigurationError, match="additionalProperties"):
        _loader(tmp_path).load(value, environment={"ROUTER_API_KEY": "secret"})


@pytest.mark.parametrize(
    ("placeholder", "environment", "message"),
    [
        ("literal-secret", {}, r"value must use \$\{ENV_NAME\}"),
        ("${lowercase}", {}, r"value must use \$\{ENV_NAME\}"),
        ("${ROUTER_API_KEY}", {}, "required environment variable is missing"),
    ],
)
def test_env_placeholder_failures_are_safe(
    placeholder: str,
    environment: dict[str, str],
    message: str,
) -> None:
    value = _config()
    value["router"]["config"]["api_key"] = placeholder
    with pytest.raises(IntentAgentConfigurationError, match=message) as error:
        _loader().load(value, environment=environment)
    assert "literal-secret" not in str(error.value)


def test_unmarked_placeholder_is_not_resolved(tmp_path: Path) -> None:
    shutil.copytree(FIXTURE_ROOT / "valid", tmp_path / "valid")
    schema_path = tmp_path / "valid" / "config.schema.json"
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    del schema["properties"]["api_key"]["x-env-placeholder"]
    schema_path.write_text(json.dumps(schema), encoding="utf-8")

    loaded = _loader(tmp_path).load(
        _config(),
        environment={"ROUTER_API_KEY": "resolved-secret"},
    )
    assert loaded.router_config["api_key"] == "${ROUTER_API_KEY}"


def test_router_contract_version_must_match_public_version(tmp_path: Path) -> None:
    shutil.copytree(FIXTURE_ROOT / "valid", tmp_path / "valid")
    descriptor_path = tmp_path / "valid" / "router-descriptor.yaml"
    descriptor = yaml.safe_load(descriptor_path.read_text(encoding="utf-8"))
    descriptor["contract_version"] = "2"
    descriptor_path.write_text(
        yaml.safe_dump(descriptor, sort_keys=False),
        encoding="utf-8",
    )

    with pytest.raises(IntentAgentConfigurationError, match="incompatible"):
        _loader(tmp_path).load(
            _config(),
            environment={"ROUTER_API_KEY": "secret"},
        )
