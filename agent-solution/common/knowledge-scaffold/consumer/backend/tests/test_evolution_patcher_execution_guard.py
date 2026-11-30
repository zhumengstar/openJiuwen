# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""The evolution patcher never stages patches staged apply would reject."""

from __future__ import annotations

from types import SimpleNamespace

import pytest
from agent.evolution import patcher as patcher_module
from agent.evolution.patcher import OperationPatcher, PatcherConfig
from internal_access import internal

SOLVER_OPERATION = (
    "---\nresource: operation\nkey: OP_A\n"
    "execution:\n  mode: solver_workflow\n  decision_model: route_choice\n---\n\n# OP_A\n"
)


def _patcher(monkeypatch, op_path, *, merged_markdown="# OP_A\n\nmerged"):
    patcher = OperationPatcher(buffer=object(), config=PatcherConfig())
    calls = []

    def merge(**kwargs):
        calls.append(kwargs["current_md"])
        return SimpleNamespace(new_markdown=merged_markdown, incorporated_fingerprints=["fp"], change_summary="")

    monkeypatch.setattr(patcher_module, "resolve_operation_md", lambda *_args, **_kwargs: op_path)
    monkeypatch.setattr(patcher, "_in_cooldown", lambda *_args, **_kwargs: False)
    monkeypatch.setattr(patcher, "_collect_actionable", lambda *_args, **_kwargs: [SimpleNamespace(fingerprint="fp")])
    monkeypatch.setattr(patcher, "_llm_merge", merge)
    monkeypatch.setattr(patcher, "_normalize_merged_fps", lambda *_args, **_kwargs: ["fp"])
    return patcher, calls


def _staged(op_path):
    return op_path.with_suffix(op_path.suffix + ".staged")


def test_operations_declaring_execution_are_never_sent_to_the_merge(monkeypatch, tmp_path):
    op_path = tmp_path / "example" / "versions" / "1.0.0" / "operations" / "OP_A.md"
    op_path.parent.mkdir(parents=True)
    op_path.write_text(SOLVER_OPERATION, encoding="utf-8")
    patcher, calls = _patcher(monkeypatch, op_path)

    internal(patcher).scan("example", "OP_A")

    assert calls == []
    assert not _staged(op_path).exists()


@pytest.mark.parametrize("merged", [SOLVER_OPERATION, "---\nexecution:\n  type: deterministic\n---\n"])
def test_a_merge_that_adds_an_execution_declaration_is_not_staged(monkeypatch, tmp_path, merged):
    op_path = tmp_path / "example" / "versions" / "1.0.0" / "operations" / "OP_A.md"
    op_path.parent.mkdir(parents=True)
    op_path.write_text("# OP_A\n\nplain operation\n", encoding="utf-8")
    patcher, calls = _patcher(monkeypatch, op_path, merged_markdown=merged)

    internal(patcher).scan("example", "OP_A")

    assert calls == ["# OP_A\n\nplain operation\n"]
    assert not _staged(op_path).exists()
