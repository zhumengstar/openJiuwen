"""因子代码安全校验（纯本地，无网络）。"""

from __future__ import annotations

import ast
import re

_BANNED_SUBSTRINGS = (
    "__import__",
    "eval(",
    "exec(",
    "compile(",
    "open(",
    "input(",
)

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


def sanitize_factor_code(code: str) -> str:
    if not code or not isinstance(code, str):
        return code
    c = code.replace("\r\n", "\n").replace("\r", "\n")

    def fix_line(line: str) -> str:
        return re.sub(r"\\\s+$", r"\\", line)

    return "\n".join(fix_line(line) for line in c.split("\n"))


def _validate_ast(code: str) -> str | None:
    """轻量 AST 预检：禁导入/定义/异常控制流，禁双下划线属性与危险名。"""
    try:
        tree = ast.parse(code, mode="exec")
    except SyntaxError as exc:
        return "因子代码语法错误: %s" % (exc.msg or "syntax error")

    for node in ast.walk(tree):
        if isinstance(node, _BANNED_NODE_TYPES):
            return "不允许的语法结构: %s" % type(node).__name__
        if isinstance(node, ast.Name) and node.id in _BANNED_NAMES:
            return "不允许使用标识符: %s" % node.id
        if isinstance(node, ast.Attribute) and str(node.attr).startswith("__"):
            return "不允许访问双下划线属性: %s" % node.attr
        if isinstance(node, ast.Call):
            func = node.func
            if isinstance(func, ast.Name) and func.id in _BANNED_NAMES:
                return "不允许调用: %s" % func.id
            if isinstance(func, ast.Attribute) and str(func.attr).startswith("__"):
                return "不允许调用双下划线方法: %s" % func.attr
    return None


def validate_factor_code(code: str) -> str | None:
    """返回错误信息；通过则返回 None。"""
    c = (code or "").strip()
    if not c:
        return "因子代码为空"
    lower = c.lower()
    for b in _BANNED_SUBSTRINGS:
        if b in lower:
            return "因子代码包含不允许的关键字: %s" % b
    if "factor" not in c:
        return "因子代码须对 df 赋值列 factor"
    return _validate_ast(c)
