# 股票池组合风险评估与计量 (Stock Portfolio Risk Assessment)


| 中文名称 | 股票池组合风险评估             |
| ---- | --------------------- |
| 英文名称 | stock-risk-assessment |

## 基本功能

- **CAPM 风险计量**：OLS + Newey-West 稳健回归，估计组合 Alpha、Beta 与市场风险敞口
- **风险拆解**：将总风险分解为系统性（市场驱动）与非系统性（个股特质）成分
- **组合评分**：100 分制从 Alpha、Beta、风险稳定性三维度量化评估组合质量
- **滚动测算**：60/120 日滚动窗口输出 α、β 时序，识别敞口动态变化
- **智能调仓建议**：基于评估结果输出保守/稳健/进取三种策略差异化建议
- **Web 演示**：`dryrun/` Flask 应用，支持输入持仓、选择基准并导出报告

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 量化研究员、组合经理、个人/机构持仓复盘人员 |
| 典型触发 | 需评估股票池相对示例基准指数的风险收益特征 |
| 金融子域 | 权益投研 / 组合风险管理 |
| 输入 | 股票代码 + 权重组合、基准指数、历史行情（akshare/yfinance） |
| 输出 | Alpha/Beta、风险拆解、组合评分、调仓建议、Excel/控制台报告 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | CAPM 风险计量引擎 `risk_engine/`，须有 `agent/README.md` |
| `dryrun/` | 有内容 | Flask 后端 + Web 前端可运行样板，须有 `dryrun/README.md` |
| `testcase/` | 有内容 | 单元测试 + 端到端测试 |
| `skills/` | 空 | 未封装 skill |
| `mcp/` | 空 | 未对接 MCP 协议 |
| `tools/` | 空 | 核心逻辑集成在 `agent/risk_engine/` 中 |
| `dataset/` | 空 | 行情数据由数据源接口运行时获取 |
| `model/` | 空 | 无模型训练/微调产物 |
| `doc/` | 空 | 功能说明见 `../README.md` 与 `dryrun/README.md` |

## workshop 引用

- skill: 无
- mcp: 无
- tool: 无

本场景的 CAPM 计量、风险拆解与调仓建议均为目录内自实现（`agent/risk_engine/`、`dryrun/backend/`），未引用 `workshop/` 下的 skill / mcp / tool 资产。

## 如何运行

- Web 演示（Flask 前后端）：`cd dryrun` 后执行 `start.ps1` / `start.sh`，默认 http://localhost:5200，详见 [dryrun/README.md](dryrun/README.md)
- 引擎模块与参数说明：见 [agent/README.md](agent/README.md)
- 计量参数与数据源切换：`agent/risk_engine/config.yaml`

## 项目概述

轻量化、可复用、可扩展的股票组合风险评估与归因开源工具库。核心通过 CAPM 模型计算组合 Alpha、Beta 等风险收益指标，配套风险拆解、合理性校验、调仓建议模块。

**适用场景：** A股/港股/美股股票池、手动持仓组合、量化选股组合的风险评估与持仓复盘。

## 核心能力

| 能力模块 | 说明 |
|---------|------|
| **Alpha/Beta 计量** | 基于 CAPM 模型的 OLS + Newey-West 稳健回归，精准估计组合超额收益与市场风险敞口 |
| **风险拆解** | 将组合总风险分解为系统性风险（市场驱动）与非系统性风险（个股特质），识别风险来源 |
| **组合评分** | 100分量化评分体系，从Alpha、Beta、风险稳定性三维度评估组合质量 |
| **滚动测算** | 60/120日滚动窗口，输出α、β时序曲线，识别风险敞口动态变化 |
| **智能调仓** | 基于评估结果，输出保守/稳健/进取三种策略的差异化调仓建议 |

## 目录结构

```
stock-risk-assessment/
├── README.md
├── agent/                         # 核心计算引擎（纯算法，无web依赖）
│   └── risk_engine/
│       ├── capm_calculator.py     # CAPM核心计算（OLS+Newey-West）
│       ├── risk_decomposer.py     # 风险拆解（系统/非系统风险）
│       ├── rolling_window.py      # 滚动窗口测算
│       ├── portfolio_builder.py   # 组合收益加权计算
│       ├── data_loader.py         # 数据源接入（akshare/yfinance）
│       └── config.yaml            # 计算参数配置
├── dataset/                       # [预留] 数据集目录
├── doc/                           # [预留] 文档目录
├── dryrun/                        # 可运行Web演示应用
│   ├── backend/
│   │   ├── app.py                 # Flask 主服务
│   │   ├── config.py              # 环境配置
│   │   ├── portfolio_evaluator.py # 组合评分（100分制）
│   │   ├── strategy_advisor.py    # 智能调仓建议
│   │   └── report_generator.py    # Excel/控制台报告生成
│   └── frontend/
│       ├── index.html             # 前端页面
│       ├── app.js                 # 前端交互逻辑
│       └── core.css               # 样式
├── mcp/                           # [预留] MCP服务引用目录
├── model/                         # [预留] 模型文件目录
├── skills/                        # [预留] Skill引用目录
├── tools/                         # [预留] 工具引用目录
└── testcase/                      # 测试套件
    ├── ut/                        # 单元测试
    └── e2e/                       # 端到端测试
```

## 快速开始

### 环境要求

- Python ≥ 3.10
- pip

### 安装与启动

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

启动后访问 `http://localhost:5200`。

### 使用流程

1. 在 Web 页面输入股票组合（代码 + 权重）
2. 选择基准指数（示例指数A / B / C / D）
3. 选择测算区间和滚动窗口参数
4. 点击"开始评估"，获取风险评估报告
5. 查看评分、风险拆解图表、调仓建议
6. 可导出 Excel 完整报告

### API 接口

**健康检查:**
```
GET /api/health
```

**组合风险评估:**
```
POST /api/portfolio/evaluate
Content-Type: application/json
{
    "holdings": [{"symbol": "DEMO000.SZ", "weight": 0.3}, ...],
    "benchmark": "DEMO000.SH",
    "start_date": "2024-01-01",
    "end_date": "2025-01-01",
    "window": 60
}
```

**导出报告:**
```
POST /api/portfolio/report
Content-Type: application/json
{ ... }
```

## 核心算法

### CAPM 模型

$$R_p - R_f = \alpha + \beta(R_m - R_f) + \epsilon$$

- **α (Alpha):** 詹森阿尔法，代表组合主动超额收益能力
- **β (Beta):** 市场风险系数，代表组合系统性风险敞口
- **ε:** 残差收益，对应非系统性风险

### 风险拆解

- 总风险 = 系统性风险（β² × σ²_m）+ 非系统性风险（σ²_ε）
- 年化波动率：σ_annual = σ_daily × √252

### 工程优化

1. **加权组合收益:** 根据个股持仓权重精准加权，支持动态权重
2. **稳健回归:** Newey-West HAC 稳健标准误，修正时间序列自相关与异方差
3. **滚动窗口:** 60/120日滚动测算，输出时序α/β曲线

### 评分体系 (100分制)

| 评估维度 | 评分标准 | 分值 |
|---------|---------|------|
| Alpha 超额收益 | α>0=50分, α≈0=20分, α<0=0分 | 50 |
| Beta 风险适配 | 0.8≤β≤1.2=30分, 边缘区间=15分, 其余=0分 | 30 |
| 风险稳定性 | 非系统风险<30%=20分, 30%-50%=10分, >50%=0分 | 20 |

**评级:** 80-100分 优质 | 60-79分 合格 | <60分 需优化

## 技术栈

| 组件 | 技术 |
|------|------|
| 后端框架 | Flask + Flask-CORS |
| 科学计算 | numpy, pandas, scipy |
| 回归分析 | statsmodels (OLS + Newey-West HAC) |
| 数据源 | akshare (A股), yfinance (美股/港股) |
| 报告生成 | openpyxl (Excel), matplotlib (图表) |
| 前端 | Bootstrap 5 + 原生 JavaScript |

## 数据源配置

项目默认使用开源免费数据源，无商业依赖：

- **A股数据:** akshare（默认启用）
- **美股/港股数据:** yfinance（默认启用）
- **无风险利率:** 1年期国债收益率（akshare获取）
- **基准指数:** 示例指数A/B/C/D（可自定义）

在 `agent/risk_engine/config.yaml` 中可切换数据源与基准指数。

## 开源协议

Apache License 2.0
