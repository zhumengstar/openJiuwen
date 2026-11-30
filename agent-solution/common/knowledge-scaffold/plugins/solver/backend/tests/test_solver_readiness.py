# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Local-only solver readiness, its cache, and readiness placeholder cards."""

from __future__ import annotations

import json
from types import SimpleNamespace

import pytest
from plugin_api.contracts import OperationReadiness
from solver_coordination import readiness as readiness_module
from solver_coordination.agent_tools import solver as solver_module
from solver_coordination.agent_tools.solver import SolverToolSpec
from solver_coordination.bindings import DurableSolverBindingResolver
from solver_coordination.connectors.endpoint_policy import EndpointPolicy
from solver_coordination.job_store import SolverJobStore
from solver_coordination.readiness import (
    SolverReadinessProbe,
    credential_presence,
    current_workspace_readiness,
    readiness_failure,
    workspace_level,
)

WORKSPACE = "workspace-ready"
PACKAGE = "package-ready"
REVISION = "revision-ready-1"
GOOD_REF = "secret-ref://solver/primary"


def _policy() -> EndpointPolicy:
    return EndpointPolicy(allowed_hosts=("solver.example.net",), allowed_ports=(443,))


def _configuration(*, families=None, credential_ref=GOOD_REF) -> dict:
    return {
        "endpoint": "https://solver.example.net",
        "connector_type": "ortools",
        "service_api_version": "ortools.solver.v1",
        "service_credential_ref": credential_ref,
        "capability_fingerprint": "sha256:" + "a" * 64,
        "allowed_families": families or {"binary_ordered_route": ["1.0"]},
        "neutral_limits": {"max_payload_bytes": 1024, "max_solve_time_ms": 1000, "max_workers": 1},
        "execution_profile_ref": None,
        "enabled": True,
    }


def _capability(operation_key="solve_ready_route", *, family="binary_ordered_route.v1", digest="a"):
    return {
        "package_id": PACKAGE,
        "package_revision": REVISION,
        "operation_key": operation_key,
        "decision_model_id": "model-ready",
        "problem_family": family,
        "input_schema": {
            "type": "object",
            "properties": {"item_count": {"type": "integer"}},
            "required": ["item_count"],
            "additionalProperties": False,
        },
        "result_schema": {"type": "object"},
        "contract_digest": "sha256:" + digest * 64,
        "validator_revision": "validator-ready",
        "engine_capabilities": ["lexicographic_objective"],
        "title": "Ready route",
        "enabled": True,
    }


class _CountingStore:
    """Delegate to a real store and count the reads readiness performs."""

    def __init__(self, store):
        self.store = store
        self.list_calls = 0
        self.generation_calls = 0

    def list_binding_revisions(self, **kwargs):
        self.list_calls += 1
        return self.store.list_binding_revisions(**kwargs)

    def get_binding_revision(self, *args, **kwargs):
        self.list_calls += 1
        return self.store.get_binding_revision(*args, **kwargs)

    def binding_generation(self, workspace_id):
        self.generation_calls += 1
        return self.store.binding_generation(workspace_id)


class _Clock:
    def __init__(self):
        self.now = 100.0

    def __call__(self):
        return self.now


def _probe(tmp_path, *, revision_id=None, policy=None, credentials=(GOOD_REF,), clock=None, max_entries=256):
    store = SolverJobStore(tmp_path / "jobs.sqlite3")
    counting = _CountingStore(store)
    resolver = DurableSolverBindingResolver(
        store=counting,
        revision_id=revision_id,
        endpoint_policy=policy or _policy(),
    )
    probe = SolverReadinessProbe(
        store=counting,
        binding_resolver=resolver,
        credential_available=lambda reference: reference in credentials,
        clock=clock or _Clock(),
        max_entries=max_entries,
    )
    return probe, store, counting


def _register(store, revision, **configuration):
    store.register_connector_binding_revision(
        workspace_id=WORKSPACE,
        binding_revision_id=revision,
        configuration=_configuration(**configuration),
        endpoint_policy=_policy(),
        registered_by="workspace-admin",
    )


def _code(probe):
    report = probe.check(workspace_id=WORKSPACE, capabilities=(_capability(),))
    return report.operations["solve_ready_route"].code


def test_probe_reports_each_binding_code_and_ready(tmp_path):
    probe, store, _counting = _probe(tmp_path)
    assert _code(probe) == "solver_binding_not_configured"

    _register(store, "rev-other", families={"other_family": ["1.0"]})
    probe.invalidate(WORKSPACE)
    assert _code(probe) == "solver_binding_incompatible"

    _register(store, "rev-a")
    probe.invalidate(WORKSPACE)
    report = probe.check(workspace_id=WORKSPACE, capabilities=(_capability(),))
    assert report.ready is True
    assert report.operations["solve_ready_route"] == OperationReadiness(ready=True)

    _register(store, "rev-b")
    probe.invalidate(WORKSPACE)
    assert _code(probe) == "solver_binding_ambiguous"

    store.disable_binding_revision("rev-b", workspace_id=WORKSPACE, disabled_by="workspace-admin")
    store.disable_binding_revision("rev-a", workspace_id=WORKSPACE, disabled_by="workspace-admin")
    _register(store, "rev-c", credential_ref="secret-ref://solver/unknown")
    probe.invalidate(WORKSPACE)
    assert _code(probe) == "solver_credential_unavailable"


def test_policy_rejected_rows_are_incompatible(tmp_path):
    probe, store, _counting = _probe(tmp_path, policy=EndpointPolicy(allowed_hosts=("other.example.net",)))
    store.register_binding_revision(
        workspace_id=WORKSPACE,
        binding_revision_id="rev-a",
        configuration=_configuration(),
    )

    assert _code(probe) == "solver_binding_incompatible"
    assert probe.workspace_readiness(WORKSPACE).code == "solver_binding_incompatible"


def test_pinned_revision_is_resolved_inside_the_workspace(tmp_path):
    probe, store, _counting = _probe(tmp_path, revision_id="rev-pinned")
    _register(store, "rev-a")
    assert _code(probe) == "solver_binding_not_configured"

    _register(store, "rev-pinned")
    probe.invalidate()
    assert _code(probe) == ""
    assert probe.workspace_readiness(WORKSPACE).ready is True


def test_mixed_families_are_ready_per_operation(tmp_path):
    probe, store, _counting = _probe(tmp_path)
    _register(store, "rev-a")
    ready = _capability("solve_ready_route")
    other = _capability("solve_other_family", family="other_family.v1", digest="b")

    report = probe.check(workspace_id=WORKSPACE, capabilities=(ready, other))

    assert report.operations["solve_ready_route"].ready is True
    assert report.operations["solve_other_family"].code == "solver_binding_incompatible"
    assert report.ready is False
    assert report.code == "solver_binding_incompatible"


def test_workspace_level_precedence_and_reasons():
    values = (
        readiness_failure("solver_credential_unavailable"),
        readiness_failure("solver_binding_incompatible"),
        readiness_failure("solver_binding_ambiguous"),
    )
    assert workspace_level(values).code == "solver_binding_ambiguous"
    assert workspace_level(values + (readiness_failure("solver_binding_not_configured"),)).code == (
        "solver_binding_not_configured"
    )
    assert workspace_level(values[:2]).code == "solver_binding_incompatible"
    assert workspace_level(values[:1]).code == "solver_credential_unavailable"
    assert workspace_level(()).ready is True
    assert workspace_level(values).reason


def test_cache_hits_within_ttl_revalidates_by_generation_and_invalidates(tmp_path):
    clock = _Clock()
    probe, store, counting = _probe(tmp_path, clock=clock)
    _register(store, "rev-a")

    assert _code(probe) == ""
    assert counting.list_calls == 1
    assert _code(probe) == ""
    assert counting.list_calls == 1

    # After the TTL an unchanged generation only extends the entry.
    clock.now += 6
    assert _code(probe) == ""
    assert counting.list_calls == 1
    assert counting.generation_calls == 2

    # Another process disables the revision: the generation moves on.
    store.disable_binding_revision("rev-a", workspace_id=WORKSPACE, disabled_by="workspace-admin")
    assert _code(probe) == ""
    clock.now += 6
    assert _code(probe) == "solver_binding_not_configured"
    assert counting.list_calls == 2

    # The routes invalidate in-process right after a mutation.
    _register(store, "rev-b")
    probe.invalidate(WORKSPACE)
    assert _code(probe) == ""
    assert counting.list_calls == 3


class _FailOnceStore(_CountingStore):
    def __init__(self, store):
        super().__init__(store)
        self.failures_left = 1

    def list_binding_revisions(self, **kwargs):
        self.list_calls += 1
        if self.failures_left:
            self.failures_left -= 1
            raise OSError("synthetic transient read failure")
        return self.store.list_binding_revisions(**kwargs)


def test_a_transient_read_failure_is_reported_but_never_cached(tmp_path):
    clock = _Clock()
    store = SolverJobStore(tmp_path / "jobs.sqlite3")
    _register(store, "rev-a")
    flaky = _FailOnceStore(store)
    resolver = DurableSolverBindingResolver(store=flaky, endpoint_policy=_policy())
    probe = SolverReadinessProbe(
        store=flaky,
        binding_resolver=resolver,
        credential_available=lambda reference: reference == GOOD_REF,
        clock=clock,
    )

    assert _code(probe) == "solver_unavailable"
    # The next lookup reads the store again instead of serving the failure.
    assert _code(probe) == ""
    flaky.failures_left = 1
    assert probe.workspace_readiness(WORKSPACE).code == "solver_unavailable"
    assert probe.workspace_readiness(WORKSPACE).ready is True
    clock.now += 600
    assert _code(probe) == ""


def test_cache_is_bounded_and_scoped_per_workspace(tmp_path):
    probe, store, counting = _probe(tmp_path, max_entries=2)
    for index in range(3):
        probe.check(workspace_id="workspace-{}".format(index), capabilities=(_capability(),))
    assert counting.list_calls == 3

    probe.check(workspace_id="workspace-0", capabilities=(_capability(),))
    assert counting.list_calls == 4
    probe.check(workspace_id="workspace-2", capabilities=(_capability(),))
    assert counting.list_calls == 4

    probe.invalidate("workspace-2")
    probe.check(workspace_id="workspace-2", capabilities=(_capability(),))
    assert counting.list_calls == 5
    probe.workspace_readiness("workspace-2")
    probe.workspace_readiness("workspace-2")
    assert counting.list_calls == 6


def test_workspace_readiness_has_no_family_check(tmp_path):
    probe, store, _counting = _probe(tmp_path)
    assert probe.workspace_readiness(WORKSPACE).code == "solver_binding_not_configured"

    _register(store, "rev-other", families={"other_family": ["1.0"]})
    probe.invalidate()
    assert probe.workspace_readiness(WORKSPACE) == OperationReadiness(ready=True)

    _register(store, "rev-other-2", families={"other_family": ["1.0"]})
    probe.invalidate()
    assert probe.workspace_readiness(WORKSPACE).code == "solver_binding_ambiguous"

    store.disable_binding_revision("rev-other-2", workspace_id=WORKSPACE, disabled_by="workspace-admin")
    _register(store, "rev-third", families={"third_family": ["1.0"]}, credential_ref="secret-ref://solver/x")
    probe.invalidate()
    result = probe.workspace_readiness(WORKSPACE)
    assert result.code == "solver_credential_unavailable"
    assert result.reason


def test_credential_presence_returns_booleans_only():
    calls = []

    def resolver(reference):
        calls.append(reference)
        if reference == "secret-ref://solver/error":
            raise RuntimeError("synthetic resolver failure")
        return "synthetic-token-value" if reference == GOOD_REF else None

    available = credential_presence(resolver)

    assert available(GOOD_REF) is True
    assert available("secret-ref://solver/other") is False
    assert available("secret-ref://solver/error") is False
    assert calls == [GOOD_REF, "secret-ref://solver/other", "secret-ref://solver/error"]


def test_current_workspace_readiness_follows_the_bound_service(monkeypatch):
    monkeypatch.setattr(readiness_module, "_BOUND_SERVICE", None)
    # Record the module's own value first so teardown restores it, not the fake.
    monkeypatch.setattr(solver_module, "_SOLVER_COORDINATION_SERVICE", None)
    assert current_workspace_readiness(WORKSPACE).code == "solver_unavailable"

    readiness_module.bind_readiness_service(SimpleNamespace())
    assert current_workspace_readiness(WORKSPACE).ready is True

    class _Probe:
        invalidated = []

        @staticmethod
        def check(**_kwargs):
            raise AssertionError("not used")

        @staticmethod
        def workspace_readiness(workspace_id):
            return readiness_failure("solver_binding_ambiguous")

        def invalidate(self, workspace_id=None):
            self.invalidated.append(workspace_id)

    probe = _Probe()
    solver_module.configure_solver_tool_service(SimpleNamespace(readiness=probe))

    assert current_workspace_readiness(WORKSPACE).code == "solver_binding_ambiguous"
    assert probe.invalidated == [None]


# Cards ---------------------------------------------------------------------


@pytest.fixture
def card_context(monkeypatch):
    capabilities = [_capability()]

    def load(**_kwargs):
        return list(capabilities)

    monkeypatch.setattr(solver_module, "_load_public_capabilities", load)

    def install(service):
        monkeypatch.setattr(solver_module, "_SOLVER_COORDINATION_SERVICE", service)
        monkeypatch.setattr(readiness_module, "_BOUND_SERVICE", service)

    return capabilities, install


def _cards():
    return solver_module.get_solver_tool_specs_for_context(
        selected_ontology_id=PACKAGE,
        selected_ontology_version=REVISION,
        workspace_id=WORKSPACE,
    )


def _real_name():
    (spec,) = solver_module.build_solver_tool_specs([_capability()])
    return spec.name


def _execute(card):
    return card.execute(args={"item_count": 2}, context=SimpleNamespace(), tool_call_id="call-ready")


@pytest.mark.parametrize(
    ("setup", "code"),
    [
        ("none", "solver_binding_not_configured"),
        ("ambiguous", "solver_binding_ambiguous"),
        ("incompatible", "solver_binding_incompatible"),
        ("credential", "solver_credential_unavailable"),
    ],
)
def test_not_ready_workspace_gets_same_named_placeholder_cards(tmp_path, card_context, setup, code):
    _capabilities, install = card_context
    probe, store, _counting = _probe(tmp_path)
    if setup == "ambiguous":
        _register(store, "rev-a")
        _register(store, "rev-b")
    elif setup == "incompatible":
        _register(store, "rev-a", families={"other_family": ["1.0"]})
    elif setup == "credential":
        _register(store, "rev-a", credential_ref="secret-ref://solver/unknown")
    install(SimpleNamespace(readiness=probe))

    (card,) = _cards()

    assert not isinstance(card, SolverToolSpec)
    assert card.name == _real_name()
    assert card.name.startswith("solve_")
    assert card.allowed_callers == {"main", "acp"}
    assert getattr(card, "global_concurrency_limit", None) is None
    assert card.schema["function"]["name"] == card.name
    outcome = _execute(card)
    assert outcome.terminal is True
    assert outcome.outcome_class == "failure_terminal"
    payload = json.loads(outcome.content)
    assert payload["code"] == code
    assert payload["retryable"] is False
    assert payload["operation_key"] == "solve_ready_route"
    assert payload["execution_mode"] == "solver_workflow"
    message = outcome.state_updates["terminal_error"]["message"]
    assert message
    assert code not in message


def test_ready_workspace_keeps_the_real_card(tmp_path, card_context):
    _capabilities, install = card_context
    probe, store, _counting = _probe(tmp_path)
    _register(store, "rev-a")
    install(SimpleNamespace(readiness=probe))

    (card,) = _cards()

    assert isinstance(card, SolverToolSpec)
    assert card.name == _real_name()
    assert card.dispatcher is not None


def test_mixed_package_swaps_only_the_unready_operation(tmp_path, card_context):
    capabilities, install = card_context
    capabilities.append(_capability("solve_other_family", family="other_family.v1", digest="b"))
    probe, store, _counting = _probe(tmp_path)
    _register(store, "rev-a")
    install(SimpleNamespace(readiness=probe))

    cards = {card.name: card for card in _cards()}

    assert len(cards) == 2
    kinds = {isinstance(card, SolverToolSpec) for card in cards.values()}
    assert kinds == {True, False}
    placeholder = next(card for card in cards.values() if not isinstance(card, SolverToolSpec))
    assert placeholder.operation_key == "solve_other_family"
    assert placeholder.code == "solver_binding_incompatible"


def test_service_without_probe_is_ready_and_missing_service_yields_unavailable_placeholders(card_context):
    _capabilities, install = card_context
    install(SimpleNamespace())
    (card,) = _cards()
    assert isinstance(card, SolverToolSpec)

    install(None)
    (placeholder,) = _cards()
    assert placeholder.name == _real_name()
    payload = json.loads(_execute(placeholder).content)
    assert payload["code"] == "solver_unavailable"
    assert payload["retryable"] is False


def test_failing_probe_degrades_to_unavailable_placeholders(card_context):
    _capabilities, install = card_context

    class _BrokenProbe:
        @staticmethod
        def check(**_kwargs):
            raise RuntimeError("synthetic readiness failure")

    install(SimpleNamespace(readiness=_BrokenProbe()))

    (card,) = _cards()

    assert card.code == "solver_unavailable"
    assert card.name == _real_name()
