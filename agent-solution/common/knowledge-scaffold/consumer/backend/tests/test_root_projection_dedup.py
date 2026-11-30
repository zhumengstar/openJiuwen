# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Regression tests for root-projection deduplication (ISSUE 221).

The ontology root catalog can reach the model through the query injection, an
``ontology_context(resource='root')`` result, or a rehydrated copy of either.
These tests pin the four places that keep those paths from stacking copies of
the same knowledge in one context window.
"""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
from types import SimpleNamespace

import pytest
from agent.core import jiuwen_engine
from agent.core.jiuwen import concurrency as concurrency_module
from agent.core.jiuwen import projection_window as projection_window_module
from agent.core.jiuwen.concurrency import (
    JiuwenConcurrencyAbilityManager,
    JiuwenToolConcurrencyPolicy,
)
from agent.core.jiuwen.projection_window import ProjectionAwareWindowProcessorConfig
from agent.core.shared.projection_history import collapse_duplicate_root_projections
from agent.tools.ontology_context import OntologyContextTool
from internal_access import internal
from ontology.ontologies import (
    SELECTED_ONTOLOGY_CONTEXT_END,
    SELECTED_ONTOLOGY_CONTEXT_START,
    build_selected_ontology_preload_context_from_manifest,
    extract_selected_ontology_preload_body,
)
from ontology.root_projection import (
    ROOT_PROJECTION_VARIANT_QUERY_INJECTION,
    ROOT_PROJECTION_VARIANT_TOOL_TEXT,
    build_root_projection_identity,
    build_root_projection_key,
    looks_like_root_projection,
    render_root_projection,
    root_projection_content_sha256,
)
from utils.read_docs import (
    PROJECTION_INDEX_LIMIT,
    get_context_projection_entry,
    merge_read_documents_registry,
)

_DIGEST_A = "a" * 64
_DIGEST_B = "b" * 64


def _write_ontology_package(tmp_path: Path, *, ontology_id: str = "demo") -> Path:
    package_dir = tmp_path / ontology_id
    objects_dir = package_dir / "objects"
    objects_dir.mkdir(parents=True, exist_ok=True)
    (objects_dir / "index.md").write_text(
        "| object key | name |\n| --- | --- |\n| flight | Flight |",
        encoding="utf-8",
    )
    (objects_dir / "flight.md").write_text(
        "---\nresource: object\nkey: flight\ntitle: Flight\n---\n\n# Fields\n",
        encoding="utf-8",
    )
    (package_dir / "manifest.yaml").write_text(
        "kind: ontology-package\n"
        "schema_version: '0.1'\n"
        "id: {}\n"
        "name: Demo\n"
        "description: Demo ontology\n"
        "version: '0.1'\n"
        "language: en\n".format(ontology_id),
        encoding="utf-8",
    )
    return package_dir


def _manifest(package_dir: Path, *, ontology_id: str = "demo") -> SimpleNamespace:
    return SimpleNamespace(
        id=ontology_id,
        name="Demo",
        description="Demo ontology",
        version="0.1",
        ontology_dir=str(package_dir),
        manifest_path=str(package_dir / "manifest.yaml"),
        enabled=True,
    )


def _patch_manifest(monkeypatch, manifest: SimpleNamespace) -> None:
    monkeypatch.setattr(
        "agent.tools.ontology_context.get_ontology_manifest",
        lambda ontology_id, **kwargs: (manifest, None),
    )
    monkeypatch.setattr(
        "agent.tools.ontology_context.build_near_point_block",
        lambda **kwargs: ("", []),
    )


def _tool_context(**overrides):
    base = {
        "workspace_id": "ws",
        "run_id": "r1",
        "session_id": "s1",
        "turn_id": 1,
        "caller": "main",
        "agent_iteration": 0,
        "model_profile_id": None,
        "observer": None,
        "project_root": None,
        "read_documents": None,
        "selected_ontology_id": "demo",
        "selected_ontology_version": "",
        "preflight_ontology_content_revision": None,
    }
    base.update(overrides)
    return SimpleNamespace(**base)


def _root_call(call_id: str, arguments: dict, *, name: str = "ontology_context"):
    return SimpleNamespace(id=call_id, name=name, arguments=json.dumps(arguments))


# --------------------------------------------------------------------------
# Stage 1: one renderer, so both paths emit the same bytes
# --------------------------------------------------------------------------


def test_query_injection_and_tool_path_render_identical_projections(tmp_path, monkeypatch):
    package_dir = _write_ontology_package(tmp_path)
    manifest = _manifest(package_dir)
    _patch_manifest(monkeypatch, manifest)

    injected = extract_selected_ontology_preload_body(
        build_selected_ontology_preload_context_from_manifest(manifest, workspace_id="ws")
    )
    tool_content = OntologyContextTool().execute(
        args={"ontology_id": "demo", "resource": "root"},
        context=_tool_context(),
    ).content

    assert injected
    assert injected == tool_content
    assert looks_like_root_projection(injected)


def test_preload_envelope_wraps_the_rendered_projection(tmp_path, monkeypatch):
    package_dir = _write_ontology_package(tmp_path)
    manifest = _manifest(package_dir)
    _patch_manifest(monkeypatch, manifest)

    context_text = build_selected_ontology_preload_context_from_manifest(manifest, workspace_id="ws")

    assert context_text.startswith(SELECTED_ONTOLOGY_CONTEXT_START)
    assert context_text.rstrip().endswith(SELECTED_ONTOLOGY_CONTEXT_END)
    assert extract_selected_ontology_preload_body(context_text) == render_root_projection(
        ontology=manifest,
        ontology_dir=package_dir,
        workspace_id="ws",
    )


# --------------------------------------------------------------------------
# Stage 2: projection identity and the ledger
# --------------------------------------------------------------------------


def test_projection_key_ignores_variant_and_content_revision():
    # The identity of an emission must not depend on which path produced it, or
    # the cross-path duplicate this whole mechanism targets never matches.
    injected = build_root_projection_identity(
        content="id: demo\n",
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="0.1",
        projection_variant=ROOT_PROJECTION_VARIANT_QUERY_INJECTION,
        package_content_revision=None,
    )
    from_tool = build_root_projection_identity(
        content="id: demo\n",
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="0.1",
        projection_variant=ROOT_PROJECTION_VARIANT_TOOL_TEXT,
        package_content_revision="sha256:" + _DIGEST_B,
    )

    assert injected["projection_key"] == from_tool["projection_key"]
    assert injected["projection_variant"] != from_tool["projection_variant"]
    assert injected["projection_key"] == build_root_projection_key(
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="0.1",
        content_sha256=root_projection_content_sha256("id: demo\n"),
    )


def test_projection_identity_is_namespaced_so_it_cannot_shadow_a_read_record():
    identity = build_root_projection_identity(
        content="id: demo\n",
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="0.1",
        projection_variant=ROOT_PROJECTION_VARIANT_TOOL_TEXT,
    )
    record = {"ontology_id": "inferred-from-path", "ontology_version": "0.9", "path": "a.md"}

    # The identity is stamped onto a read record, so a collision would silently
    # rewrite the document identity that record already carries.
    merged = {**record, **identity}
    assert merged.get("ontology_id") == "inferred-from-path"
    assert merged.get("ontology_version") == "0.9"
    assert merged.get("projection_ontology_id") == "demo"


def test_projection_key_changes_with_package_bytes_and_identity():
    base = {
        "workspace_id": "ws",
        "ontology_id": "demo",
        "ontology_version": "0.1",
        "content_sha256": "sha256:" + _DIGEST_A,
    }
    baseline = build_root_projection_key(**base)

    assert build_root_projection_key(**{**base, "content_sha256": "sha256:" + _DIGEST_B}) != baseline
    assert build_root_projection_key(**{**base, "ontology_id": "other"}) != baseline
    assert build_root_projection_key(**{**base, "ontology_version": "0.2"}) != baseline
    assert build_root_projection_key(**{**base, "workspace_id": "ws2"}) != baseline
    assert build_root_projection_key(**{**base, "response_format": "structured"}) != baseline


def test_projection_key_rejects_unusable_inputs():
    assert build_root_projection_key(
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="0.1",
        content_sha256="sha256:short",
    ) is None
    assert build_root_projection_key(
        workspace_id="ws",
        ontology_id="   ",
        ontology_version="0.1",
        content_sha256="sha256:" + _DIGEST_A,
    ) is None


def test_projection_only_record_reaches_index_without_a_ledger_path():
    identity = build_root_projection_identity(
        content="id: demo\n",
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="0.1",
        projection_variant=ROOT_PROJECTION_VARIANT_QUERY_INJECTION,
    )
    registry = merge_read_documents_registry(
        None,
        [{**identity, "_projection_only": True, "turn_id": 3, "iteration": None}],
    )

    assert registry["by_path"] == {}
    assert registry["recent_paths"] == []
    entry = get_context_projection_entry(registry, identity["projection_key"])
    assert entry["first_variant"] == ROOT_PROJECTION_VARIANT_QUERY_INJECTION
    assert entry["ontology_id"] == "demo"
    assert entry["emitted_count"] == 1
    assert entry["suppressed_count"] == 0


def test_projection_index_separates_emitted_from_suppressed():
    identity = build_root_projection_identity(
        content="id: demo\n",
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="0.1",
        projection_variant=ROOT_PROJECTION_VARIANT_QUERY_INJECTION,
    )
    registry = merge_read_documents_registry(
        None,
        [{**identity, "_projection_only": True, "turn_id": 1}],
    )
    registry = merge_read_documents_registry(
        registry,
        [
            {
                **identity,
                "projection_variant": ROOT_PROJECTION_VARIANT_TOOL_TEXT,
                "projection_suppressed": True,
                "_projection_only": True,
                "turn_id": 1,
                "iteration": 2,
            }
        ],
    )

    entry = get_context_projection_entry(registry, identity["projection_key"])
    assert entry["emitted_count"] == 1
    assert entry["suppressed_count"] == 1
    # The first sighting is what the receipt points the model at, so a later
    # suppressed emission must not overwrite it.
    assert entry["first_variant"] == ROOT_PROJECTION_VARIANT_QUERY_INJECTION


def test_projection_index_is_bounded():
    registry = None
    keys = []
    for index in range(PROJECTION_INDEX_LIMIT + 5):
        identity = build_root_projection_identity(
            content="id: demo\n{}".format(index),
            workspace_id="ws",
            ontology_id="demo",
            ontology_version="0.1",
            projection_variant=ROOT_PROJECTION_VARIANT_TOOL_TEXT,
        )
        keys.append(identity["projection_key"])
        registry = merge_read_documents_registry(
            registry,
            [{**identity, "_projection_only": True, "turn_id": index}],
        )

    assert len(registry["projection_index"]) == PROJECTION_INDEX_LIMIT
    assert get_context_projection_entry(registry, keys[0]) is None
    assert get_context_projection_entry(registry, keys[-1]) is not None


# --------------------------------------------------------------------------
# Stage 3: L1 in-turn suppression inside the tool
# --------------------------------------------------------------------------


def test_first_root_call_returns_the_catalog_and_registers_it(tmp_path, monkeypatch):
    package_dir = _write_ontology_package(tmp_path)
    _patch_manifest(monkeypatch, _manifest(package_dir))

    outcome = OntologyContextTool().execute(
        args={"ontology_id": "demo", "resource": "root"},
        context=_tool_context(),
    )

    assert looks_like_root_projection(outcome.content)
    record = outcome.state_updates["read_document_records"][0]
    assert record["projection_variant"] == ROOT_PROJECTION_VARIANT_TOOL_TEXT
    assert not record.get("projection_suppressed")


def test_second_root_call_in_the_same_turn_returns_a_receipt(tmp_path, monkeypatch):
    package_dir = _write_ontology_package(tmp_path)
    _patch_manifest(monkeypatch, _manifest(package_dir))
    tool = OntologyContextTool()

    first = tool.execute(
        args={"ontology_id": "demo", "resource": "root"},
        context=_tool_context(),
    )
    registry = merge_read_documents_registry(None, first.state_updates["read_document_records"])
    second = tool.execute(
        args={"ontology_id": "demo", "resource": "root"},
        context=_tool_context(read_documents=registry, agent_iteration=1),
    )

    assert not looks_like_root_projection(second.content)
    assert "already_in_context" in second.content
    assert "projection_key: sha256:" in second.content
    assert second.state_updates["read_document_records"][0]["projection_suppressed"] is True


def test_root_call_is_suppressed_by_the_current_query_injection(tmp_path, monkeypatch):
    """The cross-path duplicate: injection first, tool asks for the same bytes."""

    package_dir = _write_ontology_package(tmp_path)
    manifest = _manifest(package_dir)
    _patch_manifest(monkeypatch, manifest)

    injected = extract_selected_ontology_preload_body(
        build_selected_ontology_preload_context_from_manifest(manifest, workspace_id="ws")
    )
    identity = build_root_projection_identity(
        content=injected,
        workspace_id="ws",
        ontology_id="demo",
        ontology_version="",
        projection_variant=ROOT_PROJECTION_VARIANT_QUERY_INJECTION,
    )
    registry = merge_read_documents_registry(
        None,
        [{**identity, "_projection_only": True, "turn_id": 1, "iteration": None}],
    )

    outcome = OntologyContextTool().execute(
        args={"ontology_id": "demo", "resource": "root"},
        context=_tool_context(read_documents=registry),
    )

    assert "already_in_context" in outcome.content
    assert "attached to the current request" in outcome.content


def test_root_call_for_another_ontology_is_not_suppressed(tmp_path, monkeypatch):
    package_dir = _write_ontology_package(tmp_path)
    other_dir = _write_ontology_package(tmp_path, ontology_id="other")
    tool = OntologyContextTool()

    _patch_manifest(monkeypatch, _manifest(package_dir))
    first = tool.execute(
        args={"ontology_id": "demo", "resource": "root"},
        context=_tool_context(),
    )
    registry = merge_read_documents_registry(None, first.state_updates["read_document_records"])

    _patch_manifest(monkeypatch, _manifest(other_dir, ontology_id="other"))
    second = tool.execute(
        args={"ontology_id": "other", "resource": "root"},
        context=_tool_context(read_documents=registry, selected_ontology_id="other"),
    )

    assert looks_like_root_projection(second.content)


def test_error_results_are_never_suppressed_or_registered(monkeypatch):
    monkeypatch.setattr(
        "agent.tools.ontology_context.get_ontology_manifest",
        lambda ontology_id, **kwargs: (None, "Error: ONTOLOGY_NOT_FOUND"),
    )

    outcome = OntologyContextTool().execute(
        args={"ontology_id": "missing", "resource": "root"},
        context=_tool_context(),
    )

    assert outcome.content == "Error: ONTOLOGY_NOT_FOUND"
    assert "read_document_records" not in outcome.state_updates


# --------------------------------------------------------------------------
# Stage 5: L2 folding at the concurrency layer
# --------------------------------------------------------------------------


def _fold(calls):
    module = internal(concurrency_module)
    scheduled = [
        module.ScheduledJiuwenToolCall(tool_call=call, policy=JiuwenToolConcurrencyPolicy(True))
        for call in calls
    ]
    return module.fold_duplicate_root_projection_calls(scheduled)


def test_identical_root_calls_in_one_batch_are_folded():
    folded = _fold(
        [
            _root_call("call-1", {"ontology_id": "demo", "resource": "root"}),
            _root_call("call-2", {"ontology_id": "demo", "resource": "root", "key": ""}),
        ]
    )

    assert folded[0].folded_onto is None
    assert folded[1].folded_onto == "call-1"


@pytest.mark.parametrize(
    "arguments",
    [
        {"ontology_id": "other", "resource": "root"},
        {"ontology_id": "demo", "resource": "object", "key": "flight"},
        {"ontology_id": "demo", "resource": "root", "response_format": "structured"},
        {"ontology_id": "demo", "resource": "root", "max_chars": 2000},
        {"ontology_id": " demo", "resource": "root"},
    ],
)
def test_calls_outside_the_verified_subset_are_not_folded(arguments):
    folded = _fold(
        [
            _root_call("call-1", {"ontology_id": "demo", "resource": "root"}),
            _root_call("call-2", arguments),
        ]
    )

    assert folded[1].folded_onto is None


def test_unparsable_arguments_fall_through_to_the_tool():
    folded = _fold(
        [
            _root_call("call-1", {"ontology_id": "demo", "resource": "root"}),
            SimpleNamespace(id="call-2", name="ontology_context", arguments="{not json"),
        ]
    )

    assert folded[1].folded_onto is None


def test_other_tools_are_never_folded():
    folded = _fold(
        [
            _root_call("call-1", {"ontology_id": "demo", "resource": "root"}, name="read_file"),
            _root_call("call-2", {"ontology_id": "demo", "resource": "root"}, name="read_file"),
        ]
    )

    assert [call.folded_onto for call in folded] == [None, None]


def test_folded_call_reaches_the_tool_once_and_still_answers_the_model():
    executed = []

    class _Delegate:
        async def execute(self, *, ctx, tool_call, session, tag=None):
            del ctx, session, tag
            executed.append(tool_call.id)
            return [(tool_call.id, SimpleNamespace(tool_call_id=tool_call.id, content="catalog"))]

    manager = JiuwenConcurrencyAbilityManager(
        _Delegate(),
        policy_resolver=lambda _name: JiuwenToolConcurrencyPolicy(True),
    )
    results = asyncio.run(
        manager.execute(
            SimpleNamespace(has_force_finish_request=False),
            [
                _root_call("call-1", {"ontology_id": "demo", "resource": "root"}),
                _root_call("call-2", {"ontology_id": "demo", "resource": "root"}),
            ],
            object(),
        )
    )

    # The duplicate never reaches the tool, so its state updates are never
    # applied twice, yet the model still gets a reply for its second call.
    assert executed == ["call-1"]
    assert [message.tool_call_id for _result, message in results] == ["call-1", "call-2"]
    payload = json.loads(results[1][1].content)
    assert payload["status"] == "deduplicated"
    assert payload["deduplicated_onto_tool_call_id"] == "call-1"


# --------------------------------------------------------------------------
# Stage 4: cross-turn history collapse
# --------------------------------------------------------------------------


def _projection_text(ontology_id: str = "demo") -> str:
    return (
        "id: {}\n"
        "ontology: Demo - Demo ontology\n\n"
        "operations_catalog:\n- none\n\n"
        "objects_catalog:\n- flight | Flight\n\n"
        "rules_catalog:\n- none\n\n"
        "metrics_catalog:\n- none\n".format(ontology_id)
    )


def test_history_keeps_only_the_newest_projection_copy():
    messages = [
        {"role": "tool", "tool_call_id": "a", "content": _projection_text()},
        {"role": "assistant", "content": "thinking"},
        {"role": "tool", "tool_call_id": "b", "content": _projection_text()},
    ]

    collapsed = collapse_duplicate_root_projections(messages)

    assert "collapsed_duplicate" in collapsed[0]["content"]
    assert collapsed[0]["tool_call_id"] == "a"
    assert collapsed[1] == messages[1]
    assert collapsed[2]["content"] == _projection_text()


def test_history_collapse_is_a_no_op_for_a_single_copy():
    messages = [{"role": "tool", "tool_call_id": "a", "content": _projection_text()}]

    assert collapse_duplicate_root_projections(messages) == messages


def test_history_collapse_keeps_copies_of_other_ontologies():
    messages = [
        {"role": "tool", "content": _projection_text("demo")},
        {"role": "tool", "content": _projection_text("other")},
    ]

    collapsed = collapse_duplicate_root_projections(messages)

    assert collapsed == messages


def test_history_collapse_drops_every_copy_the_current_query_carries():
    messages = [
        {"role": "tool", "content": _projection_text()},
        {"role": "tool", "content": _projection_text()},
    ]

    collapsed = collapse_duplicate_root_projections(
        messages,
        ontology_ids_in_current_query=["demo"],
    )

    assert all("collapsed_duplicate" in message["content"] for message in collapsed)


def test_history_collapse_preserves_text_around_an_injected_block():
    injected = "{}\n{}\n{}".format(
        SELECTED_ONTOLOGY_CONTEXT_START,
        _projection_text(),
        SELECTED_ONTOLOGY_CONTEXT_END,
    )
    messages = [
        {"role": "user", "content": "question one\n\n{}".format(injected)},
        {"role": "tool", "content": _projection_text()},
    ]

    collapsed = collapse_duplicate_root_projections(messages)

    assert collapsed[0]["content"].startswith("question one")
    assert SELECTED_ONTOLOGY_CONTEXT_START not in collapsed[0]["content"]
    assert "collapsed_duplicate" in collapsed[0]["content"]
    assert collapsed[1]["content"] == _projection_text()


# --------------------------------------------------------------------------
# Wiring: the engine applies the collapse and keeps the processors alive
# --------------------------------------------------------------------------


def test_engine_history_source_collapses_duplicate_projections():
    state = {
        "user_request": "next question",
        "messages": [
            {"role": "user", "content": "read the synthetic catalog"},
            {"role": "assistant", "tool_calls": [
                {"id": "root_first", "function": {"name": "ontology_context", "arguments": "{}"}},
                {"id": "root_second", "function": {"name": "ontology_context", "arguments": "{}"}},
            ]},
            {"role": "tool", "tool_call_id": "root_first", "content": _projection_text()},
            {"role": "tool", "tool_call_id": "root_second", "content": _projection_text()},
            {"role": "user", "content": "next question"},
        ],
    }

    history = internal(jiuwen_engine).build_jiuwen_history_source_messages(state)

    tool_results = [message for message in history if message["role"] == "tool"]
    assert len(tool_results) == 2
    assert "collapsed_duplicate" in tool_results[0]["content"]
    assert tool_results[1]["content"] == _projection_text()


def test_engine_history_source_drops_copies_the_current_request_carries():
    state = {
        "user_request": "next question",
        "_selected_ontology_context_cache": "{}\n{}\n{}".format(
            SELECTED_ONTOLOGY_CONTEXT_START,
            _projection_text(),
            SELECTED_ONTOLOGY_CONTEXT_END,
        ),
        "messages": [
            {"role": "user", "content": "read the synthetic catalog"},
            {"role": "assistant", "tool_calls": [
                {"id": "root_first", "function": {"name": "ontology_context", "arguments": "{}"}},
            ]},
            {"role": "tool", "tool_call_id": "root_first", "content": _projection_text()},
            {"role": "user", "content": "next question"},
        ],
    }

    assert internal(jiuwen_engine).current_query_projection_ontology_ids(state) == ("demo",)
    history = internal(jiuwen_engine).build_jiuwen_history_source_messages(state)
    tool_results = [message for message in history if message["role"] == "tool"]
    assert len(tool_results) == 1
    assert "collapsed_duplicate" in tool_results[0]["content"]


def test_engine_history_source_ignores_an_unusable_preload_cache():
    assert internal(jiuwen_engine).current_query_projection_ontology_ids({}) == ()
    assert internal(jiuwen_engine).current_query_projection_ontology_ids(
        {"_selected_ontology_context_cache": "no envelope here"}
    ) == ()


def test_context_seeding_passes_processors_so_the_pool_cannot_drop_them(monkeypatch):
    """The engine returns a pooled context before it looks at ``processors``.

    Seeding creates that pool entry, so the processors have to ride along on
    this call or the agent's own ``_init_context`` silently loses them.
    """

    captured = {}

    class _ContextEngine:
        @staticmethod
        def create_context(**kwargs):
            captured.update(kwargs)
            return object()

    processors = [("ProjectionAwareWindowProcessor", ProjectionAwareWindowProcessorConfig())]
    agent = SimpleNamespace(
        context_engine=_ContextEngine(),
        _config=SimpleNamespace(context_processors=processors),
    )
    monkeypatch.setattr(
        jiuwen_engine,
        "_create_jiuwen_agent_session",
        lambda agent, inputs: SimpleNamespace(pre_run=None),
    )

    asyncio.run(
        internal(jiuwen_engine).seed_jiuwen_context_from_history(
            agent,
            {"conversation_id": "c1"},
            history_messages=[],
        )
    )

    assert captured["processors"] is processors


# --------------------------------------------------------------------------
# Stage 6: the projection-aware context window processor
# --------------------------------------------------------------------------


def _collapse_window(window, *, keep_per_ontology):
    return internal(projection_window_module).collapse_window_messages(
        window,
        keep_per_ontology=keep_per_ontology,
    )


def test_window_processor_collapses_all_but_the_newest_copy():
    window = SimpleNamespace(
        context_messages=[
            SimpleNamespace(content=_projection_text()),
            SimpleNamespace(content="unrelated"),
            SimpleNamespace(content=_projection_text()),
        ]
    )

    collapsed = _collapse_window(window, keep_per_ontology=1)

    assert "collapsed_duplicate" in collapsed[0].content
    assert collapsed[1].content == "unrelated"
    assert collapsed[2].content == _projection_text()
    # The processor must not mutate the window it was handed.
    assert window.context_messages[0].content == _projection_text()


def test_window_processor_respects_a_larger_allowance():
    window = SimpleNamespace(
        context_messages=[SimpleNamespace(content=_projection_text()) for _ in range(3)]
    )

    assert _collapse_window(window, keep_per_ontology=3) is None
    collapsed = _collapse_window(window, keep_per_ontology=2)
    assert "collapsed_duplicate" in collapsed[0].content
    assert collapsed[2].content == _projection_text()


def test_window_processor_config_defaults_to_one_copy():
    config = ProjectionAwareWindowProcessorConfig()

    assert config.enabled is True
    assert config.max_full_projections_per_ontology == 1
