# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.

"""Shared pytest fixtures for bond-assistant e2e regression（Skill 解析）。"""

from __future__ import annotations

import logging
import os
from pathlib import Path

import pandas as pd
import pytest
from bond_quote.bond_bccp import BCCP_SCHEMA_VERSION, validate_and_normalize_bccp
from mcp_client import parse_bccp_via_mcp

logger = logging.getLogger(__name__)

_bond_root = Path(__file__).resolve().parents[2]
_env_file = _bond_root / ".env"
if _env_file.is_file():
    try:
        from dotenv import load_dotenv

        load_dotenv(_env_file, override=False)
    except ImportError as exc:
        logger.debug("python-dotenv unavailable: %s", exc)

GRID_COLUMNS = [
    "message_id",
    "corpus_id",
    "corpus_type",
    "speaker_id",
    "speaker_name",
    "institution_name",
    "speak_time",
    "raw_content",
]

# 小广告 merged_context / parse_result 可断言字段
AD_CONTEXT_KEYS = (
    "issuer_name",
    "issue_code",
    "credit_rating",
    "issue_scale",
    "issue_date",
    "bookrunner",
    "payment_date",
)

# 报价行匹配时忽略的字段（LLM 不稳定或业务不要求 golden）
QUOTE_SKIP_KEYS = frozenset({"limit_ratio"})

# 录制 expected.json 时写入的报价字段（不含 limit_ratio）
QUOTE_RECORD_KEYS = (
    "speaker_name",
    "institution_name",
    "tranche_name",
    "bid_rate",
    "bid_quantity",
    "account",
    "volume_raw",
    "avoid_institution",
    "custom_remark",
    "holding_type",
    "status",
)


@pytest.fixture(scope="session", autouse=True)
def _require_parse_upstream():
    """E2E 须配置LLM（BOND_QUOTE_API_*）。"""
    missing = [
        k
        for k in ("BOND_QUOTE_API_URL", "BOND_QUOTE_API_KEY", "BOND_QUOTE_MODEL_ID")
        if not (os.environ.get(k) or "").strip()
    ]
    if missing:
        pytest.skip("未设置 %s，跳过 e2e" % ", ".join(missing))


@pytest.fixture(scope="session")
def parse_service():
    """通过 Skill 解析：local_api.batch。"""

    def _run(bccp: dict) -> dict:
        return parse_bccp_via_mcp(bccp)

    return _run


def xlsx_to_bccp(path: Path) -> dict:
    df = pd.read_excel(path, engine="openpyxl")
    for col in GRID_COLUMNS:
        if col not in df.columns:
            df[col] = ""
    rows = []
    for _, row in df.iterrows():
        item = {}
        for col in GRID_COLUMNS:
            val = row.get(col)
            if pd.isna(val):
                val = ""
            item[col] = val
        rows.append(item)
    payload = {"schema_version": BCCP_SCHEMA_VERSION, "messages": rows}
    result = validate_and_normalize_bccp(payload)
    if not result.ok:
        raise ValueError("Invalid BCCP from %s: %s" % (path, "; ".join(result.errors)))
    return result.normalized


@pytest.fixture
def input_bccp():

    def _load(xlsx_path: Path) -> dict:
        return xlsx_to_bccp(xlsx_path)

    return _load


def _norm_val(val, field: str | None = None):
    if val is None:
        return ""
    if isinstance(val, float):
        s = ("%f" % val).rstrip("0").rstrip(".")
    else:
        s = str(val).strip()
    if field == "issue_scale":
        s = s.replace("亿元", "亿")
    return s


def flat_merged_context(result: dict) -> dict:
    """从 batch 响应提取可断言的发行上下文字段。"""
    ad = result.get("advertisement") or {}
    ctx = ad.get("merged_context") or result.get("merged_context") or {}
    if not isinstance(ctx, dict):
        return {}
    room = ctx.get("room") or {}
    out: dict = {}
    for key in AD_CONTEXT_KEYS:
        val = ctx.get(key)
        if val in (None, ""):
            val = room.get(key)
        if val not in (None, ""):
            out[key] = val
    if not out.get("issuer_name"):
        issuer = ctx.get("issuer")
        if issuer not in (None, ""):
            out["issuer_name"] = issuer
    return out


def ad_items_for_expected(result: dict) -> list[dict]:
    """提取小广告 items 中成功项的 parse_result（用于 expected 录制）。"""
    rows = []
    for it in (result.get("advertisement") or {}).get("items") or []:
        if not it.get("success"):
            continue
        pr = it.get("parse_result") or {}
        parse_result = {k: pr[k] for k in AD_CONTEXT_KEYS if pr.get(k) not in (None, "")}
        row: dict = {
            "corpus_id": it.get("corpus_id"),
            "success": True,
        }
        if parse_result:
            row["parse_result"] = parse_result
        rows.append(row)
    return rows


def quote_row_for_expected(row: dict) -> dict:
    out = {}
    for key in QUOTE_RECORD_KEYS:
        val = row.get(key)
        if val is None or val == "":
            continue
        out[key] = val
    return out


def _require(condition: bool, message: str = "") -> None:
    if not condition:
        raise AssertionError(message)


def _expected_advertisement(expected: dict) -> dict:
    ad = expected.get("advertisement")
    return ad if isinstance(ad, dict) else {}


def _match_row(got: dict, exp: dict) -> bool:
    for key, val in exp.items():
        if key in QUOTE_SKIP_KEYS:
            continue
        g = got.get(key)
        if key in ("bid_rate", "bid_quantity") and val is not None and g is not None:
            try:
                if abs(float(g) - float(val)) > 1e-6:
                    return False
                continue
            except (TypeError, ValueError) as exc_inner:
                logger.debug("non-numeric bid field %s: %s", key, exc_inner)
        if _norm_val(g) != _norm_val(val):
            return False
    return True


def _assert_advertisement(result: dict, expected: dict, bccp: dict | None = None) -> None:
    exp_ad = _expected_advertisement(expected)
    ad_msgs = sum(1 for m in (bccp or {}).get("messages") or [] if m.get("corpus_type") == 2)
    summary = result.get("summary") or {}
    got_ad = result.get("advertisement") or {}

    if not exp_ad and not ad_msgs:
        return

    if ad_msgs:
        _require(int(summary.get("ad_success") or 0) >= 1, "小广告解析失败 summary=%s" % summary)

    exp_ad_success = exp_ad.get("ad_success")
    if exp_ad_success is not None:
        _require(int(summary.get("ad_success") or 0) == int(exp_ad_success), str(summary))

    exp_ctx = exp_ad.get("merged_context")
    if isinstance(exp_ctx, dict) and exp_ctx:
        got_ctx = flat_merged_context(result)
        _require(bool(got_ctx), "响应缺少 advertisement.merged_context")
        for key, val in exp_ctx.items():
            if key not in AD_CONTEXT_KEYS or val in (None, ""):
                continue
            _require(key in got_ctx, "merged_context 缺少字段 %s（got=%r）" % (key, got_ctx))
            _require(
                _norm_val(got_ctx.get(key), key) == _norm_val(val, key),
                "advertisement.merged_context.%s: got %r expected %r" % (key, got_ctx.get(key), val),
            )

    exp_items = exp_ad.get("items") or []
    if exp_items:
        got_items = got_ad.get("items") or []
        for exp_it in exp_items:
            cid = exp_it.get("corpus_id")
            got_it = next((x for x in got_items if x.get("corpus_id") == cid), None)
            _require(got_it is not None, "advertisement.items 缺少 corpus_id=%r" % cid)
            _require(
                got_it.get("success") is True,
                "小广告 corpus_id=%r 解析失败: %s" % (cid, got_it.get("error_message")),
            )
            exp_pr = exp_it.get("parse_result") or {}
            got_pr = got_it.get("parse_result") or {}
            for key, val in exp_pr.items():
                if key not in AD_CONTEXT_KEYS or val in (None, ""):
                    continue
                _require(
                    _norm_val(got_pr.get(key), key) == _norm_val(val, key),
                    "advertisement.items[%r].parse_result.%s: got %r expected %r" % (cid, key, got_pr.get(key), val),
                )


def _assert_quotes(result: dict, expected: dict) -> None:
    quotes = result.get("quotes_table")
    quotes_obj = result.get("quotes")
    if quotes is None and isinstance(quotes_obj, dict):
        quotes = quotes_obj.get("quotes_table")
    quotes = quotes or []

    exp_count = expected.get("quote_count")
    if exp_count is not None:
        _require(len(quotes) == int(exp_count), str(quotes))

    exp_rows = expected.get("quotes") or []
    if not exp_rows:
        return

    if expected.get("match_mode") == "unordered":
        remaining = list(quotes)
        for exp in exp_rows:
            idx = next((i for i, g in enumerate(remaining) if _match_row(g, exp)), None)
            _require(idx is not None, "no match for expected row %r in %r" % (exp, remaining))
            remaining.pop(idx)
        _require(not remaining, "unexpected extra quote rows: %r" % remaining)
        return

    for idx, exp in enumerate(exp_rows):
        _require(idx < len(quotes), "missing quote row %d" % idx)
        _require(
            _match_row(quotes[idx], exp),
            "row %d mismatch: got %r expected %r" % (idx, quotes[idx], exp),
        )


def _assert_parse_result(result: dict, expected: dict, bccp: dict | None = None) -> None:
    _assert_advertisement(result, expected, bccp=bccp)
    _assert_quotes(result, expected)


@pytest.fixture
def assert_quotes_fn():
    return _assert_quotes


@pytest.fixture
def assert_parse_fn():

    def _run(result: dict, expected: dict, bccp: dict | None = None) -> None:
        _assert_parse_result(result, expected, bccp=bccp)

    return _run
