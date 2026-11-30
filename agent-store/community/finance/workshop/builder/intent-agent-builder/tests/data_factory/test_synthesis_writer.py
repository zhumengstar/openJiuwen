"""TEST-003: catalog + xlsx writer."""

from __future__ import annotations

from pathlib import Path

from openpyxl import load_workbook

from data_factory.synthesis.catalog import load_intent_catalog, write_candidate_xlsx
from data_factory.synthesis.generator import Sample

FIXTURE = Path(__file__).parent / "fixtures" / "acceptance_catalog.csv"


def test_load_acceptance_catalog() -> None:
    intents = load_intent_catalog(FIXTURE)
    assert [i["intent_name"] for i in intents] == ["查余额", "转账"]


def test_write_candidate_xlsx(tmp_path: Path) -> None:
    samples = [
        Sample(query="a", context="", intentlist=["查余额"]),
        Sample(query="b", context="", intentlist=["转账"]),
    ]
    path = write_candidate_xlsx(tmp_path / "c.xlsx", samples)
    wb = load_workbook(path, read_only=True)
    rows = list(wb.active.iter_rows(values_only=True))
    assert rows[0] == ("query", "context", "intentlist")
    assert rows[1][0] == "a"
    assert (rows[1][1] or "") == ""
    assert "查余额" in str(rows[1][2])
