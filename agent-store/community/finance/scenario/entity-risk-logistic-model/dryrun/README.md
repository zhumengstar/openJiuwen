# Entity Risk Logistic Model — Web 演示


| 中文名称 | 主体违约风险评估可运行样板                     |
| ---- | --------------------------------- |
| 英文名称 | entity-risk-logistic-model-dryrun |

Web 演示：配置样本与正则化参数，训练逻辑回归风险模型，查看 ROC/KS 图表与高风险主体列表，并下载风险报告 CSV。

## 基本功能

- 配置样本量、违约比例、随机种子，生成模拟训练数据
- 调整正则化类型、IV/VIF 阈值，训练完整模型流水线
- 展示核心指标卡片、ROC/KS 图表、特征分析与高风险主体列表
- 大模型智能分析：调用 OpenAI 兼容大模型生成详细分析建议，未配置时回退规则建议
- 下载完整风险报告 CSV

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 风控建模人员、业务演示观众 |
| 典型触发 | 启动 Web 演示后按 Step 1→2→3 完成数据生成、训练与结果查看 |
| 金融子域 | 主体风险建模（[`../`](../) `entity-risk-logistic-model`） |
| 输入 | 样本量/违约比例/种子、正则化与 IV/VIF 阈值 |
| 输出 | 模型指标与图表、高风险主体列表、风险报告 CSV |

## 架构概览

```
前端页面（frontend/index.html、app.js、wiki.html）
   →  Flask 后端 REST API（backend/app.py）
   →  主体违约建模引擎（../agent/risk_engine/）
   →  大模型分析（MAAS/OpenAI 兼容，未配置回退规则建议）
```

## 快速开始

### 环境要求
- Python ≥ 3.10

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

启动后访问 `http://localhost:5300`

## 使用流程

1. **Step 1** — 配置样本量、违约比例、随机种子，点击"生成数据"
2. **Step 2** — 调整正则化类型、IV/VIF 阈值，点击"开始训练"
3. **Step 3** — 查看核心指标卡片、ROC/KS 图表、特征分析、高风险主体列表
4. 可下载完整风险报告 CSV

## API 接口

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/health` | GET | 健康检查 |
| `/api/simulate` | POST | 生成模拟数据 |
| `/api/train` | POST | 训练完整模型流水线 |
| `/api/session` | GET | 当前会话状态 |
| `/api/report/text` | GET | 生成规则版分析报告（Markdown） |
| `/api/report/llm-analysis` | GET | 大模型智能分析建议（未配置回退规则建议） |
| `/api/report/download` | GET | 下载风险报告 CSV |
| `/api/charts/<run_id>/<filename>` | GET | 获取图表图片 |

### 请求示例

**生成模拟数据:**
```json
POST /api/simulate
{
    "n_samples": 1500,
    "risk_ratio": 0.10,
    "seed": 42
}
```

**训练模型:**
```json
POST /api/train
{
    "penalty": "l1",
    "C": 0.8,
    "max_bins": 10,
    "iv_threshold": 0.015,
    "vif_threshold": 8.0
}
```

## 环境变量

复制 `.env.example` 为 `.env` 可自定义配置：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| FLASK_PORT | 5300 | 服务端口 |
| FLASK_HOST | 127.0.0.1 | 监听地址 |
| FLASK_DEBUG | false | 调试模式 |
| ENABLE_CACHE | true | 启用训练缓存 |
| CACHE_TTL_HOURS | 24 | 缓存有效期 |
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
| `frontend/` | `index.html` + `app.js` + `core.css` + `wiki.html`（页面、交互与业务说明） |
| `start.sh` / `start.ps1` | Linux/macOS 与 Windows 一键启动脚本 |
| `requirements.txt` | Web 演示依赖 |
| `.env.example` | 环境变量样例（端口、缓存、大模型配置） |

## 配置与安全

- 端口、缓存与训练参数通过 `.env` 覆盖（复制 `.env.example`）
- 大模型配置（`MAAS_*` / `LLM_*`）仅放在 `.env`，禁止提交 API Key；未配置时自动回退规则建议
- 全部数据为模拟生成，演示语料须脱敏，模型输出不构成信贷决策依据

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 无引用 |
