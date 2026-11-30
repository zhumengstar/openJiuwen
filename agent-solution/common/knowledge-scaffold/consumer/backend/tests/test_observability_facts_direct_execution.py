# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""A direct script execution bypasses the model loop but is recorded like any other run."""

from __future__ import annotations

import json
from pathlib import Path
from types import SimpleNamespace

import agent.direct_execution.runner as direct_runner_module
import pytest
from agent.direct_execution.models import RouteDecision, RuntimeContext
from agent.runtime.contracts import RuntimeInvocationContext
from integration.observability import (
    compose_run_observer,
    record_run_ended,
    record_run_queued,
    record_run_started,
)
from integration.observability.facts import runtime as facts_runtime
from integration.observability.facts.recorder import FactRecorder
from integration.observability.facts.schema import FactEvent
from integration.observability.facts.writer import FactWriter, wait_until_idle


def _context(run_id: str) -> RuntimeInvocationContext:
    return RuntimeInvocationContext(
        run_id=run_id,
        session_id="session-direct",
        turn_id=1,
        workspace_id="workspace-direct",
        username="operator-direct",
        query="run the synthetic operation",
        arguments={"selected_ontology_id": "knowledge_package_demo", "selected_ontology_version": "1.0.0"},
        history_messages=[],
    )


def _read(log_dir: Path, stem: str) -> list[dict]:
    return [
        json.loads(line)
        for path in sorted(log_dir.glob("{}-*.jsonl".format(stem)))
        for line in path.read_text(encoding="utf-8").splitlines()
    ]


@pytest.fixture
def facts(tmp_path, monkeypatch):
    """Install a process recorder writing every workspace into one directory."""
    facts_dir = tmp_path / "facts"
    facts_dir.mkdir()
    writer = FactWriter(detail_capacity=1000, summary_capacity=100)
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: facts_dir)
    monkeypatch.setattr(facts_runtime, "_recorder", recorder)
    monkeypatch.setattr(facts_runtime, "_closed", False)
    yield SimpleNamespace(dir=facts_dir, writer=writer)
    recorder.close(timeout=2.0)


def _flushed(facts) -> tuple[list[dict], dict]:
    assert wait_until_idle(facts.writer)
    [summary] = _read(facts.dir, "runs")
    return _read(facts.dir, "events"), summary


def test_a_direct_script_run_is_recorded_with_its_script_call(facts, monkeypatch, tmp_path):
    ontology_dir = tmp_path / "runtime" / "ontologies" / "knowledge_package_demo"
    (ontology_dir / "scripts").mkdir(parents=True)
    (ontology_dir / "scripts" / "operation.py").write_text("print('unused')\n", encoding="utf-8")
    monkeypatch.setattr(
        direct_runner_module,
        "get_ontology_manifest",
        lambda *args, **kwargs: (SimpleNamespace(id="knowledge_package_demo", ontology_dir=str(ontology_dir)), None),
    )
    monkeypatch.setattr(direct_runner_module, "_build_script_env_overrides", lambda **kwargs: {})
    monkeypatch.setattr(
        direct_runner_module,
        "execute_script_pipeline",
        lambda **kwargs: SimpleNamespace(output="ok", is_error=False),
    )
    context = _context("run-direct-script")
    record_run_queued(context)
    record_run_started(context)

    # The execution service hands the runner an observer that only records facts.
    _events, result = direct_runner_module.run_direct_script(
        RouteDecision(
            route="direct_script",
            reason="test",
            confidence=1.0,
            ontology_id="knowledge_package_demo",
            operation_key="run",
            script_entry={"_script_path": "scripts/operation.py", "arguments": [], "parameters": [],
                          "data_access": "none"},
        ),
        RuntimeContext(
            session_id=context.session_id,
            run_id=context.run_id,
            turn_id=context.turn_id,
            workspace_id=context.workspace_id,
            selected_ontology_id="knowledge_package_demo",
        ),
        project_root=str(tmp_path / "runtime"),
        observer=compose_run_observer(None, context.run_id),
    )
    record_run_ended(context.run_id, status="completed")
    events, summary = _flushed(facts)

    assert result.status == "success"
    assert (summary["status"], summary["entry"], summary["complete"]) == ("success", "chat", True)
    assert summary["tools"]["calls"] == 1
    [tool] = [record for record in events if record["event"] == FactEvent.TOOL_ENDED]
    assert tool["status"] == "success"
    assert tool["attrs"]["tool_name"] in summary["tools"]["by_name"]
    assert sum(summary["breakdown"].values()) == summary["duration_ms"]
