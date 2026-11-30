# E2E — quant-factor-mining（Agent）

本地 Skill + `factor_core` 流水线回归，**无需 MCP / 远端上游**。

```bash
cd community/finance/scenario/quant-factor-mining/agent
pip install -e ".[dev]"
pytest testcase/e2e -q
```

| 用例 | 内容 |
|------|------|
| 001 | 合法动量因子代码校验通过 |
| 002 | 含 `eval(` 的代码被拒绝 |
| 003 | 本地合成面板回测产出 metrics |
