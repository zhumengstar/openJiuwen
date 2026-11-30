"""PR136：传递依赖、节点停用与缺失资产失败关闭。"""

import pytest

from dialogue_management_builder.catalog import collect_flow_problems, publish_flow
from dialogue_management_builder.errors import (
    NOT_APPROVED, OUT_OF_MANIFEST, PUBLISH_VALIDATION_FAILED, RESOLUTION_FAILED,
    RETIRED, UNKNOWN_REF, DialogueGovernanceError,
)
from dialogue_management_builder.gate import gate_output_checked
from dialogue_management_builder.models import CallFlow
from dialogue_management_builder.render import render_script, resolve_voice
from test_gate import build_manager, gate_request
from test_release_runs import build_store


@pytest.mark.parametrize("kind", ["template", "voice"])
@pytest.mark.parametrize("recompute_digest", [False, True])
def test_changed_bound_dependency_cannot_release(tmp_path, kind, recompute_digest):
    store, manager, binding = build_manager(tmp_path)
    entity_id = "TPL-CMP-001" if kind == "template" else "V-CMP-001"
    record = store.get(kind, entity_id, 1)
    record["text" if kind == "template" else "audio_format"] = "changed"
    if recompute_digest:
        record["content_sha256"] = store.get_model(kind, entity_id, 1).content_digest()
    result = gate_output_checked(manager, gate_request(variables={"callback_hours": 4}))
    assert result["outcome"] == "denied"
    assert result["denial"]["code"] == RESOLUTION_FAILED
    assert "record" not in result


def test_manifest_pins_transitive_dependency_kinds_and_digests(tmp_path):
    store, manager, binding = build_manager(tmp_path)
    refs = {(ref.kind, ref.asset_id, ref.version): ref for ref in binding.manifest.asset_refs}
    for kind, entity_id in [("template", "TPL-CMP-001"), ("voice", "V-CMP-001")]:
        ref = refs[(kind, entity_id, 1)]
        assert ref.content_sha256 == store.get(kind, entity_id, 1)["content_sha256"]


@pytest.mark.parametrize("kind", ["script", "template", "voice"])
def test_missing_dependency_reports_governance_problem(tmp_path, monkeypatch, kind):
    store = build_store(tmp_path)
    original_get = store.get

    def missing_get(requested_kind, entity_id, version):
        if requested_kind == kind:
            raise DialogueGovernanceError(UNKNOWN_REF, "missing fixture dependency")
        return original_get(requested_kind, entity_id, version)

    monkeypatch.setattr(store, "get", missing_get)
    flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
    assert any(problem.code == UNKNOWN_REF for problem in collect_flow_problems(store, flow))
    with pytest.raises(DialogueGovernanceError) as error:
        publish_flow(store, flow)
    assert error.value.code == PUBLISH_VALIDATION_FAILED


@pytest.mark.parametrize("kind", ["template", "voice"])
def test_dependency_not_in_binding_is_rejected(tmp_path, kind):
    store, manager, binding = build_manager(tmp_path)
    binding.manifest.asset_refs[:] = [
        ref for ref in binding.manifest.asset_refs if ref.kind != kind
    ]
    result = gate_output_checked(manager, gate_request(variables={"callback_hours": 4}))
    assert result["outcome"] == "denied"
    assert result["denial"]["code"] == OUT_OF_MANIFEST


@pytest.mark.parametrize("status,code", [("retired", RETIRED), ("draft", NOT_APPROVED)])
def test_node_status_is_rechecked_after_binding(tmp_path, status, code):
    store, manager, binding = build_manager(tmp_path)
    store.get("node", "ND-COMPLAINT", 1)["status"] = status
    result = gate_output_checked(manager, gate_request(variables={"callback_hours": 4}))
    assert result["outcome"] == "denied"
    assert result["denial"]["code"] == code
    assert "record" not in result


@pytest.mark.parametrize("kind", ["template", "voice"])
def test_missing_bound_version_does_not_fallback_to_newer_asset(tmp_path, monkeypatch, kind):
    store, manager, binding = build_manager(tmp_path)
    entity_id = "TPL-CMP-001" if kind == "template" else "V-CMP-001"
    newer = store.get_model(kind, entity_id, 1).model_copy(
        update={"version": 2, "content_sha256": ""}
    )
    store.register(kind, newer)
    original_get = store.get

    def missing_get(requested_kind, requested_id, version):
        if (requested_kind, requested_id, version) == (kind, entity_id, 1):
            raise DialogueGovernanceError(UNKNOWN_REF, "old bound version is missing")
        return original_get(requested_kind, requested_id, version)

    monkeypatch.setattr(store, "get", missing_get)
    result = gate_output_checked(manager, gate_request(variables={"callback_hours": 4}))
    assert result["outcome"] == "denied"
    assert result["denial"]["code"] == RESOLUTION_FAILED


@pytest.mark.parametrize("kind", ["template", "voice"])
def test_standalone_rendering_rejects_corrupt_dependency(tmp_path, kind):
    store, manager, binding = build_manager(tmp_path)
    script = store.get_model("script", "SK-CMP-001", 1)
    entity_id = "TPL-CMP-001" if kind == "template" else "V-CMP-001"
    store.get(kind, entity_id, 1)["text" if kind == "template" else "audio_format"] = "changed"
    with pytest.raises(DialogueGovernanceError) as error:
        if kind == "template":
            render_script(store, script, {"callback_hours": 4})
        else:
            resolve_voice(store, script)
    assert error.value.code == RESOLUTION_FAILED
