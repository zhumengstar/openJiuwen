# -*- coding: utf-8 -*-
"""涉诉核查 —— 自包含计算核心（可独立运行，不依赖本项目任何模块）。

契约：
  compute(payload) -> dict
    payload = {"raw": <数据切片>, "args": {<工具参数>}}
    成功    = {"ok": True,  "data": {...}}
    失败    = {"ok": False, "error": {"code": "...", "message": "..."}}
  CLI：
    python scripts/litigation_check.py [--input in.json] [--output out.json]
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

TOOL = "litigation_check"
SKILL = "litigation-check"


def _err(code: str, message: str) -> dict:
    return {"ok": False, "error": {"code": code, "message": message}}


def compute(payload: dict) -> dict:
    raw = (payload or {}).get("raw")
    if raw is None:
        return _err("NO_DATA", "no litigation records")
    if not isinstance(raw, list):
        return _err("INVALID_INPUT", "raw must be a list of records")
    amount = (payload or {}).get("args", {}).get("creditAmount")
    total = 0.0
    for row in raw:
        if isinstance(row, dict):
            for key in ("amount", "标的金额", "claimAmount"):
                v = row.get(key)
                if isinstance(v, (int, float)):
                    total += float(v)
                    break
    data = {"records": raw, "recordCount": len(raw)}
    if isinstance(amount, (int, float)) and amount > 0:
        data["claimAmountTotal"] = round(total, 2)
        data["claimRatio"] = round(total / float(amount), 4)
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
    ap = argparse.ArgumentParser(description="涉诉核查（litigation-check）")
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
