# e2e — 端到端验收

- 用例目录：[testcases/](testcases/)（`testcase-01`…`10`，别名 `T1`…`T10`）
- pytest：`test_scenarios.py`
- CLI：`interactive/cli_confirm_loop.py`、`interactive/cli_chat_loop.py`
- 加载器：`scenario_loader.py`；聚合索引：`scenarios.json`

```powershell
python -m pytest tests/e2e -q
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-01
```
