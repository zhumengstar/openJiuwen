# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Repository-wide static quality gates for the Consumer side.

Plugins own their own gates (``plugins/<name>/backend/tests``) built on the
same rules in ``static_quality_rules``.
"""

from __future__ import annotations

import ast
import re

from static_quality_rules import (
    assert_statements,
    boolean_term_count,
    complex_comprehensions,
    complex_predicates,
    comprehensions_in,
    dunder_import_calls,
    duplicate_exception_handlers,
    function_node,
    imported_modules,
    lambda_assignments,
    long_lines,
    multi_statement_lines,
    mutable_defaults,
    named_expressions,
    parse_tree,
    production_python_paths,
    scanned_python_paths,
    silent_pass_handlers,
    sys_path_mutations,
)

CORE_PYTHON_ROOTS = (
    "auth-server",
    "consumer",
    "deploy",
)
EXCEPTION_TARGETS = (
    "consumer/backend/api/protocols/mcp/workflow_bridge.py",
    "consumer/backend/api/routes/ontologies.py",
)
ASSERT_TEST_HELPER_TARGETS = ("consumer/backend/tests/static_quality_rules.py",)
COMPLEX_COMPREHENSION_OWNERS = (
    (
        "consumer/backend/agent/tools/registry.py",
        None,
        "get_tool_specs_for_caller",
    ),
    ("consumer/backend/agent/tools/registry.py", None, "get_tool_spec"),
)
CONTROL_COMPLEXITY_TARGETS = (
    "consumer/backend/agent/core/orchestrator.py",
    "consumer/backend/agent/tools/execution_policy.py",
    "consumer/backend/agent/tools/unavailable_capability.py",
    "consumer/backend/api/routes/ontologies.py",
    "consumer/backend/api/routes/workflows.py",
    "consumer/backend/api/protocols/mcp/workflow_bridge.py",
    "consumer/backend/ontology/ontology_catalog.py",
    "consumer/backend/ontology/package_import.py",
    "consumer/backend/persistence/execution_store.py",
    "consumer/backend/plugin_api/extensions.py",
)
PASS_HANDLER_TARGETS = (
    "consumer/backend/agent/core/orchestrator.py",
    "consumer/backend/persistence/execution_store.py",
)

# The Consumer reaches plugins only through the plugin_api registries; the
# entry-point table is the single place that may name a plugin package.
PLUGIN_PACKAGES = ("solver_coordination", "solver_contracts", "ortools_service")
PLUGIN_ENTRY_TABLE = "consumer/backend/plugin_api/extensions.py"
CORE_BOUNDARY_ROOTS = ("auth-server", "consumer")


def _core_scanned_paths():
    return scanned_python_paths(CORE_PYTHON_ROOTS)


def test_exception_handlers_do_not_repeat_parent_and_child_types():
    assert duplicate_exception_handlers(EXCEPTION_TARGETS) == []


def test_production_and_runtime_test_helpers_do_not_use_assert_statements():
    paths = production_python_paths(CORE_PYTHON_ROOTS, ASSERT_TEST_HELPER_TARGETS)
    assert assert_statements(paths) == []


def test_production_and_test_paths_avoid_named_expressions():
    assert named_expressions(_core_scanned_paths()) == []


def test_production_and_test_paths_do_not_assign_lambdas():
    assert lambda_assignments(_core_scanned_paths()) == []


def test_production_and_test_paths_do_not_call_dunder_import():
    assert dunder_import_calls(_core_scanned_paths()) == []


def test_production_and_test_paths_do_not_use_mutable_defaults():
    assert mutable_defaults(_core_scanned_paths()) == []


def test_production_and_test_python_lines_do_not_exceed_120_characters():
    assert long_lines(_core_scanned_paths()) == []


def test_production_and_test_paths_keep_one_statement_per_line():
    assert multi_statement_lines(_core_scanned_paths()) == []


def test_scanned_functions_use_explicit_loops_instead_of_comprehensions():
    assert comprehensions_in(COMPLEX_COMPREHENSION_OWNERS) == []


def test_production_and_test_paths_avoid_complex_comprehensions():
    assert complex_comprehensions(_core_scanned_paths()) == []


def test_staged_revision_manifest_checks_stay_within_boolean_term_budget():
    function = function_node(
        parse_tree("consumer/backend/api/routes/ontologies.py"),
        "_stage_and_commit_revision_file",
    )
    violations = [
        "{} terms={}".format(node.lineno, boolean_term_count(node.test))
        for node in ast.walk(function)
        if isinstance(node, ast.If) and boolean_term_count(node.test) >= 4
    ]
    assert violations == []


def test_control_predicates_stay_within_boolean_term_budget():
    assert complex_predicates(CONTROL_COMPLEXITY_TARGETS) == []


def test_production_and_test_code_does_not_extend_sys_path():
    assert sys_path_mutations(_core_scanned_paths()) == []


def test_exception_handlers_do_not_silently_pass():
    assert silent_pass_handlers(PASS_HANDLER_TARGETS) == []


def _names_plugin_package(value: str) -> bool:
    return any(package in value for package in PLUGIN_PACKAGES)


def _docstring_nodes(tree: ast.AST) -> set[int]:
    """Docstrings may cite plugin modules; only runtime strings are references."""

    owners = (ast.Module, ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)
    docstrings: set[int] = set()
    for node in ast.walk(tree):
        if not isinstance(node, owners) or not node.body:
            continue
        first = node.body[0]
        if isinstance(first, ast.Expr) and isinstance(first.value, ast.Constant):
            docstrings.add(id(first.value))
    return docstrings


def test_core_production_code_does_not_import_plugin_packages():
    violations = []
    for relative_path in production_python_paths(CORE_BOUNDARY_ROOTS):
        for line_number, module in imported_modules(parse_tree(relative_path.as_posix())):
            if module.split(".")[0] in PLUGIN_PACKAGES:
                violations.append("{}:{}:{}".format(relative_path.as_posix(), line_number, module))
    assert violations == []


def _plugin_event_strings(tree):
    for node in ast.walk(tree):
        if not isinstance(node, ast.Constant) or not isinstance(node.value, str):
            continue
        if re.fullmatch(r"solver\.\S+", node.value):
            yield node


def test_plugin_event_check_distinguishes_identifiers_from_configuration_messages():
    tree = ast.parse(
        'event_type = "solver.progress"\n'
        'EventTypeSpec("solver.completed", "done", component)\n'
        'raise ValueError("solver.enabled must be a boolean")\n'
        'raise ValueError("solver.tokenSecret name and key are required")\n'
    )
    assert {node.value for node in _plugin_event_strings(tree)} == {"solver.progress", "solver.completed"}


def test_core_production_code_declares_no_plugin_event_types():
    # Plugin event types are registered by the plugin (RuntimePlugin.event_types).
    violations = []
    for relative_path in production_python_paths(CORE_BOUNDARY_ROOTS):
        for node in _plugin_event_strings(parse_tree(relative_path.as_posix())):
            violations.append("{}:{}".format(relative_path.as_posix(), node.lineno))
    assert violations == []


def test_core_prompts_carry_no_plugin_specific_text():
    # Plugin rules reach the prompts only through prompt fragments.
    prompt_files = ("consumer/backend/agent/prompts/universal.py", "consumer/backend/agent/sub_agents/base.py")
    violations = []
    for relative_path in prompt_files:
        source = parse_tree(relative_path)
        for node in ast.walk(source):
            if not isinstance(node, ast.Constant) or not isinstance(node.value, str):
                continue
            for token in ("solver", "Solver", "solve_"):
                if token in node.value:
                    violations.append("{}:{}:{}".format(relative_path, node.lineno, token))
    assert violations == []


def test_core_production_code_names_plugin_packages_only_in_the_entry_table():
    violations = []
    for relative_path in production_python_paths(CORE_BOUNDARY_ROOTS):
        if relative_path.as_posix() == PLUGIN_ENTRY_TABLE:
            continue
        tree = parse_tree(relative_path.as_posix())
        docstrings = _docstring_nodes(tree)
        for node in ast.walk(tree):
            if not isinstance(node, ast.Constant) or not isinstance(node.value, str) or id(node) in docstrings:
                continue
            if _names_plugin_package(node.value):
                violations.append("{}:{}".format(relative_path.as_posix(), node.lineno))
    assert violations == []
