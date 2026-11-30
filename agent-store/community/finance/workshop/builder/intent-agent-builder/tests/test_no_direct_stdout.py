"""Prevent direct standard-output calls from bypassing Builder logging."""

from __future__ import annotations

import ast
from pathlib import Path

BUILDER_ROOT = Path(__file__).resolve().parents[1]
CODE_ROOTS = tuple(BUILDER_ROOT / name for name in ("src", "scripts", "tests"))


def _attribute_chain(node: ast.AST) -> tuple[str, ...]:
    parts: list[str] = []
    current = node
    while isinstance(current, ast.Attribute):
        parts.append(current.attr)
        current = current.value
    if isinstance(current, ast.Name):
        parts.append(current.id)
    return tuple(reversed(parts))


def _direct_output_kind(call: ast.Call) -> str | None:
    if isinstance(call.func, ast.Name) and call.func.id == "print":
        return "print"
    if isinstance(call.func, ast.Attribute) and call.func.attr == "write":
        stream = _attribute_chain(call.func.value)
        if stream in {("sys", "stdout"), ("sys", "stdout", "buffer")}:
            return ".".join((*stream, "write"))
    return None


def test_builder_uses_logging_instead_of_direct_standard_output() -> None:
    violations: list[str] = []
    for root in CODE_ROOTS:
        for path in root.rglob("*.py"):
            tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
            for node in ast.walk(tree):
                if not isinstance(node, ast.Call):
                    continue
                kind = _direct_output_kind(node)
                if kind is not None:
                    relative = path.relative_to(BUILDER_ROOT)
                    violations.append(f"{relative}:{node.lineno}: {kind}")

    assert not violations, "direct standard output bypasses logging:\n" + "\n".join(violations)
