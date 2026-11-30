from __future__ import annotations

import json
from urllib.parse import urlunsplit

from developer.configuration_skill import (
    ConfigurationRequest,
    RouterConfigurationSkill,
)
from developer.skills import SkillStatus
from intent_agent.descriptor import RouterDescriptorRegistry
from intent_agent.routers.vector_similarity import ROUTER_ROOT

from transport_policy import loopback_service_url


def _skill() -> RouterConfigurationSkill:
    return RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent))


def _config() -> dict:
    return {
        "query_rewrite": {
            "model_client": {
                "client_provider": "OpenAI",
                "api_base": "${MODEL_BASE}",
                "api_key": "${MODEL_KEY}",
                "timeout": 30,
                "verify_ssl": False,
            },
            "model_request": {"model": "${MODEL_NAME}"},
            "prompt": "{{context}} {{query}}",
        },
        "knowledge_service": {
            "headers": {
                "Content-Type": "application/json",
                "Authorization": "${KNOWLEDGE_TOKEN}",
            },
            "retrieval": {
                "endpoint": "https://knowledge.example/retrieve",
                "timeout": 30,
                "routes": [{"name": "semantic", "top_k": 10}],
                "max_candidates": 20,
            },
        },
    }


def _request(config=None, **changes) -> ConfigurationRequest:
    values = {
        "router_type": "vector_similarity",
        "mode": "gate_loop",
        "standard_intents_jsonl": '{"intent_name":"a","intent_description":"A"}',
        "supplied_config": config if config is not None else _config(),
    }
    values.update(changes)
    return ConfigurationRequest(**values)


def test_generates_strict_public_config_and_safe_summary() -> None:
    result = _skill().generate(_request())
    assert result.status is SkillStatus.SUCCESS
    assert result.output.public_config["router"]["type"] == "vector_similarity"
    assert result.output.summary["secrets"] == "environment-placeholders-only"
    assert "KNOWLEDGE_TOKEN" not in str(result.output.summary)


def test_partial_config_reuses_existing_and_reports_only_missing() -> None:
    full = _config()
    supplied = {"knowledge_service": full.pop("knowledge_service")}
    result = _skill().generate(_request(supplied, existing_config={"query_rewrite": full["query_rewrite"]}))
    assert result.status is SkillStatus.SUCCESS

    del supplied["knowledge_service"]["retrieval"]["endpoint"]
    missing = _skill().generate(_request(supplied, existing_config=full))
    assert missing.status is SkillStatus.NEEDS_INPUT
    assert missing.missing_inputs == ("knowledge_service.retrieval.endpoint",)


def test_rejects_unknown_router_unknown_field_and_plain_secret() -> None:
    unknown = _skill().generate(_request(router_type="unknown"))
    assert unknown.status is SkillStatus.ERROR
    assert "available=vector_similarity" in unknown.error

    config = _config()
    config["embedding_model"] = "forbidden"
    assert _skill().generate(_request(config)).status is SkillStatus.ERROR

    config = _config()
    config["knowledge_service"]["headers"]["Authorization"] = "plain-secret"
    result = _skill().generate(_request(config))
    assert result.status is SkillStatus.ERROR
    assert "plain-secret" not in result.error


def test_validates_jsonl_duplicates_and_provider() -> None:
    duplicate = '{"intent_name":"a","intent_description":"A"}\n{"intent_name":"a","intent_description":"Again"}'
    assert _skill().generate(_request(standard_intents_jsonl=duplicate)).status is SkillStatus.ERROR

    config = _config()
    config["query_rewrite"]["model_client"]["client_provider"] = "Custom"
    assert _skill().generate(_request(config)).status is SkillStatus.ERROR


def test_enabled_reranker_reports_conditional_fields() -> None:
    config = _config()
    config["knowledge_service"]["reranker"] = {"enabled": True}
    result = _skill().generate(_request(config))
    assert result.status is SkillStatus.NEEDS_INPUT
    assert set(result.missing_inputs) == {
        "knowledge_service.reranker.endpoint",
        "knowledge_service.reranker.timeout",
        "knowledge_service.reranker.input_limit",
        "knowledge_service.reranker.output_limit",
    }


def test_workspace_reference_resolves_within_scoped_root(tmp_path) -> None:
    """@workspace: 引用经调用作用域受信根解析；作用域外/逃逸/超限显式拒绝。

    评审 Major 1 回归：受信根不再经进程级环境变量传递（多 Session 并发串档），
    无作用域根时 fail closed。
    """
    import pytest
    from developer.configuration_skill import _resolve_intents_value
    from developer.trusted_context import scoped_workspace_root

    catalog = tmp_path / "requirements" / "intents.jsonl"
    catalog.parent.mkdir(parents=True)
    body = '{"intent_name":"a","intent_description":"A"}'
    catalog.write_text(body, encoding="utf-8")

    with scoped_workspace_root(tmp_path):
        assert _resolve_intents_value("@workspace:requirements/intents.jsonl") == body
        with pytest.raises(ValueError):
            _resolve_intents_value("@workspace:../outside.jsonl")
        with pytest.raises(ValueError):
            _resolve_intents_value("@workspace:/abs/intents.jsonl")
        with pytest.raises(ValueError):
            _resolve_intents_value("@workspace:requirements/missing.jsonl")

    # 作用域外：fail closed（不回落环境残留或 cwd）。
    with pytest.raises(ValueError, match="trusted workspace root"):
        _resolve_intents_value("@workspace:requirements/intents.jsonl")


def test_workspace_reference_oversize_rejected(tmp_path) -> None:
    import pytest
    from developer.configuration_skill import _resolve_intents_value
    from developer.trusted_context import (
        WORKSPACE_REFERENCE_MAX_BYTES,
        scoped_workspace_root,
    )

    catalog = tmp_path / "requirements" / "big.jsonl"
    catalog.parent.mkdir(parents=True)
    catalog.write_bytes(b"x" * (WORKSPACE_REFERENCE_MAX_BYTES + 1))

    with scoped_workspace_root(tmp_path):
        with pytest.raises(ValueError, match="too large"):
            _resolve_intents_value("@workspace:requirements/big.jsonl")


async def test_invoke_tool_resolves_workspace_reference(tmp_path) -> None:
    """工具入口的 @workspace: 引用在同一受信作用域内解析成功。"""
    from developer.trusted_context import scoped_workspace_root

    catalog = tmp_path / "requirements" / "intents.jsonl"
    catalog.parent.mkdir(parents=True)
    catalog.write_text('{"intent_name":"a","intent_description":"A"}', encoding="utf-8")

    with scoped_workspace_root(tmp_path):
        result = await _skill().invoke_tool(
            router_type="vector_similarity",
            mode="gate_loop",
            standard_intents_jsonl="@workspace:requirements/intents.jsonl",
            supplied_config=_config(),
        )
    assert result.status is SkillStatus.SUCCESS


async def test_invoke_tool_rebuilds_from_baseline_and_accepted_csv(tmp_path) -> None:
    """基线负责身份/配置，Ingestion CSV 只提供最新 authoritative catalog。"""
    import yaml
    from developer.trusted_context import scoped_workspace_root

    baseline = tmp_path / "agents" / "baseline" / "config"
    baseline.mkdir(parents=True)
    baseline_config = {
        "schema_version": "1",
        "mode": "GATE",
        "router": {"type": "vector_similarity", "config": _config()},
    }
    (baseline / "intent-agent.yaml").write_text(yaml.safe_dump(baseline_config), encoding="utf-8")
    (baseline.parent / "artifact-manifest.yaml").write_text(
        yaml.safe_dump(
            {
                "artifact_id": "baseline",
                "router_type": "vector_similarity",
            }
        ),
        encoding="utf-8",
    )
    catalog = tmp_path / "requirements" / "accepted.csv"
    catalog.parent.mkdir(parents=True)
    catalog.write_text(
        "intent_name,intent_description,layer\n财富,财富业务顶层入口,财富\n心愿定投,按既定目标执行和跟踪定投,财富\n",
        encoding="utf-8-sig",
    )

    with scoped_workspace_root(tmp_path):
        result = await _skill().invoke_tool(
            standard_intents_jsonl="@workspace:requirements/accepted.csv",
            supplied_config={},
            baseline_artifact="@workspace:agents/baseline",
        )

    assert result.status is SkillStatus.SUCCESS
    assert result.output.configuration_ref.startswith("@workspace:builder-state/developer/configurations/")
    bundle_path = tmp_path / result.output.configuration_ref.removeprefix("@workspace:")
    bundle = json.loads(bundle_path.read_text(encoding="utf-8"))
    assert bundle["public_config"] == baseline_config
    assert bundle["base_artifact_id"] == "baseline"
    assert bundle["standard_intents_jsonl"].splitlines() == [
        '{"intent_name":"财富","intent_description":"财富业务顶层入口"}',
        '{"intent_name":"心愿定投","intent_description":"按既定目标执行和跟踪定投"}',
    ]


async def test_invoke_tool_rejects_identity_conflicting_with_baseline(tmp_path) -> None:
    import yaml
    from developer.trusted_context import scoped_workspace_root

    baseline = tmp_path / "agents" / "baseline" / "config"
    baseline.mkdir(parents=True)
    (baseline / "intent-agent.yaml").write_text(
        yaml.safe_dump(
            {
                "schema_version": "1",
                "mode": "GATE",
                "router": {"type": "vector_similarity", "config": _config()},
            }
        ),
        encoding="utf-8",
    )
    (baseline.parent / "artifact-manifest.yaml").write_text(
        yaml.safe_dump(
            {
                "artifact_id": "baseline",
                "router_type": "vector_similarity",
            }
        ),
        encoding="utf-8",
    )

    with scoped_workspace_root(tmp_path):
        result = await _skill().invoke_tool(
            router_type="vector_similarity",
            mode="LOOP",
            standard_intents_jsonl=('{"intent_name":"a","intent_description":"A"}'),
            supplied_config={},
            baseline_artifact="@workspace:agents/baseline",
        )

    assert result.status is SkillStatus.ERROR
    assert result.error == "mode: must match baseline GATE"


def test_loopback_http_retrieval_endpoint_accepted() -> None:
    """schema 放开：retrieval endpoint 允许 loopback http；远端 http 仍拒绝。"""
    loopback = _config()
    loopback["knowledge_service"]["retrieval"]["endpoint"] = loopback_service_url("127.0.0.1", 8766, "/retrieve")
    assert _skill().generate(_request(loopback)).status is SkillStatus.SUCCESS

    remote = _config()
    remote["knowledge_service"]["retrieval"]["endpoint"] = urlunsplit(
        ("http", "knowledge.example", "/retrieve", "", "")
    )
    assert _skill().generate(_request(remote)).status is SkillStatus.ERROR


def test_loopback_http_reranker_endpoint_accepted() -> None:
    """reranker endpoint 与 retrieval 同规则放开 loopback http；远端 http 拒绝。

    评审 Minor 3 决策落地：实验曾被迫为本地 reranker 单独搭建 HTTPS 服务
    才通过校验；loopback 不出本机，与 retrieval 无安全差异。
    """
    loopback = _config()
    loopback["knowledge_service"]["reranker"] = {
        "enabled": True,
        "endpoint": loopback_service_url("127.0.0.1", 8770, "/rerank"),
        "timeout": 30,
        "input_limit": 20,
        "output_limit": 1,
    }
    assert _skill().generate(_request(loopback)).status is SkillStatus.SUCCESS

    remote = _config()
    remote["knowledge_service"]["reranker"] = {
        "enabled": True,
        "endpoint": urlunsplit(("http", "rerank.example", "/rerank", "", "")),
        "timeout": 30,
        "input_limit": 20,
        "output_limit": 1,
    }
    assert _skill().generate(_request(remote)).status is SkillStatus.ERROR
