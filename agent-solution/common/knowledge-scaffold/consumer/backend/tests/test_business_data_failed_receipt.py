# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Failed business_data_search queries must yield failed Runtime Fact receipts.

Synthetic data only (ontology demo-shop / object Widget).  The real
BusinessDataSearchTool runs with only the ontology manifest, object lookup,
data-source resolution and Provider stream replaced: the graph query's inner
agent raises GraphAgentError, so the real GraphSearchRuntime failure branch is
exercised.  Evidence index, Grounding, Runtime Fact persistence and the
tool.finished projection are real code.  Evidence configuration equals the
defaults (all / sync / auto_ground) with a 5000 ms write timeout.
"""

from __future__ import annotations

import asyncio
import dataclasses
import json
from pathlib import Path
from types import SimpleNamespace

import pytest

import agent.tools.executor as executor_module
from agent.tools import events as tool_events
from agent.tools.base import ToolContext, ToolInvocation
from agent.tools.business_data.providers.graph.agent import GraphAgentError
from agent.tools.business_data.providers.graph.models import GraphEntityMapping
from agent.tools.business_data.providers.graph.runtime import GraphSearchRuntime
from agent.tools.business_data.resolver import ResolvedBusinessDataSource
from agent.tools.business_data_search import BusinessDataSearchTool
from config import AgentConfig
from config.evidence_config import EvidenceConfig
from internal_access import internal
from ontology.evidence.manager import EvidenceIndexManager
from ontology.ontology_catalog import ObjectReferenceLookupResult, ObjectReferenceStatus
from persistence.runtime_facts import RuntimeFactsStore
from utils.read_docs import build_grounding_subject_key, merge_read_documents_registry

WORKSPACE = "ws-demo"
ONTOLOGY = "demo-shop"
ENTITY = "Widget"
QUERY = "查询 Widget 中编号为 W-001 的记录"
ONT_EV_ID = "ont_ev_" + "a" * 40
RECEIPT_KEYS = {"evidence_id", "persistence_status", "grounding_status", "grounding_warnings", "derived_from"}
PROJECTED_RECEIPT_KEYS = RECEIPT_KEYS | {"status", "kind"}
EVIDENCE_START = "<runtime-evidence>"
EVIDENCE_END = "</runtime-evidence>"


def _package(tmp_path: Path) -> Path:
    package = tmp_path / "package"
    (package / "objects").mkdir(parents=True)
    (package / "index.md").write_text("# Demo Shop\n", encoding="utf-8")
    (package / "objects" / "Widget.md").write_text(
        "---\nkey: Widget\ntitle: 示例部件\n---\n# 示例部件\n## 字段\n部件编号与状态。\n",
        encoding="utf-8",
    )
    return package


def _manifest() -> dict:
    return {
        "kind": "ontology-package",
        "schema_version": "0.1",
        "id": ONTOLOGY,
        "name": "Demo Shop",
        "description": "synthetic",
        "language": "zh-CN",
    }


def _object_doc_record(pointer: dict) -> dict:
    """The read record ontology_context(resource=object, key=Widget) leaves behind."""
    source_hash = "sha256:" + "c" * 64
    return {
        "path": "ontologies/{}/objects/{}.md".format(ONTOLOGY, ENTITY),
        "doc_type": "object_doc",
        "ontology_id": ONTOLOGY,
        "source": "ontology_context",
        "ontology_epoch": pointer["expected_epoch"],
        "mutation_revision": pointer["mutation_revision"],
        "source_content_sha256": source_hash,
        "_grounding_bindings": [
            {
                "evidence_id": ONT_EV_ID,
                "subject_key": build_grounding_subject_key(
                    workspace_id=WORKSPACE,
                    ontology_id=ONTOLOGY,
                    ontology_epoch=pointer["expected_epoch"],
                    resource="object",
                    resource_key=ENTITY,
                ),
                "workspace_id": WORKSPACE,
                "ontology_id": ONTOLOGY,
                "ontology_version": "1.0.0",
                "ontology_epoch": pointer["expected_epoch"],
                "mutation_revision": pointer["mutation_revision"],
                "index_generation": pointer["active_generation"],
                "resource": "object",
                "resource_key": ENTITY,
                "section_anchor": "示例部件/字段",
                "source_content_sha256": source_hash,
                "loaded_turn_id": 1,
                "loaded_iteration": 1,
            }
        ],
    }


def _context(read_documents) -> ToolContext:
    return ToolContext(
        memory_manager=None,
        messages=[{"role": "user", "content": QUERY}],
        run_id="run-demo",
        session_id="session-demo",
        turn_id=1,
        agent_config=AgentConfig.from_env(),
        caller="main",
        agent_iteration=2,
        workspace_id=WORKSPACE,
        selected_ontology_id=ONTOLOGY,
        read_documents=read_documents,
    )


class _FakeGraphBackend:
    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def get_nodes_schema(self, *, scope, element_types=None):
        del scope, element_types
        return {"labels": [ENTITY], "schema": {ENTITY: {"code": "STRING"}}}

    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def get_edges_schema(self, *, scope, relation_types=None):
        del scope, relation_types
        return {"relationship_types": [], "schema": {}, "relation_triples": []}

    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def close(self):
        return None


class _MaxIterationsGraphAgent:
    """The inner graph query agent runs out of iterations (GRAPH_AGENT_ERROR)."""

    async def arun(self, **kwargs):
        del kwargs
        raise GraphAgentError("Max iterations reached without completion")


def _graph_failure_stream(tmp_path: Path):
    async def fake_query_business_data_async(request, *, connection):
        del connection
        runtime = GraphSearchRuntime(
            provider="neo4j",
            provider_config={
                "workspace_id": WORKSPACE,
                "ontology_id": ONTOLOGY,
                "_workspace_root": str(tmp_path / "no-ontologies"),
                "workspace_property": "ws_id",
                "ontology_property": "onto_id",
            },
            backend=_FakeGraphBackend(),
            mapping_resolver=SimpleNamespace(
                resolve=lambda entity: GraphEntityMapping(entity=entity, kind="path", source="test")
            ),
            graph_agent=_MaxIterationsGraphAgent(),
        )
        async for event in runtime.asearch_stream(query=request.query, entity=request.entity):
            yield event

    return fake_query_business_data_async


def _final_content_stream(content: str):
    async def fake_query_business_data_async(request, *, connection):
        del request, connection
        yield {"type": "final", "content": content}

    return fake_query_business_data_async


# Other failure shapes the executor already treats as failed calls.
OTHER_FAILURE_SHAPES = {
    "status_failed_json": json.dumps({"status": "failed", "errors": [{"code": "FAILED"}]}),
    "error_field_json": json.dumps({"provider": "neo4j", "error": "backend unavailable"}),
}


def _success_stream():
    return _final_content_stream(
        json.dumps(
            {
                "success": True,
                "provider": "neo4j",
                "entity": ENTITY,
                "summary": "命中 1 条记录。",
                "result_count": 1,
                "records": [{"code": "W-001"}],
            },
            ensure_ascii=False,
        )
    )


@pytest.fixture
def env(tmp_path, monkeypatch):
    runtime_dir = tmp_path / "runtime"
    pointer = EvidenceIndexManager(runtime_dir).build(
        workspace_id=WORKSPACE,
        ontology_id=ONTOLOGY,
        ontology_version="1.0.0",
        ontology_dir=_package(tmp_path),
        manifest=_manifest(),
        mutation_revision=1,
    )
    config = EvidenceConfig(
        enabled=True,
        rollout_mode="all",
        runtime_fact_mode="sync",
        runtime_fact_write_timeout_ms=5000,
        structured_context_enabled=True,
        auto_ground_business_data=True,
    )
    monkeypatch.setattr(EvidenceConfig, "load", classmethod(lambda _cls: config))
    monkeypatch.setattr(
        "agent.core.shared.runtime_fact_projector.get_workspace_paths",
        lambda _workspace: SimpleNamespace(runtime_dir=runtime_dir),
    )
    monkeypatch.setattr(
        "agent.tools.business_data_search.get_ontology_manifest",
        lambda *_a, **_k: (SimpleNamespace(id=ONTOLOGY, ontology_dir=str(tmp_path / "package")), None),
    )
    monkeypatch.setattr(
        "agent.tools.business_data_search.resolve_object_reference_result",
        lambda *_a, **_k: ObjectReferenceLookupResult(
            status=ObjectReferenceStatus.RESOLVED,
            resolution=SimpleNamespace(object_key=ENTITY, path=None),
        ),
    )
    monkeypatch.setattr("agent.tools.business_data_search._build_provider_runtime_context", lambda **_k: {})
    return SimpleNamespace(tmp_path=tmp_path, runtime_dir=runtime_dir, pointer=pointer, monkeypatch=monkeypatch)


def _install_case(env, case: str) -> ToolContext:
    mp = env.monkeypatch
    if case in {"graph_failure", "graph_failure_auto_ground", "success"}:
        mp.setattr(
            "agent.tools.business_data_search.resolve_business_data_source",
            lambda **_k: ResolvedBusinessDataSource(ontology_id=ONTOLOGY, provider="neo4j", config={}),
        )
        stream = _success_stream() if case == "success" else _graph_failure_stream(env.tmp_path)
        mp.setattr("agent.tools.business_data_search.query_business_data_async", stream)
    elif case in OTHER_FAILURE_SHAPES:
        mp.setattr(
            "agent.tools.business_data_search.resolve_business_data_source",
            lambda **_k: ResolvedBusinessDataSource(ontology_id=ONTOLOGY, provider="neo4j", config={}),
        )
        mp.setattr(
            "agent.tools.business_data_search.query_business_data_async",
            _final_content_stream(OTHER_FAILURE_SHAPES.get(case)),
        )
    elif case == "no_data_source":
        # Real resolve_business_data_source: no data source configured -> BusinessDataConnectionError.
        mp.setattr("agent.tools.business_data.resolver.get_ontology_data_source", lambda *_a, **_k: None)
    else:
        raise AssertionError(case)

    object_doc = _object_doc_record(env.pointer)
    if case == "graph_failure_auto_ground":
        # The model skipped ontology_context; the tool loads the object definition itself.
        mp.setattr(
            "agent.tools.ontology_context._build_structured_context",
            lambda **_k: ('{"contract":"OntologyContext/v2","success":true}', object_doc),
        )
        return _context(None)
    return _context(merge_read_documents_registry(None, [object_doc]))


def _lookup_record(env, evidence_id):
    if not evidence_id:
        return {}
    store = RuntimeFactsStore(env.runtime_dir / "ontology-evidence" / "runtime-facts.sqlite3")
    return store.lookup(workspace_id=WORKSPACE, evidence_id=evidence_id) or {}


def _run(env, case: str) -> SimpleNamespace:
    context = _install_case(env, case)
    outcome = asyncio.run(
        BusinessDataSearchTool().aexecute(
            args={"ontology_id": ONTOLOGY, "entity": ENTITY, "query": QUERY},
            context=context,
            tool_call_id="call-" + case,
        )
    )
    content = str(outcome.content)
    tool_status = internal(executor_module).resolve_outcome_status(outcome)
    # A direct caller: no side-channel receipts, so tool.finished uses the compatibility path.
    payload = tool_events.build_tool_finished_payload(
        tool_name="business_data_search",
        tool_call_id="call-" + case,
        status=tool_status,
        raw_output=content,
        error=content if tool_status == "error" else None,
        elapsed_ms=1,
    )
    projection = payload.get("output_projection") or {}
    receipt = projection.get("runtime_evidence")
    record = _lookup_record(env, receipt.get("evidence_id") if isinstance(receipt, dict) else None)
    return SimpleNamespace(
        tool_status=tool_status,
        output=content,
        outcome=outcome,
        projection=projection,
        receipt=receipt,
        record_status=record.get("status"),
        record_summary=record.get("summary"),
        record_grounding_status=record.get("grounding_status"),
        auto_grounded=bool((outcome.state_updates or {}).get("read_document_records")),
    )


def _model_visible_receipt(output: str) -> dict:
    """Decode the receipt the model sees: JSON body field or the trailing text block."""
    try:
        return json.loads(output)["runtime_evidence"]
    except json.JSONDecodeError:
        start = output.rindex(EVIDENCE_START) + len(EVIDENCE_START)
        end = output.rindex(EVIDENCE_END)
        return json.loads(output[start:end].strip())["runtime_evidence"]


def _first_receipt(projection: dict) -> dict:
    receipts = projection.get("evidence_receipts") or []
    assert len(receipts) == 1
    return receipts[0]


@pytest.mark.parametrize("case", ["graph_failure", "graph_failure_auto_ground"])
def test_current_graph_failure_still_gets_persisted_grounded_receipt(env, case):
    r = _run(env, case)
    body = json.loads(r.output)
    assert body["success"] is False
    assert body["error_code"] == "GRAPH_AGENT_ERROR"
    assert r.tool_status == "error"
    # The model-visible receipt keeps its five fields: persisted and grounded lineage.
    assert body["evidence_capability"] == "enabled"
    receipt = body["runtime_evidence"]
    assert receipt["persistence_status"] == "persisted"
    assert receipt["grounding_status"] == "grounded"
    assert receipt["derived_from"] == [ONT_EV_ID]
    assert r.auto_grounded is (case == "graph_failure_auto_ground")
    assert set(receipt) == RECEIPT_KEYS
    assert r.record_status == "failed"
    assert r.record_summary == "业务数据查询失败。"
    assert r.record_grounding_status == "grounded"
    assert r.projection["contract"] == "BusinessDataEvidenceProjection/v1"
    assert r.projection["success"] is False
    assert r.projection["runtime_evidence"]["grounding_status"] == "grounded"
    assert r.projection["runtime_evidence"]["persistence_status"] == "persisted"


def test_no_data_source_error_text_projected_as_failed(env):
    """No data source configured: the Provider never runs and the body is 'Error: ...' text."""
    r = _run(env, "no_data_source")
    assert r.output.startswith("Error: 本体 'demo-shop' 未配置业务数据源")
    assert r.tool_status == "error"
    assert "\n\n<runtime-evidence>\n" in r.output
    assert set(_model_visible_receipt(r.output)) == RECEIPT_KEYS
    assert r.record_status == "failed"
    assert r.receipt["persistence_status"] == "persisted"
    assert r.receipt["grounding_status"] == "grounded"
    assert set(r.receipt) == PROJECTED_RECEIPT_KEYS
    assert r.receipt["status"] == "failed"
    assert r.receipt["kind"] == "provider_query"
    assert r.projection["contract"] == "BusinessDataEvidenceProjection/v1"
    assert r.projection["success"] is False
    assert "error_code" not in r.projection
    assert _first_receipt(r.projection)["status"] == "failed"


def test_success_and_failure_receipts_are_distinguishable(env):
    ok = _run(env, "success")
    bad = _run(env, "graph_failure")
    assert ok.tool_status == "completed" and bad.tool_status == "error"
    assert ok.record_status == "success" and bad.record_status == "failed"
    assert set(_model_visible_receipt(ok.output)) == RECEIPT_KEYS
    assert set(_model_visible_receipt(bad.output)) == RECEIPT_KEYS
    assert ok.receipt["status"] == "success" and bad.receipt["status"] == "failed"
    assert ok.projection["success"] is True and bad.projection["success"] is False
    assert _first_receipt(ok.projection)["status"] == "success"
    assert _first_receipt(bad.projection)["status"] == "failed"
    assert _first_receipt(bad.projection)["outcome_code"] == "GRAPH_AGENT_ERROR"


@pytest.mark.parametrize("case", sorted(OTHER_FAILURE_SHAPES))
def test_record_status_failed_when_tool_status_error(env, case):
    """The persisted fact uses the executor's failure rule, not a narrower one."""
    r = _run(env, case)
    assert r.tool_status == "error"
    assert r.record_status == "failed"
    assert r.record_summary == "业务数据查询失败。"
    assert r.receipt["grounding_status"] == "grounded"
    assert r.receipt["status"] == "failed"
    assert r.projection["success"] is False
    assert set(_model_visible_receipt(r.output)) == RECEIPT_KEYS
    assert _first_receipt(r.projection)["status"] == "failed"


@pytest.mark.parametrize("case", ["graph_failure", "no_data_source"])
def test_expected_failed_query_receipt_is_absent_or_marked_failed(env, case):
    r = _run(env, case)
    assert r.tool_status == "error"
    assert r.receipt is None or r.receipt.get("status") == "failed"


def test_expected_projection_success_matches_failed_tool_status(env):
    r = _run(env, "no_data_source")
    assert r.tool_status == "error"
    assert r.projection.get("success") is not True


@pytest.mark.parametrize("case", ["graph_failure", "success"])
def test_tool_hands_receipt_through_side_channel_only(env, case):
    r = _run(env, case)
    side_receipts = r.outcome.evidence
    assert len(side_receipts) == 1
    side = side_receipts[0]
    assert side["kind"] == "provider_query"
    assert side["status"] == ("failed" if case == "graph_failure" else "success")
    assert side["evidence_id"] == r.receipt["evidence_id"]
    assert side["subject"] == {"ontology_id": ONTOLOGY, "resource": "object", "key": ENTITY}
    assert "EvidenceReceipt/v1" not in r.output
    assert "evidence_receipts" not in json.dumps(r.outcome.state_updates, ensure_ascii=False, default=str)


def test_executor_publishes_side_channel_receipt_not_body_synthesis(env):
    finished = []

    def observe(event_type, payload):
        if event_type == "tool.finished":
            finished.append(payload)

    context = dataclasses.replace(_install_case(env, "graph_failure"), protocol_event_observer=observe)
    result = asyncio.run(
        executor_module.aexecute_tool_batch(
            [
                ToolInvocation(
                    id="call-executor",
                    name="business_data_search",
                    arguments={"ontology_id": ONTOLOGY, "entity": ENTITY, "query": QUERY},
                )
            ],
            context,
        )
    )
    assert len(finished) == 1
    payload = finished[0]
    assert payload["status"] == "error"
    projection = payload["output_projection"]
    assert list(projection)[-1] == "evidence_receipts"
    receipt = _first_receipt(projection)
    # Only the snapshot-based side channel knows the ontology; body synthesis would leave it empty.
    assert receipt["subject"] == {"ontology_id": ONTOLOGY, "resource": "object", "key": ENTITY}
    assert receipt["status"] == "failed"
    assert receipt["outcome_code"] == "GRAPH_AGENT_ERROR"
    assert receipt["evidence_id"] == projection["runtime_evidence"]["evidence_id"]
    assert projection["runtime_evidence"]["status"] == "failed"
    assert projection["success"] is False
    assert set(_model_visible_receipt(result.messages[0]["content"])) == RECEIPT_KEYS
