"""Parse regression for test-case-005 (room004, 1 ad + 1 quote)."""

import json
from pathlib import Path

import pytest

CASE_DIR = Path(__file__).parent
INPUT_XLSX = CASE_DIR / "input.xlsx"
EXPECTED_JSON = CASE_DIR / "expected.json"


def test_parse(input_bccp, parse_service, assert_parse_fn):
    if not EXPECTED_JSON.is_file():
        pytest.skip("expected.json not recorded yet")
    expected = json.loads(EXPECTED_JSON.read_text(encoding="utf-8"))
    if expected.get("_note") and expected.get("quote_count") is None and not expected.get("quotes"):
        pytest.skip("expected.json is placeholder; record golden output first")
    bccp = input_bccp(INPUT_XLSX)
    result = parse_service(bccp)
    assert_parse_fn(result, expected, bccp=bccp)
