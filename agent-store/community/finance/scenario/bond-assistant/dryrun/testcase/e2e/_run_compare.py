"""一次性跑 001~010：Skill 解析 + 对比 expected（不写库）。"""

from __future__ import annotations

import json
import os
import sys
from pathlib import Path

import bootstrap_paths  # noqa: F401
from cli_log import setup_cli_logging
from conftest import (
    _match_row,
    _norm_val,
    flat_merged_context,
    xlsx_to_bccp,
)
from mcp_client import parse_bccp_via_mcp, parse_upstream_url

E2E = Path(__file__).resolve().parent


def _ad_mismatch(expected: dict, actual: dict) -> list[str]:
    exp_ad = expected.get("advertisement") or {}
    if not isinstance(exp_ad, dict):
        return []
    errs: list[str] = []
    summary = actual.get("summary") or {}
    if exp_ad.get("ad_success") is not None:
        if int(summary.get("ad_success") or 0) != int(exp_ad["ad_success"]):
            errs.append("ad_success: got %s expected %s" % (summary.get("ad_success"), exp_ad["ad_success"]))
    exp_ctx = exp_ad.get("merged_context")
    if isinstance(exp_ctx, dict):
        got_ctx = flat_merged_context(actual)
        for key, val in exp_ctx.items():
            if val in (None, ""):
                continue
            if _norm_val(got_ctx.get(key), key) != _norm_val(val, key):
                errs.append("merged_context.%s: got %r expected %r" % (key, got_ctx.get(key), val))
    return errs


def main() -> None:
    logger = setup_cli_logging()

    logger.info("=== PATH ===")
    logger.info("parse route: %s", parse_upstream_url())
    logger.info(
        "BOND_QUOTE_API_URL configured: %s",
        bool((os.environ.get("BOND_QUOTE_API_URL") or "").strip()),
    )

    results = []
    for cid in tuple("%03d" % i for i in range(1, 11)):
        case = E2E / f"test-case-{cid}"
        exp_path = case / "expected.json"
        row: dict = {"case": cid}
        expected = json.loads(exp_path.read_text(encoding="utf-8")) if exp_path.is_file() else {}
        if expected.get("_note") and expected.get("quote_count") is None and not expected.get("quotes"):
            row["status"] = "SKIP"
            row["reason"] = "expected placeholder"
            results.append(row)
            continue
        bccp = xlsx_to_bccp(case / "input.xlsx")
        try:
            actual = parse_bccp_via_mcp(bccp)
        except Exception as e:
            row["status"] = "ERROR"
            row["reason"] = str(e)[:400]
            results.append(row)
            continue

        quotes = actual.get("quotes_table")
        if quotes is None and isinstance(actual.get("quotes"), dict):
            quotes = actual["quotes"].get("quotes_table")
        quotes = quotes or []
        summary = actual.get("summary") or {}
        exp_quotes = expected.get("quotes") or []
        missing, extra = [], list(quotes)
        for exp in exp_quotes:
            idx = next((j for j, g in enumerate(extra) if _match_row(g, exp)), None)
            if idx is None:
                missing.append(exp)
            else:
                extra.pop(idx)

        ad_errs = _ad_mismatch(expected, actual)

        row.update(
            actual_count=len(quotes),
            expected_count=expected.get("quote_count"),
            parse_summary=summary,
            missing_count=len(missing),
            extra_count=len(extra),
            ad_mismatch=ad_errs,
            missing_sample=missing[:3],
            extra_sample=extra[:3],
        )
        if expected.get("quote_count") is not None and len(quotes) != int(expected["quote_count"]):
            row["status"] = "FAIL_COUNT"
        elif ad_errs:
            row["status"] = "FAIL_AD"
        elif missing or extra:
            row["status"] = "FAIL_FIELDS"
        else:
            row["status"] = "PASS"
        results.append(row)

    out = E2E / "_run_report.json"
    out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    for r in results:
        line = f"case-{r['case']}: {r['status']}"
        if "actual_count" in r:
            line += f"  actual={r['actual_count']} expected={r['expected_count']} parse={r.get('parse_summary')}"
            if r.get("missing_count"):
                line += f"  missing={r['missing_count']}"
            if r.get("extra_count"):
                line += f"  extra={r['extra_count']}"
            if r.get("ad_mismatch"):
                line += f"  ad={r['ad_mismatch'][:2]}"
        if r.get("reason"):
            line += f"  ({r['reason']})"
        logger.info("%s", line)
    logger.info("report: %s", out)
    sys.exit(0)


if __name__ == "__main__":
    main()
