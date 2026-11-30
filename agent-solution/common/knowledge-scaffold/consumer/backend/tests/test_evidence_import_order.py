# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Evidence leaf modules import cleanly first and never pull in agent.tools."""

from __future__ import annotations

import ast
import os
import subprocess
import sys
from pathlib import Path

import pytest

BACKEND_DIR = Path(__file__).resolve().parents[1]
LEAF_MODULES = (
    "agent.core.shared.evidence_receipts",
    "agent.core.shared.tool_outcome_status",
)


def _run_python(code: str, tmp_path: Path) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env["PYTHONPATH"] = os.pathsep.join(filter(None, [str(BACKEND_DIR), os.environ.get("PYTHONPATH", "")]))
    return subprocess.run(
        [sys.executable, "-c", code],
        cwd=tmp_path,
        env=env,
        capture_output=True,
        text=True,
        timeout=180,
        check=False,
    )


@pytest.mark.parametrize(
    "module",
    [
        "agent.core.shared.runtime_fact_projector",
        "agent.core.shared.evidence_receipts",
        "agent.runtime.service",
    ],
)
def test_module_imports_first_in_a_fresh_interpreter(module, tmp_path):
    completed = _run_python("import {}".format(module), tmp_path)
    assert completed.returncode == 0, completed.stderr[-2000:]


def test_leaf_modules_do_not_load_agent_tools(tmp_path):
    code = (
        "import sys\n"
        "import {}\n"
        "loaded = sorted(name for name in sys.modules if name == 'agent.tools' or name.startswith('agent.tools.'))\n"
        "print(','.join(loaded))\n"
    ).format(", ".join(LEAF_MODULES))
    completed = _run_python(code, tmp_path)
    assert completed.returncode == 0, completed.stderr[-2000:]
    assert completed.stdout.strip() == ""


@pytest.mark.parametrize("module", LEAF_MODULES)
def test_leaf_module_level_imports_exclude_agent_tools(module):
    source = (BACKEND_DIR / Path(*module.split("."))).with_suffix(".py")
    tree = ast.parse(source.read_text(encoding="utf-8"))
    imported = []
    for node in tree.body:
        if isinstance(node, ast.Import):
            imported.extend(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            imported.append(node.module or "")
    assert imported
    assert not [name for name in imported if name == "agent.tools" or name.startswith("agent.tools.")]
