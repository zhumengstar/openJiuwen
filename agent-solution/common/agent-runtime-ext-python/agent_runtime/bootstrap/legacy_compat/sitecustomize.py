# coding: utf-8

"""挂上兼容外观即拿到**修好的**存量行为。

## 它为什么必须是 `sitecustomize`

兼容外观里的那条绕开（StaticPool 档剔掉连接池参数）要在**任何人 import 存量
`SQLiteHandler` 之前**打上。可放的位置只有三处，前两处都覆盖不全：

| 位置 | 覆盖面 | 为什么不够 |
|---|---|---|
| `legacy_compat/__init__.py` | 只有显式 import 本包的调用方 | 用例挂的是 `common` 这种**顶层名**，根本不经过本包的 `__init__` |
| `common/__init__.py` | 只有 import `common` 的调用方 | 部分受影响用例直接用存量 handler |
| **`sitecustomize.py`** | **凡把本目录挂上 `sys.path` 的进程** | —— |

`sitecustomize` 是 Python 解释器启动时自动导入的标准钩子。本目录被挂上
`PYTHONPATH` 首位，正是「这次执行要用兼容外观」这个意思——补丁的作用域
与兼容外观的作用域**恰好重合**，这是它该在这里的理由，不是取巧。

## 边界

- **生产宿主不挂本目录**：集成方用的是 `agent_runtime` 的端口与装配工厂，
  那条路早已在 `state_store_wiring` 里绕开过。本文件只影响「按存量符号名取用」的场景
- **不抛异常**：`sitecustomize` 抛出会影响解释器启动。全部吞掉并降级为无操作——
  补丁打不上时，行为退回存量原样，而那正是没有本文件时的情形
- **幂等**：打过即标记，重复导入不重复打

## 若环境里已有别的 sitecustomize

Python 只导入**第一个**找到的 `sitecustomize`。本目录挂在 `PYTHONPATH` 首位时
会赢过 site-packages 里的那份。若环境里有第二份，本文件需要改成在末尾 `import`
原来那份并转发。沿革见台账 NAR-0601。
"""
try:
    from agent_runtime.bootstrap.legacy_compat import _patch_legacy_sqlite_static_pool

    _patch_legacy_sqlite_static_pool()
except Exception:       # noqa: BLE001  解释器启动期不得抛
    pass
