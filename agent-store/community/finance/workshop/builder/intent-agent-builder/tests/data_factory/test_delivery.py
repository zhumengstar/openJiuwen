"""Delivery projection unit tests.

Legacy RPC pipeline tests (delivery paths, synthesis report, hard failure) were
removed — their coverage is now in test_fake_llm.py via install_fake_llms.
Only the pure unit test for project_delivery remains (no LLM required).
"""

from __future__ import annotations

from data_factory.delivery import project_delivery


def test_project_delivery_unit() -> None:
    proj = project_delivery(
        run_mode="sample_dedupe",
        artifacts={},
        issues=[],
    )
    assert "main_dataset" in proj["missing_required"]
    assert "dedupe_report" in proj["missing_required"]
