# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Static quality gates owned by the Solver plugin."""

from __future__ import annotations

import ast

from static_quality_rules import (
    REPOSITORY_ROOT,
    assert_statements,
    complex_comprehensions,
    complex_predicates,
    comprehensions_in,
    direct_rethrows,
    dunder_import_calls,
    duplicate_exception_handlers,
    function_node,
    imported_modules,
    lambda_assignments,
    long_lines,
    misordered_exception_handlers,
    multi_statement_lines,
    mutable_defaults,
    named_expressions,
    parse_tree,
    print_calls,
    production_python_paths,
    qualified_name,
    scanned_python_paths,
    silent_pass_handlers,
    sys_path_mutations,
)

PLUGIN_ROOTS = ("plugins/solver",)
PLUGIN_PRODUCTION_PACKAGES = (
    "plugins/solver/backend/solver_coordination",
    "plugins/solver/contracts/solver_contracts",
    "plugins/solver/engine/ortools_service",
    "plugins/solver/scripts",
)
HOST_ROOT = "consumer/backend"
HOST_FACADE = "plugin_api"
EXCEPTION_TARGETS = (
    "plugins/solver/backend/solver_coordination/assembly.py",
    "plugins/solver/backend/solver_coordination/facts/declarative_evaluator.py",
    "plugins/solver/backend/solver_coordination/facts/declarative_tables.py",
    "plugins/solver/backend/solver_coordination/facts/providers.py",
    "plugins/solver/backend/solver_coordination/facts/route_metrics.py",
    "plugins/solver/scripts/run_controlled_solver_validation.py",
    "plugins/solver/backend/solver_coordination/connectors/ortools.py",
    "plugins/solver/backend/solver_coordination/job_store.py",
    "plugins/solver/backend/solver_coordination/verification/service.py",
    "plugins/solver/contracts/solver_contracts/protocol/tck/admission.py",
    "plugins/solver/contracts/solver_contracts/protocol/tck/runner.py",
    "plugins/solver/contracts/solver_contracts/protocol/validation.py",
    "plugins/solver/contracts/solver_contracts/ortools/validation.py",
)
COMPLEX_COMPREHENSION_OWNERS = (
    (
        "plugins/solver/backend/solver_coordination/api/routes.py",
        None,
        "get_solver_history_candidate_results_api",
    ),
    (
        "plugins/solver/backend/solver_coordination/assembly.py",
        "RuntimeSolverCapabilityResolver",
        "resolve",
    ),
    (
        "plugins/solver/backend/solver_coordination/assembly.py",
        "RuntimeSolverCapabilityResolver",
        "_load_model",
    ),
    (
        "plugins/solver/backend/solver_coordination/facts/providers.py",
        "PackageEvaluationFactProvider",
        "resolve_facts",
    ),
    (
        "plugins/solver/backend/solver_coordination/facts/providers.py",
        "PackageValidationFixtureFactProvider",
        "resolve_facts",
    ),
    (
        "plugins/solver/backend/solver_coordination/facts/route_fact_worker.py",
        None,
        "_refinery_route_context",
    ),
    (
        "plugins/solver/backend/solver_coordination/candidate_results.py",
        None,
        "build_candidate_results",
    ),
    (
        "plugins/solver/backend/solver_coordination/capability_catalog.py",
        None,
        "load_solver_capability_catalog",
    ),
    (
        "plugins/solver/backend/solver_coordination/presentation_lines.py",
        None,
        "format_solver_catalog",
    ),
    (
        "plugins/solver/backend/solver_coordination/connectors/ortools.py",
        None,
        "_supported_family",
    ),
    (
        "plugins/solver/backend/solver_coordination/profiles/ordered_binary_route.py",
        "OrderedBinaryRouteInputAdapter",
        "adapt",
    ),
    (
        "plugins/solver/backend/solver_coordination/verification/ordered_binary_route.py",
        "OrderedBinaryRouteIndependentVerifier",
        "_validate_domain_certificate",
    ),
    (
        "plugins/solver/scripts/run_controlled_solver_validation.py",
        None,
        "_validate_manifest",
    ),
    ("plugins/solver/backend/solver_coordination/service.py", None, "recover_job"),
    (
        "plugins/solver/backend/solver_coordination/service.py",
        None,
        "_durable_authoritative_event_result",
    ),
    (
        "plugins/solver/backend/solver_coordination/service.py",
        None,
        "_load_frozen_artifact",
    ),
    (
        "plugins/solver/backend/solver_coordination/service.py",
        None,
        "_verify_artifact_reference",
    ),
    (
        "plugins/solver/contracts/solver_contracts/protocol/tck/runner.py",
        "ConnectorTckRunner",
        "_check_capabilities",
    ),
    ("plugins/solver/engine/ortools_service/tests/test_nine_item_golden.py", None, "_request"),
)
CONTROL_COMPLEXITY_TARGETS = (
    "plugins/solver/backend/solver_coordination/agent_tools/solver.py",
    "plugins/solver/backend/solver_coordination/api/routes.py",
    "plugins/solver/backend/solver_coordination/assembly.py",
    "plugins/solver/backend/solver_coordination/facts/declarative_evaluator.py",
    "plugins/solver/backend/solver_coordination/facts/declarative_tables.py",
    "plugins/solver/backend/solver_coordination/facts/providers.py",
    "plugins/solver/backend/solver_coordination/facts/route_fact_worker.py",
    "plugins/solver/backend/solver_coordination/facts/route_metrics.py",
    "plugins/solver/backend/solver_coordination/plugin.py",
    "plugins/solver/backend/solver_coordination/presentation_lines.py",
    "plugins/solver/scripts/run_controlled_solver_validation.py",
    "plugins/solver/backend/solver_coordination/binding_provisioning.py",
    "plugins/solver/backend/solver_coordination/bindings.py",
    "plugins/solver/backend/solver_coordination/candidate_results.py",
    "plugins/solver/backend/solver_coordination/compiler.py",
    "plugins/solver/backend/solver_coordination/connectors/endpoint_policy.py",
    "plugins/solver/backend/solver_coordination/connectors/http_transport.py",
    "plugins/solver/backend/solver_coordination/connectors/ortools.py",
    "plugins/solver/backend/solver_coordination/input_binding.py",
    "plugins/solver/backend/solver_coordination/job_orchestrator.py",
    "plugins/solver/backend/solver_coordination/job_store.py",
    "plugins/solver/backend/solver_coordination/presentation.py",
    "plugins/solver/backend/solver_coordination/profiles/input_adapter.py",
    "plugins/solver/backend/solver_coordination/profiles/ordered_binary_route.py",
    "plugins/solver/backend/solver_coordination/service.py",
    "plugins/solver/backend/solver_coordination/verification/ordered_binary_route.py",
    "plugins/solver/contracts/solver_contracts/protocol/tck/admission.py",
    "plugins/solver/contracts/solver_contracts/protocol/tck/runner.py",
    "plugins/solver/contracts/solver_contracts/ortools/validation.py",
    "plugins/solver/engine/ortools_service/config.py",
    "plugins/solver/engine/ortools_service/engine/refinery_route.py",
)
DIRECT_RETHROW_TARGETS = (
    "plugins/solver/backend/solver_coordination/api/routes.py",
    "plugins/solver/backend/solver_coordination/facts/declarative_evaluator.py",
    "plugins/solver/backend/solver_coordination/facts/declarative_tables.py",
    "plugins/solver/backend/solver_coordination/facts/providers.py",
    "plugins/solver/backend/solver_coordination/facts/route_metrics.py",
    "plugins/solver/scripts/run_controlled_solver_validation.py",
    "plugins/solver/backend/solver_coordination/binding_provisioning.py",
    "plugins/solver/backend/solver_coordination/compiler.py",
    "plugins/solver/backend/solver_coordination/presentation.py",
    "plugins/solver/backend/solver_coordination/profiles/input_adapter.py",
    "plugins/solver/backend/solver_coordination/service.py",
    "plugins/solver/backend/solver_coordination/verification/ordered_binary_route.py",
    "plugins/solver/backend/solver_coordination/verification/service.py",
    "plugins/solver/contracts/solver_contracts/protocol/validation.py",
    "plugins/solver/contracts/solver_contracts/ortools/validation.py",
)
PASS_HANDLER_TARGETS = (
    "plugins/solver/backend/solver_coordination/facts/declarative_evaluator.py",
    "plugins/solver/backend/solver_coordination/facts/declarative_tables.py",
    "plugins/solver/backend/solver_coordination/facts/route_metrics.py",
    "plugins/solver/backend/solver_coordination/connectors/endpoint_policy.py",
    "plugins/solver/backend/solver_coordination/connectors/ortools.py",
    "plugins/solver/backend/solver_coordination/job_orchestrator.py",
    "plugins/solver/backend/solver_coordination/service.py",
)
PRINT_TARGETS = (
    "plugins/solver/backend/solver_coordination/facts/route_fact_worker.py",
    "plugins/solver/scripts/run_controlled_solver_validation.py",
    "plugins/solver/contracts/solver_contracts/protocol/tck/__main__.py",
)
EXCEPTION_ORDER_TARGETS = ("plugins/solver/backend/solver_coordination/api/routes.py",)
EXCEPTION_SUBCLASS_PAIRS = (("JobStoreError", "ValueError"),)


def _plugin_scanned_paths():
    return scanned_python_paths(PLUGIN_ROOTS)


def test_solver_exception_handlers_do_not_repeat_parent_and_child_types():
    assert duplicate_exception_handlers(EXCEPTION_TARGETS) == []


def test_solver_exception_handlers_catch_subclasses_before_parent_types():
    assert misordered_exception_handlers(EXCEPTION_ORDER_TARGETS, EXCEPTION_SUBCLASS_PAIRS) == []


def test_solver_production_code_does_not_use_assert_statements():
    assert assert_statements(production_python_paths(PLUGIN_ROOTS)) == []


def test_solver_paths_avoid_named_expressions():
    assert named_expressions(_plugin_scanned_paths()) == []


def test_solver_paths_do_not_assign_lambdas():
    assert lambda_assignments(_plugin_scanned_paths()) == []


def test_solver_paths_do_not_call_dunder_import():
    assert dunder_import_calls(_plugin_scanned_paths()) == []


def test_solver_paths_do_not_use_mutable_defaults():
    assert mutable_defaults(_plugin_scanned_paths()) == []


def test_solver_python_lines_do_not_exceed_120_characters():
    assert long_lines(_plugin_scanned_paths()) == []


def test_solver_paths_keep_one_statement_per_line():
    assert multi_statement_lines(_plugin_scanned_paths()) == []


def test_solver_scanned_functions_use_explicit_loops_instead_of_comprehensions():
    assert comprehensions_in(COMPLEX_COMPREHENSION_OWNERS) == []


def test_solver_paths_avoid_complex_comprehensions():
    assert complex_comprehensions(_plugin_scanned_paths()) == []


def test_solver_control_predicates_stay_within_boolean_term_budget():
    assert complex_predicates(CONTROL_COMPLEXITY_TARGETS) == []


def test_solver_code_does_not_use_general_print_for_protocol_output():
    assert print_calls(PRINT_TARGETS) == []


def test_solver_code_does_not_extend_sys_path():
    assert sys_path_mutations(_plugin_scanned_paths()) == []


def test_solver_code_has_no_direct_exception_rethrows():
    assert direct_rethrows(DIRECT_RETHROW_TARGETS) == []


def test_solver_exception_handlers_do_not_silently_pass():
    assert silent_pass_handlers(PASS_HANDLER_TARGETS) == []


def test_special_tank_rates_are_not_recovered_through_dict_subscripts():
    function = function_node(
        parse_tree("plugins/solver/engine/ortools_service/engine/refinery_route.py"),
        "_special_tank_margins",
    )
    violations = [
        node.lineno
        for node in ast.walk(function)
        if isinstance(node, ast.Subscript) and isinstance(node.value, ast.Name) and node.value.id == "rates"
    ]
    assert violations == []


def test_recovery_uses_a_typed_fact_payload_local():
    function = function_node(
        parse_tree("plugins/solver/backend/solver_coordination/service.py"),
        "recover_job",
    )
    violations = []
    for node in ast.walk(function):
        is_frozen_payload_read = (
            isinstance(node, ast.Subscript)
            and isinstance(node.value, ast.Name)
            and node.value.id == "frozen_payloads"
            and isinstance(node.ctx, ast.Load)
        )
        if is_frozen_payload_read:
            violations.append(node.lineno)
    assert violations == []


def test_solver_service_compile_and_verify_ports_are_typed():
    service = next(
        node
        for node in ast.walk(parse_tree("plugins/solver/backend/solver_coordination/service.py"))
        if isinstance(node, ast.ClassDef) and node.name == "SolverCoordinationService"
    )
    annotations = {
        node.target.id: qualified_name(node.annotation)
        for node in service.body
        if isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name)
    }
    assert annotations["compiler"] == "ProblemCompiler"
    assert annotations["verifier"] == "IndependentVerifier"


def test_recovery_worker_return_annotation_is_not_a_string_literal():
    node = function_node(
        parse_tree("plugins/solver/backend/solver_coordination/assembly.py"),
        "start",
    )
    assert not isinstance(node.returns, ast.Constant)


def test_controlled_validation_read_only_open_declares_a_safe_mode():
    node = function_node(
        parse_tree("plugins/solver/scripts/run_controlled_solver_validation.py"),
        "_read_bounded_file",
    )
    violations = [
        call.lineno
        for call in ast.walk(node)
        if isinstance(call, ast.Call) and qualified_name(call.func) == "os.open" and len(call.args) < 3
    ]
    assert violations == []


def test_solver_service_uses_a_hardened_app_factory():
    violations = [
        node.lineno
        for node in ast.walk(parse_tree("plugins/solver/engine/ortools_service/app.py"))
        if isinstance(node, ast.Call) and qualified_name(node.func) == "Flask"
    ]
    assert violations == []


def test_package_evaluator_subprocess_declares_isolation_controls():
    calls = [
        node
        for node in ast.walk(parse_tree("plugins/solver/backend/solver_coordination/facts/providers.py"))
        if isinstance(node, ast.Call) and qualified_name(node.func) == "subprocess.run"
    ]
    assert len(calls) == 1
    call = calls[0]
    keywords = {keyword.arg: keyword.value for keyword in call.keywords}
    assert isinstance(keywords.get("shell"), ast.Constant)
    assert keywords["shell"].value is False
    assert {"input", "env", "timeout", "capture_output", "check"}.issubset(keywords)
    assert isinstance(call.args[0], ast.List)
    assert qualified_name(call.args[0].elts[0]) == "sys.executable"


def test_solver_coordination_has_no_reverse_dependency_on_agent_tools():
    root = REPOSITORY_ROOT / "plugins/solver/backend/solver_coordination"
    # agent_tools/ and facts/ adapt the host; everything else stays host-free.
    adapters = {"agent_tools", "facts"}
    offenders = []
    for path in root.rglob("*.py"):
        if path.relative_to(root).parts[0] in adapters:
            continue
        if "agent.tools" in path.read_text(encoding="utf-8"):
            offenders.append(path.relative_to(root).as_posix())
    assert offenders == []


def _host_top_level_modules() -> set[str]:
    modules = set()
    for path in (REPOSITORY_ROOT / HOST_ROOT).iterdir():
        if path.is_dir() and (path / "__init__.py").is_file():
            modules.add(path.name)
        elif path.is_file() and path.suffix == ".py":
            modules.add(path.stem)
    return modules


def test_solver_production_code_reaches_the_host_only_through_plugin_api():
    host_modules = _host_top_level_modules() - {HOST_FACADE}
    violations = []
    for relative_path in production_python_paths(PLUGIN_PRODUCTION_PACKAGES):
        for line_number, module in imported_modules(parse_tree(relative_path.as_posix())):
            if module.split(".")[0] in host_modules:
                violations.append("{}:{}:{}".format(relative_path.as_posix(), line_number, module))
    assert host_modules
    assert violations == []
