#!/usr/bin/env python3
"""本地校验因子代码字符串（关键字黑名单 + 轻量 AST 预检）。"""

from __future__ import annotations

import argparse
import ast
import logging
import re
import sys

BANNED = ("__import__", "eval(", "exec(", "compile(", "open(", "input(")
_BANNED_NAMES = frozenset(
    {
        "__import__",
        "__builtins__",
        "__loader__",
        "__spec__",
        "eval",
        "exec",
        "compile",
        "open",
        "input",
        "globals",
        "locals",
        "vars",
        "getattr",
        "setattr",
        "delattr",
        "memoryview",
        "breakpoint",
        "help",
        "exit",
        "quit",
    }
)
_BANNED_NODE_TYPES = (
    ast.Import,
    ast.ImportFrom,
    ast.FunctionDef,
    ast.AsyncFunctionDef,
    ast.ClassDef,
    ast.Lambda,
    ast.With,
    ast.AsyncWith,
    ast.Raise,
    ast.Try,
    ast.Global,
    ast.Nonlocal,
    ast.Delete,
    ast.Await,
    ast.Yield,
    ast.YieldFrom,
    ast.AsyncFor,
)

_logger = logging.getLogger("quant_factor_mining.validate")


def _validate_ast(code: str) -> list[str]:
    errors: list[str] = []
    try:
        tree = ast.parse(code, mode="exec")
    except SyntaxError as exc:
        return ["因子代码语法错误: %s" % (exc.msg or "syntax error")]
    for node in ast.walk(tree):
        if isinstance(node, _BANNED_NODE_TYPES):
            errors.append("不允许的语法结构: %s" % type(node).__name__)
            break
        if isinstance(node, ast.Name) and node.id in _BANNED_NAMES:
            errors.append("不允许使用标识符: %s" % node.id)
            break
        if isinstance(node, ast.Attribute) and str(node.attr).startswith("__"):
            errors.append("不允许访问双下划线属性: %s" % node.attr)
            break
        if isinstance(node, ast.Call):
            func = node.func
            if isinstance(func, ast.Name) and func.id in _BANNED_NAMES:
                errors.append("不允许调用: %s" % func.id)
                break
            if isinstance(func, ast.Attribute) and str(func.attr).startswith("__"):
                errors.append("不允许调用双下划线方法: %s" % func.attr)
                break
    return errors


def validate_factor_code(code: str) -> list[str]:
    errors: list[str] = []
    c = (code or "").strip()
    if not c:
        errors.append("因子代码为空")
        return errors
    lower = c.lower()
    for b in BANNED:
        if b in lower:
            errors.append("因子代码包含不允许的关键字: %s" % b)
    if not re.search(r"df\s*\[\s*['\"]factor['\"]\s*\]\s*=", c):
        if "factor" not in c:
            errors.append("因子代码须对 df 赋值列 factor（df['factor'] = ...）")
        else:
            errors.append("未检测到 df['factor'] = ... 形式的赋值")
    if errors:
        return errors
    return _validate_ast(c)


def _setup_cli_logging() -> None:
    """仅配置本模块 logger，避免 basicConfig 改写根 logger。"""
    if _logger.handlers:
        return
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(message)s"))
    _logger.addHandler(handler)
    _logger.setLevel(logging.INFO)
    _logger.propagate = False


def main() -> None:
    _setup_cli_logging()
    parser = argparse.ArgumentParser(description="校验量化因子 Python 代码")
    parser.add_argument("--code", help="因子代码字符串；省略则从 stdin 读取")
    args = parser.parse_args()

    code = args.code if args.code is not None else sys.stdin.read()
    errors = validate_factor_code(code)
    if errors:
        for err in errors:
            _logger.error("%s", err)
        sys.exit(1)
    _logger.info("OK: factor code passed local validation")


if __name__ == "__main__":
    main()
