from pathlib import Path

from task_discovery_builder.evaluation import (
    RealPathReplayExecutor,
    ReplayCase,
    ReplayManifest,
    ResolvedReplayInput,
)
from task_discovery_builder.governance import (
    ActiveRoutingPolicyResolver,
    EnvironmentTier,
    GovernanceStore,
    ReleaseGovernance,
    ReplayExpectation,
    RoutingPolicyRegistry,
    compare_reports,
    evaluate_replay,
)
from task_discovery_builder.query import QueryRequest, build_reference_query_service
from task_discovery_builder.routing_policy import (
    ConditionKind,
    PolicyCondition,
    PolicyRule,
    PolicyVersion,
    RoutingAction,
    question_sha256,
)
from task_discovery_builder.source import AccessContext


QUESTION = "示例流程当前执行人是谁"
CATALOG = (
    "news",
    "logistics",
    "wiki",
    "document",
    "calendar",
    "todo",
    "mail",
    "people",
)


def _context() -> AccessContext:
    return AccessContext(
        tenant_id="bank-demo",
        principal_id="user-001",
        purpose="task-discovery",
        scopes=(
            "workcase:read",
            "governance:routing:read",
            "governance:routing:edit",
            "governance:routing:publish",
        ),
        policy_version="access-v1",
        request_id="feat028-integration",
    )


def _policy(version: str, *, governed: bool) -> PolicyVersion:
    rules = ()
    if governed:
        condition = PolicyCondition(
            kind=ConditionKind.EXACT_QUESTION,
            question_sha256=question_sha256(QUESTION),
        )
        rules = (
            PolicyRule(
                rule_id="dual-core-people-required",
                condition=condition,
                action=RoutingAction.REQUIRED,
                source_ids=("people",),
                reason_code="business-owner-source",
            ),
            PolicyRule(
                rule_id="dual-core-news-excluded",
                condition=condition,
                action=RoutingAction.EXCLUDED,
                source_ids=("news",),
                reason_code="business-unrelated-source",
            ),
        )
    return PolicyVersion(
        policy_id="feat028-routing",
        version=version,
        tenant_id="bank-demo",
        purpose="task-discovery",
        owner_id="business-owner",
        source_catalog_version="catalog-v1",
        rules=rules,
        provenance="integration-test",
    )


class _ProtectedResolver:
    @staticmethod
    def resolve(case: ReplayCase) -> ResolvedReplayInput:
        return ResolvedReplayInput(
            case_id=case.case_id,
            question=QUESTION,
            principal_id="user-001",
            scopes=("workcase:read",),
        )


def _manifest(version: str, digest: str) -> ReplayManifest:
    return ReplayManifest(
        manifest_id=f"feat028-{version}",
        suite_id="feat028-routing-suite",
        suite_version="v1",
        tenant_id="bank-demo",
        purpose="task-discovery",
        source_snapshot_ref="reference-data-v1",
        source_catalog_version="catalog-v1",
        policy_digest=digest,
        model_refs=("reference-router", "reference-answer"),
        code_revision="feat028-integration",
        cases=(ReplayCase(
            case_id="dual-core",
            question_ref="protected:dual-core",
            test_principal_ref="principal:user-001",
        ),),
    )


def test_governed_policy_query_replay_comparison_and_rollback(tmp_path) -> None:
    context = _context()
    store = GovernanceStore(tmp_path / "governance.db")
    registry = RoutingPolicyRegistry(store, ReleaseGovernance(store))
    baseline_policy = registry.publish_version(
        context=context,
        policy=_policy("v1", governed=False),
        source_catalog=CATALOG,
    )
    candidate_policy = registry.publish_version(
        context=context,
        policy=_policy("v2", governed=True),
        source_catalog=CATALOG,
    )
    registry.activate(
        context=context,
        policy_id="feat028-routing",
        version="v1",
        source_catalog=CATALOG,
        environment=EnvironmentTier.REFERENCE,
        expected_revision=0,
        operation_key="baseline-v1",
    )

    fixture = (
        Path(__file__).resolve().parents[2]
        / "src/task_discovery_builder/webui/data/task_query_scenarios.json"
    )
    service = build_reference_query_service(
        tmp_path / "query",
        fixture,
        routing_policy_resolver=ActiveRoutingPolicyResolver(
            registry,
            environment=EnvironmentTier.REFERENCE,
            source_catalog=CATALOG,
        ),
    )
    executor = RealPathReplayExecutor(service, _ProtectedResolver())
    baseline_manifest = _manifest("v1", baseline_policy.digest)
    baseline_run = executor.execute(baseline_manifest, operation_key="baseline")
    baseline_report = evaluate_replay(
        baseline_manifest,
        baseline_run,
        (ReplayExpectation(case_id="dual-core", expected_sources=("people",)),),
    )

    registry.activate(
        context=context,
        policy_id="feat028-routing",
        version="v2",
        source_catalog=CATALOG,
        environment=EnvironmentTier.REFERENCE,
        expected_revision=1,
        operation_key="candidate-v2",
    )
    answer = service.execute(QueryRequest(
        query_id="candidate-query",
        idempotency_key="candidate-query-v2",
        question=QUESTION,
        tenant_id="bank-demo",
        principal_id="user-001",
        purpose="task-discovery",
        scopes=("workcase:read",),
    ))
    assert answer.versions["business_routing_policy_digest"] == candidate_policy.digest
    first_round = answer.route_receipts[0]
    people = next(item for item in first_round.evaluated if item.source_kind == "people")
    news = next(item for item in first_round.evaluated if item.source_kind == "news")
    assert people.selected and people.policy_action == "required"
    assert not news.selected and news.policy_action == "excluded"

    candidate_manifest = _manifest("v2", candidate_policy.digest)
    candidate_run = executor.execute(candidate_manifest, operation_key="candidate")
    candidate_report = evaluate_replay(
        candidate_manifest,
        candidate_run,
        (ReplayExpectation(case_id="dual-core", expected_sources=("people",)),),
    )
    comparison = compare_reports(
        baseline_manifest,
        baseline_report,
        candidate_manifest,
        candidate_report,
    )
    assert comparison.comparable
    assert comparison.requires_release_admission
    assert not comparison.automatically_promoted

    rollback = registry.activate(
        context=context,
        policy_id="feat028-routing",
        version="v1",
        source_catalog=CATALOG,
        environment=EnvironmentTier.REFERENCE,
        expected_revision=2,
        operation_key="rollback-v1",
    )
    assert rollback.policy_digest == baseline_policy.digest
    assert rollback.revision == 3
