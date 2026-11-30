# 市场风险计量 — Web 演示

| 中文名称 | 市场风险计量可运行样板             |
| ---- | ----------------------- |
| 英文名称 | bank-mktrisk-kit-dryrun |

FastAPI 后端 + Streamlit 看板，端到端演示市场风险计量闭环：
模拟台账数据 → 数据校验 → 敞口计量 → IRRBB → VaR / sVaR → 标准法资本 →
压力测试 → 回测 → 限额监测 → What-If 仿真 → 智能分析 → 报表图表。

> ⚠️ 全部数据为随机合成模拟数据，监管系数为教学示意值，仅用于学习、研究、
> 演示，不可直接用于银行生产合规与监管报送。

## 基本功能

- 一键生成交易 / 银行账户头寸与风险因子时序（可配置规模与随机种子）
- 交易账户净敞口（利率 / 汇率 / 股票 / 商品）与 IRRBB 重定价缺口 + NII/EVE 冲击
- VaR / sVaR 三方法计量（参数法 / 历史模拟 / 蒙特卡洛）与内部模型法资本
- 标准法资本（利率三区域 / 汇率 / 股票 / 商品）双轨对照
- 压力测试（历史情景 + 假设情景）与 VaR 回测（监管三色区）与限额监测
- What-If 仿真：新增 / 调减头寸的事前测算
- 大模型智能分析（未配置自动回退内置规则建议）
- Markdown / Excel / CSV 报表与指标时序（SQLite）下载

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) `bank-mktrisk-kit` |
| 依赖 Agent | `../agent/mktrisk_engine`（计量引擎） |

## 架构概览

```
Streamlit 看板 (frontend/dashboard.py, :8501)
        │  HTTP /api/*
        ▼
FastAPI 后端 (backend/app.py, :5305)
        │
        ▼
mktrisk_engine (../agent)  ──▶  output/（报表 / 图表 / SQLite 指标时序）
```

## 快速开始

### 环境要求

- Python >= 3.10

### 一键启动

**Windows:**
```powershell
cd dryrun
.\start.ps1
```

**Linux / macOS:**
```bash
cd dryrun
bash start.sh
```

启动后访问看板 **http://localhost:8501**，
后端 API 文档见 **http://127.0.0.1:5305/docs**。

### 手动启动（两个终端）

```bash
cd dryrun
pip install -r requirements.txt
cp .env.example .env          # 可选：配置端口 / 大模型

# 终端 1 — FastAPI 后端
python backend/app.py

# 终端 2 — Streamlit 看板
python -m streamlit run frontend/dashboard.py --server.port 8501
```

### 验收

1. 左侧面板点击「🎲 生成模拟数据」→ 主区域出现数据概览与台账预览
2. 点击「📊 运行计量分析」→ 出现风险计量指标卡片与各明细页签
3. 「⛈️ 压力测试」查看历史 / 假设情景压力下 ΔMV / ΔNII / ΔEVE
4. 「🧪 What-If 仿真」添加动作并执行，观察 VaR 与资本前后对比
5. 「📄 报表与下载」下载 Markdown / Excel / CSV 报表

## 目录说明

| 路径 | 说明 |
|------|------|
| `backend/app.py` | FastAPI 后端（API 路由 + 会话管理 + 报表导出） |
| `frontend/dashboard.py` | Streamlit 看板（指标卡片 / 图表 / What-If / 下载） |
| `frontend/wiki.html` | 业务逻辑 Wiki 页（计算过程与实时结果） |
| `config.py` | 共用配置（端口 / 默认参数，读取 `.env`） |
| `requirements.txt` | 依赖清单 |
| `.env.example` | 环境变量样例（复制为 `.env` 使用） |
| `start.ps1` / `start.sh` | 一键启动脚本（安装依赖 → 后端 → 看板） |

## API 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/health` | 健康检查 |
| GET | `/api/session` | 当前会话状态 |
| POST | `/api/simulate` | 生成模拟台账 / 因子时序数据 |
| POST | `/api/analyze` | 运行完整计量闭环（校验→敞口→IRRBB→VaR→标准法→压力→回测→限额→报表） |
| GET | `/api/exposures` | 交易账户净敞口（分类别 / 因子 / 多空） |
| GET | `/api/irrbb` | 银行账户 IRRBB（重定价缺口 / NII / EVE） |
| GET | `/api/var` | VaR / sVaR 三方法与内部模型法资本 |
| GET | `/api/standard` | 标准法资本分项明细 |
| GET | `/api/stress` | 压力测试结果（历史 + 假设情景） |
| GET | `/api/backtest` | VaR 回测与逐日突破明细 |
| GET | `/api/limits` | 限额监测明细与超限告警 |
| POST | `/api/whatif` | What-If 仿真（动作列表） |
| GET | `/api/history` | 指标时序历史（SQLite，可选 `?indicator=`） |
| GET | `/api/charts/<name>` | 图表 PNG（pnl_dist / var_series / gap_bars / stress_mv / rate_curve） |
| GET | `/api/report` | Markdown 报告与结构化章节 |
| GET | `/api/report/llm-analysis` | 大模型智能分析（未配置回退规则建议） |
| GET | `/api/data/download` | 模拟数据下载（`?table=trading_positions\|banking_positions\|factor_returns\|market_data\|all`） |
| GET | `/api/report/download` | 下载 Markdown 报告 |
| GET | `/api/excel/download` | 下载 Excel 计量报表 |

### 请求示例

**生成模拟数据:**
```json
POST /api/simulate
{
    "n_trading": 90,
    "n_banking": 80,
    "seed": 42,
    "trading_scale": 5000000000,
    "banking_scale": 80000000000
}
```

**What-If 仿真（新增利率多头 + 调减汇率头寸）:**
```json
POST /api/whatif
{
    "actions": [
        {"type": "add_position", "risk_category": "利率",
         "amount": 500000000, "direction": 1, "duration": 4.0},
        {"type": "reduce_position", "risk_category": "汇率", "amount": 200000000}
    ]
}
```

## 配置与安全

- 敏感配置仅放 `.env`（参考 `.env.example`），禁止提交密钥
- 大模型分析为可选项：配置 `MAAS_API_KEY` / `MAAS_BASE_URL` / `MAAS_MODEL`
  后启用；未配置或调用失败时自动回退内置规则建议
- 演示数据全部为代码合成，不涉及任何真实金融机构数据

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| 计量引擎 Agent | `../agent/mktrisk_engine/` |
| 流水线脚本 | `../agent/run_pipeline.py` |
| 监管系数配置 | `../agent/mktrisk_engine/config.yaml` |

## 开源协议

本项目采用 [Apache License 2.0](../LICENSE)，与 openJiuwen 主仓库保持一致。

Copyright 2026 openJiuwen Contributors
