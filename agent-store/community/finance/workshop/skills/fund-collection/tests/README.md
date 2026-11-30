# tests — 单元 / 端到端

| 目录 | 用途 | 用例形态 |
|------|------|----------|
| [`unit/`](unit/) | pytest 单测 | `test_*.py`（parametrize） |
| [`e2e/`](e2e/) | 表驱动验收 + CLI | [`e2e/testcases/testcase-NN`](e2e/testcases/) |
| [`logs/`](logs/) | 运行日志（gitignore） | — |

## 运行

```powershell
# 单元测试
python -m pytest tests/unit -q

# 端到端（testcase-01…10）
python -m pytest tests/e2e -q

# CLI 跑单条验收用例
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-01
python tests/e2e/interactive/cli_confirm_loop.py --scenario T1
```
