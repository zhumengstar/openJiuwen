# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Architecture contracts for the single script execution core.

These tests fail when the two entries drift apart again: they pin the direction
of the dependencies, the single process boundary, and the parity of the CLI both
entries hand to the core.
"""

from __future__ import annotations

import ast
import os
from pathlib import Path
import subprocess
import sys

import pytest
from agent.direct_execution.models import RuntimeContext
from agent.script_execution.binding import bind_script_cli_args


def build_direct_cli_args(*, script_args=(), script_parameters=(), business_arguments=None,
                          runtime_context=None, canonicalize_structured=False):
    binding = bind_script_cli_args(
        script_args=script_args,
        script_parameters=script_parameters,
        arguments=business_arguments,
        runtime_context=runtime_context,
        canonicalize_structured=canonicalize_structured,
    )
    if binding.invalid:
        return [], [], binding.invalid[0]
    return list(binding.cli_args), list(binding.missing), None


def build_tool_cli_args(*, script_args=(), script_parameters=(), arguments=None,
                        runtime_context=None):
    binding = bind_script_cli_args(
        script_args=script_args,
        script_parameters=script_parameters,
        arguments=arguments,
        runtime_context=runtime_context,
    )
    return list(binding.cli_args), list(binding.missing), list(binding.invalid)

REPO_ROOT = Path(__file__).resolve().parents[2]
BACKEND_ROOT = REPO_ROOT / "backend"
CORE_ROOT = BACKEND_ROOT / "agent/script_execution"
TOOL_ENTRY = BACKEND_ROOT / "agent/tools/execute_script.py"
DIRECT_ROOT = BACKEND_ROOT / "agent/direct_execution"
TOOL_ENTRY_MODULE = "agent.tools.execute_script"


def _imported_modules(path: Path) -> set:
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    modules = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            modules.update(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
            modules.add(str(node.module))
    return modules


def _imported_names(path: Path) -> set:
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    names = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            names.update(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            names.update(alias.name for alias in node.names)
    return names


def _called_names(path: Path) -> set:
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    called = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Name):
            called.add(node.func.id)
    return called


def test_the_direct_entries_do_not_reach_into_the_agent_tool_entry():
    violations = []
    for path in sorted(DIRECT_ROOT.rglob("*.py")):
        for module in _imported_modules(path):
            if module == TOOL_ENTRY_MODULE or module.startswith(TOOL_ENTRY_MODULE + "."):
                violations.append("{}: {}".format(path.name, module))
    assert violations == []


def test_the_execution_core_does_not_reach_into_the_agent_tool_entry():
    violations = []
    for path in sorted(CORE_ROOT.rglob("*.py")):
        for module in _imported_modules(path):
            if module == TOOL_ENTRY_MODULE or module.startswith(TOOL_ENTRY_MODULE + "."):
                violations.append("{}: {}".format(path.name, module))
    assert violations == []


def test_every_entry_routes_through_the_shared_execution_pipeline():
    entry_points = (
        TOOL_ENTRY,
        DIRECT_ROOT / "service.py",
        DIRECT_ROOT / "runner.py",
    )
    for path in entry_points:
        assert "execute_script_pipeline" in _imported_names(path), path.name
        assert "execute_script_pipeline" in _called_names(path), path.name


def test_only_the_execution_core_owns_the_process_boundary():
    """Neither entry may spawn a process or drive the sandbox executor itself."""
    for path in (TOOL_ENTRY, *sorted(DIRECT_ROOT.rglob("*.py"))):
        names = _imported_names(path)
        assert "subprocess" not in names, path.name
        assert "SandboxScriptExecutor" not in names, path.name

    assert "subprocess" in _imported_names(CORE_ROOT / "process.py")
    assert "SandboxScriptExecutor" in _imported_names(CORE_ROOT / "process.py")


def test_the_core_can_be_imported_before_the_tool_layer(tmp_path):
    """The core must not depend on ``agent.tools`` being imported first.

    The agent tool layer imports the core, so a module-level import back into
    ``agent.tools.execute_script`` used to make the import order matter.
    """
    environment = dict(os.environ)
    environment["LOG_DIR"] = str(tmp_path / "logs")
    # The child runs from REPO_ROOT, so an inherited relative PYTHONPATH (such as
    # ``PYTHONPATH=.`` set in the backend directory) no longer reaches the backend.
    inherited_path = environment.get("PYTHONPATH", "")
    environment["PYTHONPATH"] = os.pathsep.join(filter(None, (str(BACKEND_ROOT), inherited_path)))
    completed = subprocess.run(
        [
            sys.executable,
            "-c",
            "import agent.script_execution.process as process; "
            "import agent.script_execution.environment as environment; "
            "import agent.tools.execute_script as execute_script; "
            "print(process.execute_script_process.__name__, environment.BACKEND_DIR.name, "
            "execute_script.EXECUTE_SCRIPT_TOOL_SCHEMA['function']['name'])",
        ],
        cwd=str(REPO_ROOT),
        env=environment,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=180,
    )
    assert completed.returncode == 0, completed.stderr
    assert "execute_script_process backend execute_script" in completed.stdout


PARITY_CASES = (
    (
        "structured-catalog",
        (),
        (
            {
                "name": "session_id",
                "flag": "--session-id",
                "runtime": True,
                "required": True,
            },
            {
                "name": "payload",
                "flag": "--payload",
                "type": "object",
                "required": True,
            },
        ),
        {"payload": {"records": [1, 2]}},
    ),
    (
        "legacy-catalog",
        ("--mode", "<mode>", "--payload", "<payload>"),
        (),
        {"mode": "standard", "payload": "value"},
    ),
    (
        "missing-required",
        ("--code", "<code>", "--payload", "<payload>"),
        (),
        {"code": "CODE-1"},
    ),
    (
        "structured-boolean-and-defaults",
        (),
        (
            {
                "name": "payload",
                "flag": "--payload",
                "type": "string",
                "required": True,
                "default": "payload_demo",
            },
            {
                "name": "verbose",
                "flag": "--verbose",
                "type": "boolean",
                "action": "store_true",
                "required": False,
                "default": True,
            },
        ),
        {},
    ),
)


@pytest.mark.parametrize(
    "label,script_args,script_parameters,arguments",
    PARITY_CASES,
    ids=[case[0] for case in PARITY_CASES],
)
def test_both_entries_bind_the_same_cli_for_the_same_inputs(
    label,
    script_args,
    script_parameters,
    arguments,
):
    runtime_context = RuntimeContext(
        session_id="session_demo",
        run_id="run_demo",
        turn_id=1,
        workspace_id="workspace_demo",
        selected_ontology_id="knowledge_package_demo",
    )
    tool_args, tool_missing, tool_invalid = build_tool_cli_args(
        script_args=script_args,
        script_parameters=script_parameters,
        arguments=arguments,
        runtime_context=runtime_context,
    )
    direct_args, direct_missing, direct_error = build_direct_cli_args(
        script_args=script_args,
        script_parameters=script_parameters,
        business_arguments=dict(arguments),
        runtime_context=runtime_context,
    )

    assert tool_invalid == [], label
    assert direct_error is None, label
    assert tool_missing == direct_missing, label
    assert tool_args == direct_args, label


def test_both_entries_report_an_undeclared_argument_the_same_way():
    """An argument the catalog does not declare must not reach the script silently."""
    structured = ({"name": "code", "flag": "--code", "type": "string", "required": True},)
    arguments = {"code": "CODE-1", "forged": "value"}

    _tool_args, _tool_missing, tool_invalid = build_tool_cli_args(
        script_args=(),
        script_parameters=structured,
        arguments=arguments,
    )
    direct_args, _direct_missing, direct_error = build_direct_cli_args(
        script_args=(),
        script_parameters=structured,
        business_arguments=dict(arguments),
    )

    assert tool_invalid and tool_invalid[0].startswith("Unknown argument")
    assert direct_error == tool_invalid[0]
    assert direct_args == []


def test_both_entries_reject_arguments_for_a_parameterless_operation():
    tool_args, _tool_missing, tool_invalid = build_tool_cli_args(
        script_args=(),
        script_parameters=(),
        arguments={"code": "CODE-1"},
    )
    direct_args, _direct_missing, direct_error = build_direct_cli_args(
        script_args=(),
        business_arguments={"code": "CODE-1"},
    )

    assert tool_args == []
    assert tool_invalid == ["Operation 'code' declares no parameters"]
    assert direct_args == []
    assert direct_error == tool_invalid[0]


def test_both_entries_ignore_undeclared_extras_for_a_legacy_catalog():
    """Legacy catalogs keep their lenient behaviour on both sides (accepted delta)."""
    tool_args, _tool_missing, tool_invalid = build_tool_cli_args(
        script_args=("--code", "<code>"),
        script_parameters=(),
        arguments={"code": "CODE-1", "forged": "value"},
    )
    direct_args, _direct_missing, direct_error = build_direct_cli_args(
        script_args=("--code", "<code>"),
        business_arguments={"code": "CODE-1", "forged": "value"},
    )

    assert tool_invalid == []
    assert direct_error is None
    assert tool_args == direct_args == ["--code", "CODE-1"]
