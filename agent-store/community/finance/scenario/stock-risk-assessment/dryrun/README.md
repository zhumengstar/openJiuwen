# 股票组合风险评估与计量 - Web 演示应用


| 中文名称 | 股票池组合风险评估可运行样板               |
| ---- | ---------------------------- |
| 英文名称 | stock-risk-assessment-dryrun |

Web 演示：配置股票组合持仓与基准参数，执行 Alpha/Beta/R² 等风险评估，查看风险拆解与调仓建议，并导出 Excel 报告。

## 基本功能

- 配置多只股票代码与权重，选择基准指数、滚动窗口与回归方法
- 输出 Alpha/Beta/R²、组合合理性评分、系统性/非系统性风险拆解
- 智能调仓建议（保守/稳健/进取）；导出 Excel 报告或风险图表
- 大模型智能分析：调用 OpenAI 兼容大模型生成详细分析建议，未配置时回退规则建议
- 支持模拟数据或 akshare/yfinance 实盘数据

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 投资组合分析人员、风控演示观众 |
| 典型触发 | 启动 Web 应用后配置持仓并点击「开始评估」 |
| 金融子域 | 股票组合风险（[`../`](../) `stock-risk-assessment`） |
| 输入 | 股票代码/权重、基准指数、窗口与回归参数 |
| 输出 | 风险指标卡片、调仓建议、Excel/图表报告 |


## 架构概览

```
前端 / CLI  →  后端 / Agent  →  Skill / MCP / 外部服务
```

## 快速开始

### 环境要求

- Python ≥ 3.10
- pip

### 安装与启动

**Windows:**
```powershell
.\start.ps1
```

**Linux / macOS:**
```bash
bash start.sh
```

**手动启动:**
```bash
pip install -r requirements.txt
cp .env.example .env        # 编辑配置（可选）
python backend/app.py
```

启动后访问 `http://localhost:5200`

### 使用流程

1. **配置持仓**：在左侧面板输入股票代码和权重（%），可添加多只股票
2. **选择参数**：选择基准指数、滚动窗口大小、回归方法
3. **开始评估**：点击「开始评估」按钮
4. **查看结果**：
   - 核心指标卡片（Alpha / Beta / R² / 观测数）
   - 组合合理性评分（100分制）
   - 风险拆解（系统性 vs 非系统性风险）
   - 智能调仓建议（保守/稳健/进取三种策略）
   - 滚动窗口汇总
5. **导出报告**：可导出 Excel 完整报告或生成风险图表

### 数据模式

- **模拟数据（演示）**：无需额外安装数据源库，使用算法生成的模拟数据
- **实盘数据**：需要安装 akshare（A股）或 yfinance（美股/港股）：
  ```bash
  pip install akshare yfinance
  ```

### API 接口

| 接口 | 方法 | 说明 |
|------|------|------|
| `/` | GET | 前端页面 |
| `/api/health` | GET | 健康检查 |
| `/api/portfolio/evaluate` | POST | 组合风险评估 |
| `/api/portfolio/report` | POST | 生成报告（Excel/图表/控制台） |
| `/api/report/llm-analysis` | POST | 大模型智能分析建议（未配置回退规则建议） |
| `/api/portfolio/synthetic` | POST | 生成模拟数据 |
| `/api/portfolio/download` | GET | 下载报告文件 |

### 配置说明

编辑 `.env` 文件（首次启动时自动从 `.env.example` 复制）：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `FLASK_PORT` | 5200 | 服务端口 |
| `FLASK_DEBUG` | false | 调试模式 |
| `DEFAULT_BENCHMARK` | DEMO000.SH | 默认基准指数 |
| `DEFAULT_WINDOW` | 60 | 默认滚动窗口（交易日） |
| `ENABLE_CACHE` | true | 启用结果缓存 |
| `MAAS_PROVIDER` | OpenAI | 大模型服务商（OpenAI 兼容） |
| `MAAS_BASE_URL` | __YOUR_BASE_URL__ | 大模型兼容端点 |
| `MAAS_API_KEY` | （空） | 大模型 API Key，为空时自动回退规则建议 |
| `MAAS_MODEL` | __YOUR_MODEL_DEPLOYMENT_ID__ | 大模型名称（按需填写） |
| `LLM_ENABLED` | true | 是否启用大模型分析 |
| `LLM_TEMPERATURE` | 0.3 | 生成温度 |
| `LLM_TIMEOUT` | 60 | 请求超时（秒） |
| `LLM_MAX_COMPLETION_LENGTH` | 1200 | 最大输出长度 |

## 目录说明

| 路径 | 说明 |
|------|------|
| （见本目录） | 按实际子目录补充说明 |

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 演示语料须脱敏，禁止真实客户 PII / 生产地址入库

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop | `../../../workshop/…` |
