# quant-factor-mining — 量化因子挖掘

| 中文名称 | 量化因子挖掘              |
| ---- | ------------------- |
| 英文名称 | quant-factor-mining |

可独立运行的 **Flask + 前端** DryRun 演示（默认 `http://127.0.0.1:8520`）。

与 Agent 的关系：**可选**。对话态因子挖掘能力在 [`../agent`](../agent/)（Skill + 大模型 + 本地回测），**不经过 MCP，也不强制依赖本 dryrun**。

## 基本功能

- Flask + 前端 Web 演示（默认 `http://127.0.0.1:8520`）
- `factor_mining.runner`：可选 MaaS 因子 JSON、Tushare 行情、三路回测 + JSON/MySQL 输出
- 演示模式 `FACTOR_DEMO_MODE=1` 或 API `"demo": true`

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 量化研究员、因子挖掘演示观众 |
| 典型触发 | 启动 DryRun 后访问因子挖掘页面或调用 `/api/factor-mining/run` |
| 金融子域 | 量化因子（[`../`](../) `quant-factor-mining`） |
| 输入 | 因子挖掘参数、可选 MaaS/Tushare 配置 |
| 输出 | 因子 JSON、回测结果（JSON/MySQL） |
| 演示对象 | 内部联调 / 验收 / 销售 Demo |
| 对应场景 | [`../`](../) quant-factor-mining |
| 依赖 Agent | [`../agent/`](../agent/)（可选，不强制） |

## 架构概览

```
浏览器 ──► Flask (8520) ──► factor_mining.runner
                              ├─ MaaS（因子 JSON，可选）
                              ├─ Tushare（行情，可选）
                              └─ 三路回测 + JSON/MySQL
```

- **前端**：`/systems/factor-mining/index.html`
- **后端**：`backend/app.py`
- **Workshop Skill**：[`../../../workshop/skills/quant-factor-mining`](../../../workshop/skills/quant-factor-mining/)
- **Agent**：[`../agent`](../agent/)（独立闭环）

## 快速开始

```bash
cd community/finance/scenario/quant-factor-mining/dryrun
cp .env.example .env
pip install -r backend/requirements.txt
./scripts/start_windows.ps1   # 或 start_linux.sh
```

- 健康检查：`GET http://127.0.0.1:8520/api/health`
- 前端：`http://127.0.0.1:8520/systems/factor-mining/index.html`
- 演示模式：`FACTOR_DEMO_MODE=1` 或 `POST /api/factor-mining/run` 带 `"demo": true`

```bash
pytest testcase/ut -q
$env:FACTOR_MINING_UPSTREAM="http://127.0.0.1:8520"
pytest testcase/e2e -q
```

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 因子挖掘 Web 页与静态资源 |
| `backend/` | Flask 应用、`factor_mining` 运行时与数据文件 |
| `scripts/` | Windows / Linux 启停脚本 |
| `sql/` | 演示库初始化 SQL |
| `testcase/` | `ut` 与 `e2e` 验收用例 |

## 配置与安全

- 敏感配置仅放 `.env`（见 `.env.example`），禁止提交 API Key / 数据库口令
- 演示数据与回测面板为样例用途，输出不构成投资建议

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/README.md`](../agent/README.md) |
| workshop Skill | [`../../../workshop/skills/quant-factor-mining/`](../../../workshop/skills/quant-factor-mining/) |
