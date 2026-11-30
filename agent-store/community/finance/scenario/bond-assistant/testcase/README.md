# testcase — 债券报价助手测试

| 目录 | 类型 | 说明 |
|------|------|------|
| [ut/](ut/) | 单元测试 | BCCP 校验等纯函数，**无 LLM、无 HTTP** |
| [e2e/](e2e/) | 端到端验收 | **001~010**；经 Skill 解析 |

## UT

```powershell
pip install -r testcase/ut/requirements-dev.txt
pytest testcase/ut -v
```

## E2E

```powershell
.\scripts\deploy_agent_windows.ps1
# 端口以 .env 中 BOND_AGENT_PORT 为准
.\scripts\verify_agent_windows.ps1
# 或指定用例：
pytest testcase/e2e/test-case-001 -v
```

E2E 须配置 `BOND_QUOTE_API_*`。详见 [e2e/README.md](e2e/README.md)。
