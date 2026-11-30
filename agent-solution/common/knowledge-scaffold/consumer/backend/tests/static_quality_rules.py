# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""AST quality rules shared by the Consumer and plugin static-quality tests.

Each rule returns a list of ``path:line`` violations so the owning test keeps
its own scope (which roots and which listed files it is responsible for).
"""

from __future__ import annotations

import ast
import binascii
import io
import json
import re
import tokenize
from collections.abc import Iterable, Sequence
from pathlib import Path
from urllib.error import HTTPError, URLError

REPOSITORY_ROOT = Path(__file__).resolve().parents[3]

EXCEPTION_TYPES = {
    "FileNotFoundError": FileNotFoundError,
    "ImportError": ImportError,
    "KeyError": KeyError,
    "LookupError": LookupError,
    "ModuleNotFoundError": ModuleNotFoundError,
    "OSError": OSError,
    "TimeoutError": TimeoutError,
    "UnicodeError": UnicodeError,
    "ValueError": ValueError,
    "binascii.Error": binascii.Error,
    "json.JSONDecodeError": json.JSONDecodeError,
    "HTTPError": HTTPError,
    "URLError": URLError,
}
_EXCLUDED_PARTS = frozenset(
    {
        ".onto-runtime",
        ".venv",
        "build",
        "dist",
        "node_modules",
        "site-packages",
        "venv",
    }
)
_COMPREHENSION_TYPES = (ast.DictComp, ast.GeneratorExp, ast.ListComp, ast.SetComp)


def parse_tree(relative_path: str) -> ast.AST:
    source = (REPOSITORY_ROOT / relative_path).read_text(encoding="utf-8")
    return ast.parse(source, filename=relative_path)


def qualified_name(node: ast.expr) -> str:
    if isinstance(node, ast.Name):
        return node.id
    if isinstance(node, ast.Attribute):
        owner = qualified_name(node.value)
        return "{}.{}".format(owner, node.attr) if owner else node.attr
    return ""


def boolean_term_count(node: ast.expr) -> int:
    if isinstance(node, ast.BoolOp):
        return sum(boolean_term_count(value) for value in node.values)
    return 1


def function_node(tree: ast.AST, name: str) -> ast.FunctionDef | ast.AsyncFunctionDef:
    matches = []
    for node in ast.walk(tree):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name == name:
            matches.append(node)
    if len(matches) != 1:
        raise LookupError("expected exactly one function named {}".format(name))
    return matches[0]


def owned_function(
    tree: ast.AST,
    owner_name: str | None,
    function_name: str,
) -> ast.FunctionDef | ast.AsyncFunctionDef:
    if owner_name is None:
        return function_node(tree, function_name)
    owners = [node for node in ast.walk(tree) if isinstance(node, ast.ClassDef) and node.name == owner_name]
    if len(owners) != 1:
        raise LookupError("expected exactly one class named {}".format(owner_name))
    matches = []
    for node in owners[0].body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name == function_name:
            matches.append(node)
    if len(matches) != 1:
        raise LookupError("expected exactly one method {}.{}".format(owner_name, function_name))
    return matches[0]


def _is_test_path(relative_path: Path) -> bool:
    name = relative_path.name
    return "tests" in relative_path.parts or name.startswith("test_") or name.endswith("_test.py")


def production_python_paths(roots: Sequence[str], extra_paths: Sequence[str] = ()) -> list[Path]:
    paths: list[Path] = []
    for relative_root in roots:
        for path in (REPOSITORY_ROOT / relative_root).rglob("*.py"):
            relative_path = path.relative_to(REPOSITORY_ROOT)
            if any(part in _EXCLUDED_PARTS for part in path.parts) or _is_test_path(relative_path):
                continue
            paths.append(relative_path)
    paths.extend(Path(relative_path) for relative_path in extra_paths)
    return sorted(set(paths))


def scanned_python_paths(roots: Sequence[str]) -> list[Path]:
    paths = []
    for relative_root in roots:
        for path in (REPOSITORY_ROOT / relative_root).rglob("*.py"):
            if any(part in _EXCLUDED_PARTS for part in path.parts):
                continue
            paths.append(path.relative_to(REPOSITORY_ROOT))
    return sorted(paths)


def _walk(paths: Iterable[Path | str]):
    for relative_path in paths:
        relative = Path(relative_path).as_posix()
        for node in ast.walk(parse_tree(relative)):
            yield relative, node


def duplicate_exception_handlers(paths: Iterable[str]) -> list[str]:
    duplicates: list[str] = []
    for relative_path, node in _walk(paths):
        if not isinstance(node, ast.ExceptHandler) or not isinstance(node.type, ast.Tuple):
            continue
        resolved = []
        for item in node.type.elts:
            name = qualified_name(item)
            if name in EXCEPTION_TYPES:
                resolved.append((name, EXCEPTION_TYPES[name]))
        for later, (left_name, left_type) in enumerate(resolved, start=1):
            for right_name, right_type in resolved[later:]:
                if issubclass(left_type, right_type) or issubclass(right_type, left_type):
                    duplicates.append("{}:{} {} / {}".format(relative_path, node.lineno, left_name, right_name))
    return duplicates


def _handler_names(handler: ast.ExceptHandler) -> set[str]:
    items = handler.type.elts if isinstance(handler.type, ast.Tuple) else (handler.type,)
    return {qualified_name(item) for item in items if item is not None}


def _first_handler_index(handler_names: list[set[str]], name: str) -> int | None:
    for index, names in enumerate(handler_names):
        if name in names:
            return index
    return None


def misordered_exception_handlers(paths: Iterable[str], subclass_pairs: Sequence[tuple[str, str]]) -> list[str]:
    violations: list[str] = []
    for relative_path, node in _walk(paths):
        if not isinstance(node, ast.Try):
            continue
        handler_names = [_handler_names(handler) for handler in node.handlers]
        for child_name, parent_name in subclass_pairs:
            child_index = _first_handler_index(handler_names, child_name)
            parent_index = _first_handler_index(handler_names, parent_name)
            if child_index is not None and parent_index is not None and child_index > parent_index:
                violations.append("{}:{} {} after {}".format(relative_path, node.lineno, child_name, parent_name))
    return violations


def assert_statements(paths: Iterable[Path]) -> list[str]:
    return ["{}:{}".format(path, node.lineno) for path, node in _walk(paths) if isinstance(node, ast.Assert)]


def named_expressions(paths: Iterable[Path]) -> list[str]:
    return ["{}:{}".format(path, node.lineno) for path, node in _walk(paths) if isinstance(node, ast.NamedExpr)]


def lambda_assignments(paths: Iterable[Path]) -> list[str]:
    violations = []
    for relative_path, node in _walk(paths):
        if isinstance(node, (ast.Assign, ast.AnnAssign)) and isinstance(node.value, ast.Lambda):
            violations.append("{}:{}".format(relative_path, node.lineno))
    return violations


def dunder_import_calls(paths: Iterable[Path]) -> list[str]:
    violations = []
    for relative_path, node in _walk(paths):
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == "__import__":
            violations.append("{}:{}".format(relative_path, node.lineno))
    return violations


def mutable_defaults(paths: Iterable[Path]) -> list[str]:
    mutable_literals = (ast.Dict, ast.List, ast.Set)
    violations: list[str] = []
    for relative_path, node in _walk(paths):
        if not isinstance(node, (ast.AsyncFunctionDef, ast.FunctionDef)):
            continue
        defaults = [*node.args.defaults]
        defaults.extend(default for default in node.args.kw_defaults if default is not None)
        if any(isinstance(default, mutable_literals) for default in defaults):
            violations.append("{}:{}:{}".format(relative_path, node.lineno, node.name))
    return violations


def long_lines(paths: Iterable[Path], *, limit: int = 120) -> list[str]:
    violations = []
    for relative_path in paths:
        lines = (REPOSITORY_ROOT / relative_path).read_text(encoding="utf-8").splitlines()
        for line_number, line in enumerate(lines, start=1):
            if len(line) > limit:
                violations.append("{}:{}:{}".format(relative_path, line_number, len(line)))
    return violations


def multi_statement_lines(paths: Iterable[Path]) -> list[str]:
    violations: list[str] = []
    inline_definition = re.compile(r":\s*\.\.\.\s*(?:#.*)?$")
    for relative_path in paths:
        source = (REPOSITORY_ROOT / relative_path).read_text(encoding="utf-8")
        for line_number, line in enumerate(source.splitlines(), start=1):
            if inline_definition.search(line):
                violations.append("{}:{}:inline-definition".format(relative_path, line_number))
        for token in tokenize.generate_tokens(io.StringIO(source).readline):
            if token.type == tokenize.OP and token.string == ";":
                violations.append("{}:{}:semicolon".format(relative_path, token.start[0]))
    return violations


def comprehensions_in(owners: Iterable[tuple[str, str | None, str]]) -> list[str]:
    violations = []
    for relative_path, owner_name, function_name in owners:
        function = owned_function(parse_tree(relative_path), owner_name, function_name)
        for node in ast.walk(function):
            if isinstance(node, _COMPREHENSION_TYPES):
                violations.append("{}:{}:{}".format(relative_path, function_name, node.lineno))
    return violations


def _has_complex_comprehension_clause(node: ast.AST) -> bool:
    clauses = len(node.generators) + sum(len(generator.ifs) for generator in node.generators)
    if clauses > 2:
        return True
    for generator in node.generators:
        if generator.target.lineno != generator.iter.end_lineno:
            return True
        for condition in generator.ifs:
            if condition.lineno != condition.end_lineno:
                return True
    return False


def complex_comprehensions(paths: Iterable[Path]) -> list[str]:
    violations = []
    for relative_path, node in _walk(paths):
        if isinstance(node, _COMPREHENSION_TYPES) and _has_complex_comprehension_clause(node):
            violations.append("{}:{}".format(relative_path, node.lineno))
    return violations


def complex_predicates(paths: Iterable[str], *, max_terms: int = 3) -> list[str]:
    violations = []
    for relative_path, node in _walk(paths):
        if isinstance(node, (ast.If, ast.IfExp, ast.While)) and boolean_term_count(node.test) > max_terms:
            violations.append("{}:{} terms={}".format(relative_path, node.lineno, boolean_term_count(node.test)))
    return violations


def print_calls(paths: Iterable[str]) -> list[str]:
    violations = []
    for relative_path, node in _walk(paths):
        if isinstance(node, ast.Call) and qualified_name(node.func) == "print":
            violations.append("{}:{}".format(relative_path, node.lineno))
    return violations


def sys_path_mutations(paths: Iterable[Path]) -> list[str]:
    mutation_calls = {"sys.path.append", "sys.path.extend", "sys.path.insert"}
    violations = []
    for relative_path, node in _walk(paths):
        if isinstance(node, ast.Call) and qualified_name(node.func) in mutation_calls:
            violations.append("{}:{}".format(relative_path, node.lineno))
    return violations


def direct_rethrows(paths: Iterable[str]) -> list[str]:
    violations = []
    for relative_path, node in _walk(paths):
        is_direct_rethrow = (
            isinstance(node, ast.ExceptHandler)
            and len(node.body) == 1
            and isinstance(node.body[0], ast.Raise)
            and node.body[0].exc is None
        )
        if is_direct_rethrow:
            violations.append("{}:{}".format(relative_path, node.lineno))
    return violations


def silent_pass_handlers(paths: Iterable[str]) -> list[str]:
    violations = []
    for relative_path, node in _walk(paths):
        if isinstance(node, ast.ExceptHandler) and len(node.body) == 1 and isinstance(node.body[0], ast.Pass):
            violations.append("{}:{}".format(relative_path, node.lineno))
    return violations


def imported_modules(tree: ast.AST) -> list[tuple[int, str]]:
    """Absolute imports of a module, including function-level imports."""

    modules: list[tuple[int, str]] = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            modules.extend((node.lineno, alias.name) for alias in node.names)
        elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
            modules.append((node.lineno, node.module))
    return modules
