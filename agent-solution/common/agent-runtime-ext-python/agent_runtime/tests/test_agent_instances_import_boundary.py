# coding: utf-8

"""管理器与端口的依赖方向判据（Feat-DFX-002b 任务对象工厂篇 F18）。

## 为什么两道，而不是一道

`ports/task_agent.py` 与 `application/agent_instances.py` 是应用层与端口层，不得依赖框架。
模块级导入有一条简单的判据（(a) 子进程里屏蔽框架后导入成功就够），但**延迟导入**（函数体内
`import openjiuwen`）在导入期看不出来——那正是最容易被「先这么写、以后再说」引入的形态。
(b) 用语法树枚举文件里**所有位置**的导入，(a) 与 (b) 各挡一种，合起来仍挡不住 `getattr`
反射与 `importlib` 动态加载，那部分由评审把关（详设 §3.3 的限度声明）。

## 分母

(a) 与 (b) 都逐个文件跑，文件名写死在本文件里并断言它们确实存在——文件被改名或删掉时
判据立刻报错，不会因为「一个文件都没扫到」而静默变绿（空分母不是通过）。
"""

from __future__ import annotations

import ast
from pathlib import Path

_SUBTREE = Path(__file__).resolve().parents[2]

#: 受判的两个模块（相对被侧子树的路径）。改名要同步改这里，改漏了本文件会直接判红。
_MODULES = (
    "agent_runtime/ports/task_agent.py",
    "agent_runtime/application/agent_instances.py",
)

#: 不得出现的顶层包名：框架本体与协议库。
_FORBIDDEN_ROOTS = ("openjiuwen", "a2a")


def test_f18_modules_exist():
    for relative in _MODULES:
        assert (_SUBTREE / relative).is_file(), f"被判模块不存在，分母为空：{relative}"


def _imported_roots(path: Path) -> list[tuple[int, str]]:
    tree = ast.parse(path.read_text(encoding="utf-8"))
    found: list[tuple[int, str]] = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                found.append((node.lineno, alias.name))
        elif isinstance(node, ast.ImportFrom):
            # `from . import x` 是相对导入，`node.level` 非 0；`module` 为空也在此排除。
            if node.level == 0 and node.module:
                found.append((node.lineno, node.module))
    return found


def test_f18b_no_framework_imports_anywhere_in_the_files():
    """语法树枚举全部位置的导入——含函数体、`try` 块、`if TYPE_CHECKING` 块。"""
    scanned = 0
    violations: list[str] = []
    for relative in _MODULES:
        path = _SUBTREE / relative
        for lineno, module in _imported_roots(path):
            scanned += 1
            if module.split(".")[0] in _FORBIDDEN_ROOTS:
                violations.append(f"{relative}:{lineno} 导入了 {module}")
    assert scanned > 0, "一个导入都没扫到，分母为空"
    assert violations == [], "管理器/端口层不得依赖框架：" + "；".join(violations)
