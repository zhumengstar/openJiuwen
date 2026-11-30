# E2E — dryrun HTTP

对运行中的 dryrun（本机 Flask）做 HTTP 回归。默认 **demo 模式**，无需 Tushare/LLM。

```bash
export FACTOR_MINING_UPSTREAM=http://127.0.0.1:8520   # 仅本套件探活用
pytest testcase/e2e -q
```

与 Agent 侧 e2e 独立；Agent 不依赖本 HTTP 上游。
