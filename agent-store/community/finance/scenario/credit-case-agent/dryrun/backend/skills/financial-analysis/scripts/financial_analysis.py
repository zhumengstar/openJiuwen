# -*- coding: utf-8 -*-
"""财务分析 —— 自包含计算核心（可独立运行，不依赖本项目任何模块）。

契约：
  compute(payload) -> dict
    payload = {"raw": <数据切片>, "args": {<工具参数>}}
    成功    = {"ok": True,  "data": {...}}
    失败    = {"ok": False, "error": {"code": "...", "message": "..."}}
  CLI：
    python scripts/financial_analysis.py [--input in.json] [--output out.json]
    省略 --input 从 stdin 读；省略 --output 写 stdout
  退出码：0 成功 / 2 入参错误 / 3 校验失败 / 4 数据缺失

错误码：INVALID_INPUT / NO_DATA / MISSING_FIELD / INVALID_ENUM / UNSUPPORTED
"""
from __future__ import annotations

import argparse
import json
import logging
import pathlib
import sys

TOOL = "financial_analysis"
SKILL = "financial-analysis"
REQUIRED_RAW_KEYS = []

# R53/Q1：增值税申报口径交叉核对的数据键。vat_declared_* 为增值税命名
# 口径字段，不是申报销售收入；declared_revenue_* 才是申报销售收入。
# 无上期同口径申报收入时，申报收入自身增速不可计算——工具必须显式
# 返回可计算性与原因，避免模型把 vat 字段变动率当成收入增速。
_TAX_KEYS = ("vat_declared_2025", "vat_declared_prev",
             "declared_revenue_2025", "declared_revenue_prev",
             "book_revenue_2025", "gap_ratio")

_FIELD_GLOSSARY = {
    "vat_declared_2025": {
        "definition": "增值税命名口径字段（增值税申报税额，元）",
        "period": "2025年度",
        "usage": "仅用于增值税口径核对；不得等同于申报销售收入或收入增速"},
    "vat_declared_prev": {
        "definition": "增值税命名口径字段（增值税申报税额，元）",
        "period": "2024年度",
        "usage": "仅用于增值税口径核对；其变动率不是销售收入增速"},
    "declared_revenue_2025": {
        "definition": "增值税申报销售收入（元）",
        "period": "2025年度",
        "usage": "与报表营业收入比较差额/差异率"},
    "declared_revenue_prev": {
        "definition": "增值税申报销售收入（元）",
        "period": "2024年度",
        "usage": "计算申报口径自身增速所需；未返回时增速不可计算"},
    "book_revenue_2025": {
        "definition": "企业财务报表营业收入（元）",
        "period": "2025年度",
        "usage": "申报口径比较基准"},
    "gap_ratio": {
        "definition": "申报销售收入与报表营业收入差异率（差额/报表收入）",
        "period": "2025年度",
        "usage": "本期可计算的差异指标，不等同于申报收入增速"},
}


def _err(code: str, message: str) -> dict:
    return {"ok": False, "error": {"code": code, "message": message}}


def _num(value):
    """严格取数值（bool/字符串/None 不参与计算，避免把口径值当金额）。"""
    if isinstance(value, bool) or value is None:
        return None
    if isinstance(value, (int, float)):
        return float(value)
    return None


def _tax_view(raw: dict, args: dict) -> dict:
    """R53/Q1：增值税申报口径可计算性说明（保留原键，追加定义与指标）。"""
    focus = str((args or {}).get("focus") or "")
    if focus != "tax_cross_check" and not any(k in raw for k in _TAX_KEYS):
        return {}
    cur_decl = _num(raw.get("declared_revenue_2025"))
    prev_decl = _num(raw.get("declared_revenue_prev"))
    book = _num(raw.get("book_revenue_2025"))
    vat_cur = _num(raw.get("vat_declared_2025"))
    vat_prev = _num(raw.get("vat_declared_prev"))
    gap_amount = (book - cur_decl) if (book is not None
                                       and cur_decl is not None) else None
    gap_ratio = _num(raw.get("gap_ratio"))
    if gap_ratio is None and gap_amount is not None and book:
        gap_ratio = round(gap_amount / book, 3)
    declared_growth = None
    if cur_decl is not None and prev_decl:
        declared_growth = round((cur_decl - prev_decl) / prev_decl, 4)
    vat_change = None
    if vat_cur is not None and vat_prev:
        vat_change = round((vat_cur - vat_prev) / vat_prev, 4)
    return {
        "fieldGlossary": _FIELD_GLOSSARY,
        "metrics": {
            "declaredVsBookGap": {
                "amount": gap_amount,
                "ratio": gap_ratio,
                "computable": gap_amount is not None,
                "definition": "本期申报销售收入与报表营业收入差额（元），"
                              "差异率=差额/报表营业收入"},
            "declaredRevenueGrowth": {
                "value": declared_growth,
                "computable": declared_growth is not None,
                "definition": "申报销售收入同比增速（需上期同口径申报收入）",
                "reason": (None if declared_growth is not None else
                           "未返回上期（2024年）同口径申报销售收入，"
                           "无法计算申报口径自身增速；待补上期申报收入")},
            "vatNamedFieldChange": {
                "value": vat_change,
                "computable": vat_change is not None,
                "definition": "vat_declared_* 增值税命名口径字段变动率",
                "notRevenueGrowth": True,
                "usage": "如引用须注明增值税字段口径与期间，"
                         "不得写成申报销售收入增速"},
        },
        "computability": {
            "declaredVsBookGap": gap_amount is not None,
            "declaredRevenueGrowth": declared_growth is not None,
            "vatNamedFieldChange": vat_change is not None,
        },
    }


def compute(payload: dict) -> dict:
    raw = (payload or {}).get("raw")
    if raw is None or raw == {} or raw == []:
        return _err("NO_DATA", "no financials")
    if not isinstance(raw, dict):
        return _err("INVALID_INPUT", "raw must be an object")
    missing = [k for k in REQUIRED_RAW_KEYS if k not in raw]
    if missing:
        return _err("MISSING_FIELD", "raw 缺少字段: " + ", ".join(missing))
    data = dict(raw)
    data.update(_tax_view(raw, (payload or {}).get("args") or {}))
    return {"ok": True, "data": data}


def _cli_logger() -> logging.Logger:
    """CLI 输出 logger：stdout 是结果通道，消息保持纯文本。"""
    logger = logging.getLogger("skill_cli")
    if not logger.handlers:
        handler = logging.StreamHandler(sys.stdout)
        handler.setFormatter(logging.Formatter("%(message)s"))
        logger.addHandler(handler)
        logger.setLevel(logging.INFO)
        logger.propagate = False
    return logger


def _emit_text(text: str) -> None:
    """CLI 文本输出：原样写 stdout（不加引号）。"""
    _cli_logger().info("%s", text)


def _emit(obj: dict) -> None:
    """CLI 结果输出：stdout 是本脚本的对外结果通道。"""
    _cli_logger().info("%s", json.dumps(obj, ensure_ascii=False))


def read_payload(argv=None):
    ap = argparse.ArgumentParser(description="财务分析（financial-analysis）")
    ap.add_argument("--input", help="输入 JSON 文件；省略则读 stdin")
    ap.add_argument("--output", help="输出 JSON 文件；省略则写 stdout")
    ns = ap.parse_args(argv)
    try:
        if ns.input:
            payload = json.loads(open(ns.input, encoding="utf-8").read())
        else:
            payload = json.loads(sys.stdin.read() or "{}")
    except Exception as exc:  # noqa: BLE001
        return {"_cli_error": {"code": "INVALID_INPUT", "message": str(exc)}}, ns.output
    if not isinstance(payload, dict):
        return {"_cli_error": {"code": "INVALID_INPUT", "message": "payload must be a JSON object"}}, ns.output
    return payload, ns.output


def _exit_code(result: dict) -> int:
    if result.get("ok"):
        return 0
    code = (result.get("error") or {}).get("code")
    return {"INVALID_INPUT": 2, "MISSING_FIELD": 3, "INVALID_ENUM": 3, "NO_DATA": 4}.get(code, 3)


def main(argv=None) -> int:
    payload, output = read_payload(argv)
    if "_cli_error" in payload:
        result = {"ok": False, "error": payload["_cli_error"]}
    else:
        try:
            result = compute(payload)
        except Exception as exc:  # noqa: BLE001
            result = {"ok": False, "error": {"code": "INVALID_INPUT", "message": str(exc)}}
    text = json.dumps(result, ensure_ascii=False, indent=2)
    if output:
        pathlib.Path(output).write_text(text, encoding="utf-8")
        _emit({"ok": result.get("ok", False), "output": output})
    else:
        _emit_text(text)
    return _exit_code(result)


if __name__ == "__main__":
    raise SystemExit(main())
