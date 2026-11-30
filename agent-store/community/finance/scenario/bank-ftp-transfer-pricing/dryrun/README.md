# Bank FTP Transfer Pricing — Web 演示


| 中文名称 | 银行 FTP 客户转移定价可运行样板               |
| ---- | -------------------------------- |
| 英文名称 | bank-ftp-transfer-pricing-dryrun |

银行 FTP 客户转移定价的可运行 Web 样板：一键生成模拟存贷数据，运行 FTP 定价与客户盈利分析，并展示指标卡片、图表与分析报告。

## 基本功能

- **Step 1 生成数据**：配置客户数量、存贷款笔数、随机种子，生成模拟银行业务数据
- **Step 2 运行分析**：配置资本成本与升息/降息基点，跑通 FTP 定价 + 客户 EVA + 场景 + 图表 + 报告全闭环
- **Step 3 结果展示**：利差指标卡片、收益率曲线、客户 EVA 分布、Top 客户表、盈亏翻转表与 Markdown 报告
- **导出与追溯**：下载全量模拟数据 CSV / 分析报告，`/api/debug/trace` 追溯全流程中间计算结果

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 教学演示 |
| 对应场景 | [`../`](../) `bank-ftp-transfer-pricing` |
| 依赖 Agent | [`../agent/`](../agent/)（`ftp_engine` 计算引擎） |
| 输入 | 模拟数据规模参数、资本成本、升息/降息基点 |
| 输出 | 指标卡片、图表 PNG、Top 客户与盈亏翻转表、CSV / Markdown 报告 |

## 架构概览

```
前端页面（Bootstrap 5 + 原生 JS，frontend/）
   →  Flask 后端 REST API（backend/app.py）
   →  FTP 计算引擎（../agent/ftp_engine/）
   →  大模型分析（MAAS/OpenAI 兼容，未配置回退规则建议）
```

## 快速开始

### 环境要求

- Python >= 3.10

### 安装 & 启动

**Linux / macOS:**

```bash
cd dryrun
bash start.sh
```

**Windows:**

```powershell
cd dryrun
.\start.ps1
```

启动后访问 `http://localhost:5302`

## 使用流程

1. **Step 1** — 配置客户数量、存贷款笔数、随机种子，点击「生成数据」
2. **Step 2** — 配置资本成本、升息/降息基点，点击「运行分析」
3. **Step 3** — 查看利差指标卡片、收益率曲线、客户 EVA 分布、Top 客户表、盈亏翻转表、分析报告
4. 可下载全量模拟数据 CSV 或 Markdown 分析报告

## API 接口

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/health` | GET | 健康检查 |
| `/api/session` | GET | 当前会话状态 |
| `/api/simulate` | POST | 生成模拟存贷数据 |
| `/api/analyze` | POST | 运行完整 FTP 分析闭环（定价 + 客户 EVA + 场景 + 图表 + 报告） |
| `/api/charts/<name>` | GET | 获取图表 PNG（yield_curve / profit_distribution / top_customers） |
| `/api/data/download` | GET | 下载全量模拟存贷数据 CSV |
| `/api/report/download` | GET | 下载 Markdown 分析报告 |
| `/api/report/llm-analysis` | GET | 大模型智能分析建议（未配置回退规则建议） |
| `/api/debug/trace` | GET | 分析全流程中间计算结果追溯（定价 / EVA / 场景 / 批量情景） |

### 请求示例

**生成模拟数据:**

```json
POST /api/simulate
{
    "n_customers": 200,
    "n_deposits": 300,
    "n_loans": 250,
    "seed": 42
}
```

**运行分析:**

```json
POST /api/analyze
{
    "capital_ratio": 0.10,
    "capital_cost_rate": 0.10,
    "rate_up_bps": 50,
    "rate_down_bps": -50
}
```

## 环境变量

复制 `.env.example` 为 `.env` 可自定义配置：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| FLASK_PORT | 5302 | 服务端口 |
| FLASK_HOST | 127.0.0.1 | 监听地址 |
| FLASK_DEBUG | false | 调试模式 |
| DEFAULT_N_CUSTOMERS | 200 | 默认客户数量 |
| DEFAULT_N_DEPOSITS | 300 | 默认存款笔数 |
| DEFAULT_N_LOANS | 250 | 默认贷款笔数 |
| DEFAULT_SEED | 42 | 默认随机种子 |
| DEFAULT_RATE_UP_BPS | 50 | 默认升息基点 |
| DEFAULT_RATE_DOWN_BPS | -50 | 默认降息基点 |
| LOG_LEVEL | INFO | 日志级别 |
| MAAS_PROVIDER | OpenAI | 大模型服务商（OpenAI 兼容） |
| MAAS_BASE_URL | __YOUR_BASE_URL__ | 大模型兼容端点 |
| MAAS_API_KEY | __YOUR_API_KEY__ | 大模型 API Key，为空时自动回退规则建议 |
| MAAS_MODEL | __YOUR_MODEL_DEPLOYMENT_ID__ | 大模型名称（按需填写） |
| LLM_ENABLED | true | 是否启用大模型分析 |
| LLM_TEMPERATURE | 0.3 | 生成温度 |
| LLM_TIMEOUT | 60 | 请求超时（秒） |
| LLM_MAX_COMPLETION_LENGTH | 1200 | 最大输出长度 |

## 目录说明

| 路径 | 说明 |
|------|------|
| `backend/` | `app.py`（Flask REST API）+ `config.py`（环境配置） |
| `frontend/` | `index.html` + `app.js` + `core.css`（Bootstrap 5 页面与交互逻辑） |
| `start.sh` / `start.ps1` | Linux/macOS 与 Windows 一键启动脚本 |
| `requirements.txt` | Web 演示依赖 |
| `.env.example` | 环境变量样例（端口、模拟数据默认值、大模型配置） |

## 配置与安全

- 端口、模拟数据默认值与日志级别均通过 `.env` 覆盖（复制 `.env.example`）
- 大模型配置（`MAAS_*` / `LLM_*`）仅放在 `.env`，禁止提交 API Key；未配置时自动回退规则建议
- 敏感配置与演示语料均须脱敏，全部数据为随机合成，不可用于真实银行业务

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 无引用 |

## 说明

本服务由 `agent/ftp_engine/` 提供计算引擎，`dryrun/backend/app.py` 仅负责 HTTP 编排。
全部数据为随机合成模拟数据，仅用于教学演示，不可用于真实银行业务。
