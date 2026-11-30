# bank-oprisk-kit · Web 演示环境（dryrun）


| 中文名称 | 操作风险计量可运行样板            |
| ---- | ---------------------- |
| 英文名称 | bank-oprisk-kit-dryrun |

操作风险计量（bank-oprisk-kit）的 Flask 前后端演示环境，提供完整的 REST API 与网页交互界面。

> ⚠️ 本环境全部数据为**随机模拟合成**，仅用于学习、研究、演示，**不可直接用于银行生产合规**，代码库不含任何真实金融机构敏感数据。

## 基本功能

- **数据生成**：配置样本规模后一键生成操作风险模拟损失、自评估、KRI 与财务数据
- **计量分析**：跑通 LDC / RCSA / KRI / 情景分析 / 监管资本（BIA + TSA）/ 实验扩展全流程
- **过程追溯**：`/api/debug/trace` 返回 8 步计算的中间量（TSA 的 BI 三分量、BIC 分档、ILM 代入值等）
- **结果展示与导出**：指标卡片、PNG 图表、方法论 wiki（`/wiki`），支持下载 CSV 打包数据与 Markdown / Excel 报告
- **大模型智能分析**：未配置大模型时自动回退内置规则建议，接口始终可用

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 教学演示 |
| 对应场景 | [`../`](../) `bank-oprisk-kit` |
| 依赖 Agent | [`../agent/`](../agent/)（`oprisk_engine` 计算引擎） |
| 输入 | 模拟数据规模参数、情景与计量参数 |
| 输出 | 计量结果与 trace、图表 PNG、CSV / Markdown / Excel 报告 |

## 架构概览

```
前端页面 / 方法论 wiki（frontend/index.html、wiki.html、app.js）
   →  Flask 后端 REST API（backend/app.py，含 trace）
   →  操作风险计算引擎（../agent/oprisk_engine/）
   →  大模型分析（MAAS/OpenAI 兼容，未配置回退规则建议）
```

## 快速开始

```bash
# Windows（PowerShell）
.\start.ps1

# Linux / macOS
bash start.sh
```

启动后浏览器访问 <http://127.0.0.1:5303/>（方法论 wiki 见 <http://127.0.0.1:5303/wiki>）。

端口默认 **5303**，可在 `.env` 中修改（复制 `.env.example` 为 `.env`）。

## API 一览

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/simulate` | 生成操作风险模拟数据 |
| POST | `/api/analyze` | 执行计量分析（LDC/RCSA/KRI/情景/资本/实验） |
| GET | `/api/debug/trace` | 返回 8 步计算中间过程（trace） |
| GET | `/api/charts/<name>` | 返回 PNG 图表 |
| GET | `/api/data/download` | 下载模拟数据（CSV 打包 zip） |
| GET | `/api/report/download` | 下载 Markdown / Excel 报告 |
| GET | `/api/report/llm-analysis` | 大模型智能分析建议（未配置时回退规则建议） |
| GET | `/` | 前端首页 |
| GET | `/wiki` | 方法论 wiki |
| GET | `/api/health` | 健康检查 |

## 目录说明

```
dryrun/
├── backend/
│   ├── app.py       # Flask 后端（含 trace）
│   └── config.py    # 环境配置
├── frontend/
│   ├── index.html   # 前端首页
│   ├── app.js       # 前端逻辑
│   ├── core.css     # 样式
│   └── wiki.html    # 方法论 wiki
├── start.sh / start.ps1
├── .env.example
└── requirements.txt
```

## 计算中间过程（trace）

`/api/debug/trace` 返回 8 个步骤的中间量，重点展示新标准法（TSA）的逐步代入：

- **Step 1** 模拟数据生成 → **Step 2** LDC → **Step 3** RCSA → **Step 4** KRI
- **Step 5** 情景分析（蒙特卡洛）→ **Step 6** 监管资本（BIA + TSA 逐步代入）
- **Step 7** 实验扩展（非监管）→ **Step 8** 报表与可视化

TSA 的 BI 三分量（ILDC / SC / FC）、BIC 分档、`ILM = ln(e−1+(LC/BIC)^0.8)` 均给出计算式与代入值，便于审计与复现。

## 大模型智能分析

`/api/report/llm-analysis` 在计量完成后调用大模型对操作风险结果做深度解读，输出结构化中文建议；**未配置大模型时自动回退到内置规则建议**，接口始终可用。

通过环境变量配置（复制 `.env.example` 为 `.env`，`MAAS_*` 优先、`LLM_*` 兜底）：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `MAAS_PROVIDER` | OpenAI | 大模型服务商（OpenAI 兼容） |
| `MAAS_BASE_URL` | __YOUR_BASE_URL__ | 大模型兼容端点 |
| `MAAS_API_KEY` | （空） | 大模型 API Key，为空时自动回退规则建议 |
| `MAAS_MODEL` | __YOUR_MODEL_DEPLOYMENT_ID__ | 大模型名称（按需填写） |
| `LLM_ENABLED` | true | 是否启用大模型分析 |
| `LLM_TEMPERATURE` | 0.3 | 生成温度 |
| `LLM_TIMEOUT` | 60 | 请求超时（秒） |
| `LLM_MAX_COMPLETION_LENGTH` | 1200 | 最大输出长度 |

> 大模型输出仅作为「辅助分析建议」，不替代监管口径或风险决策。

## 配置与安全

- 端口与运行参数通过 `.env` 覆盖（复制 `.env.example`）
- 大模型配置（`MAAS_*` / `LLM_*`）仅放在 `.env`，禁止提交 API Key；未配置时自动回退规则建议
- 全部数据为随机模拟合成，演示语料须脱敏，不可用于银行生产合规

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 无引用 |
