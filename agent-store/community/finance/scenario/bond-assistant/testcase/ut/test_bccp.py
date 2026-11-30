"""bond_quote 纯单元测试（无 LLM、无 HTTP）。"""

from __future__ import annotations

from bond_quote.bond_bccp import BCCP_SCHEMA_VERSION, validate_and_normalize_bccp


def test_validate_empty_bccp_rejected():
    result = validate_and_normalize_bccp({})
    assert not result.ok
    assert result.errors


def test_validate_minimal_bccp_ok():
    payload = {
        "schema_version": BCCP_SCHEMA_VERSION,
        "messages": [
            {
                "corpus_id": 1,
                "corpus_type": 2,
                "speak_time": "2026-06-02 09:00:00",
                "raw_content": "发行广告",
            },
            {
                "corpus_id": 2,
                "corpus_type": 1,
                "speaker_id": "wx1",
                "speak_time": "2026-06-02 10:00:00",
                "raw_content": "2.5% 3kw",
            },
        ],
    }
    result = validate_and_normalize_bccp(payload)
    assert result.ok, result.errors
    assert result.normalized is not None
    assert len(result.normalized["messages"]) == 2


def test_corpus_type_chinese_alias():
    payload = {
        "schema_version": BCCP_SCHEMA_VERSION,
        "messages": [
            {
                "corpus_id": 1,
                "corpus_type": "报价",
                "speaker_id": "wx1",
                "speak_time": "2026-06-02 10:00:00",
                "raw_content": "test",
            },
        ],
    }
    result = validate_and_normalize_bccp(payload)
    assert result.ok, result.errors
    assert result.normalized["messages"][0]["corpus_type"] == 1
