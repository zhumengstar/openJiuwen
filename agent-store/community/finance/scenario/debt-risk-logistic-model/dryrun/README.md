# Debt Risk Logistic Model — Web 演示

| 中文名称 | 债项信用风险评估可运行样板              |
| ---- | -------------------------- |
| 英文名称 | debt-risk-logistic-model-dryrun |

Web 演示：配置样本与建模参数，训练债项违约 Logistic 回归模型，查看 ROC/KS 图表与高风险债务工具列表，并下载风险报告 CSV。

## 基本功能

- **数据生成**：配置样本量、违约比例、随机种子，生成模拟债项数据
- **模型训练**：调整正则化类型、IV/VIF 阈值与评分卡参数，跑通七步建模流水线（特征工程 + 回归 + 校准 + 评估 + 评分）
- **结果展示**：核心指标卡片（AUC/KS/F1/PSI）、ROC/KS 曲线、特征重要性、WOE 分箱图与高风险债务工具列表
- **预测与导出**：支持单笔/批量违约风险预测，下载全量模拟数据 CSV 与风险报告 CSV
- **过程追溯**：`/api/debug/trace` 返回建模全流程中间量（WOE、系数、校准前后对比等）
- **大模型智能分析**：未配置大模型时自动回退内置规则建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 教学演示 |
| 对应场景 | [`../`](../) `debt-risk-logistic-model` |
| 依赖 Agent | [`../agent/`](../agent/)（`risk_engine` 建模引擎） |
| 输入 | 样本量/违约比例/种子、正则化与 IV/VIF 阈值、评分卡参数 |
| 输出 | 模型指标与图表、高风险债务工具列表、CSV / 风险报告 |

## 架构概览

```
前端页面（frontend/）
   →  Flask 后端 REST API（backend/app.py，含 trace）
   →  建模引擎（../agent/risk_engine/）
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

启动后访问 `http://localhost:5400`

## 使用流程

1. **Step 1** — 配置样本量、违约比例、随机种子，点击"生成数据"
2. **Step 2** — 调整正则化类型、IV/VIF 阈值、评分卡参数，点击"开始训练"
3. **Step 3** — 查看核心指标卡片（AUC/KS/F1/PSI）、ROC/KS 曲线、特征重要性、WOE 分箱图、高风险债务工具列表
4. 可下载全量模拟数据 CSV 或风险报告 CSV

## API 接口

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/health` | GET | 健康检查 |
| `/api/simulate` | POST | 生成模拟债务数据 |
| `/api/train` | POST | 训练完整建模流水线（特征工程 + 回归 + 校准 + 评估 + 评分） |
| `/api/predict` | POST | 单笔/批量债务违约风险预测 |
| `/api/session` | GET | 当前会话状态 |
| `/api/report/text` | GET | 生成债务风险分析文本报告 |
| `/api/report/llm-analysis` | GET | 大模型智能分析建议（未配置回退规则建议） |
| `/api/report/download` | GET | 下载风险报告 CSV |
| `/api/data/download` | GET | 下载全量模拟数据 CSV |
| `/api/debug/trace` | GET | 建模全流程中间计算结果追溯（WOE、系数、校准前后对比等） |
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
    "vif_threshold": 8.0,
    "base_score": 600,
    "base_odds": 50,
    "pdo": 50
}
```

**批量预测:**
```json
POST /api/predict
{
    "features": [
        {
            "debt_amount": 500000,
            "lgd": 0.35,
            "ead": 0.65,
            "maturity": 2.5,
            "collateral_coverage": 0.25,
            "seniority_level": 3,
            "industry_risk": 0.12,
            "issuer_rating": 2,
            "covenant_strength": 0.50,
            "interest_coverage": 1.8,
            "debt_service_coverage": 1.1
        }
    ]
}
```

## 模型训练参数

| 参数 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `penalty` | string | `"l1"` | 正则化类型：`l1`（Lasso 稀疏化）或 `l2`（Ridge 平滑） |
| `C` | float | `1.0` | 正则化强度的倒数，值越小正则化越强 |
| `max_bins` | int | `10` | WOE 分箱的最大箱数 |
| `iv_threshold` | float | `0.02` | IV 值筛选阈值，低于此值的特征被剔除 |
| `vif_threshold` | float | `10.0` | VIF 多重共线性阈值，高于此值的特征被剔除 |
| `base_score` | int | `600` | 评分卡基准分 |
| `base_odds` | int | `50` | 基准分对应的好坏比（Odds） |
| `pdo` | int | `50` | Points to Double Odds：好坏比翻倍时评分的变化量 |

### 建模流水线（七步）

训练接口 `/api/train` 内部执行完整的七步流水线：

| 步骤 | 说明 |
|------|------|
| Step 1 — 数据划分 | 按时序将数据划分为训练集（70%），贴近真实风控建模场景 |
| Step 2 — 特征工程 | 分位数分箱 → WOE 编码 → IV 值筛选 → VIF 多重共线性检验 |
| Step 3 — 模型训练 | Logistic 回归（saga 求解器，balanced 类权重，最大 1000 次迭代） |
| Step 4 — 概率校准 | Platt Scaling（5 折交叉验证），输出 Brier Score 和 ECE 前后对比 |
| Step 5 — 模型评估 | AUC、KS、Gini、Precision、Recall、F1、Accuracy、PSI、混淆矩阵 |
| Step 6 — 风险评分 | 标准评分卡刻度转换，五级风险分层，最优 KS 阈值确定 |
| Step 7 — 图表生成 | ROC 曲线、KS 曲线、评分分布直方图、WOE 分箱图、系数图等 |

## 债务特征说明

模型使用 11 个风险特征维度，分为五大类别。目标变量 `is_default` 标识债务工具是否发生违约（0 = 正常，1 = 违约）。

### 规模类

| 特征字段 | 中文名称 | 说明 |
|----------|----------|------|
| `debt_amount` | 债务规模 | 债务工具的面值/本金规模 |
| `ead` | 违约敞口 (EAD) | 违约发生时的风险敞口比例（Exposure at Default） |

### 信用类

| 特征字段 | 中文名称 | 说明 |
|----------|----------|------|
| `lgd` | 违约损失率 (LGD) | 违约发生后的预期损失比例（Loss Given Default） |
| `issuer_rating` | 发行人评级 | 发行人信用评级等级 |

### 期限与结构类

| 特征字段 | 中文名称 | 说明 |
|----------|----------|------|
| `maturity` | 债务期限 | 债务的剩余期限（年） |
| `seniority_level` | 优先级层级 | 债务在清偿顺序中的优先级（数值越小越优先受偿） |

### 保障类

| 特征字段 | 中文名称 | 说明 |
|----------|----------|------|
| `collateral_coverage` | 担保覆盖率 | 担保物价值对债务本金的覆盖比例 |
| `covenant_strength` | 合约条款强度 | 债务合约中保护性条款的强度评分 |
| `interest_coverage` | 利息覆盖率 | EBIT / 利息支出，衡量付息能力 |
| `debt_service_coverage` | 偿债覆盖率 | 经营性现金流 / 到期债务本息，衡量偿债能力 |

### 环境类

| 特征字段 | 中文名称 | 说明 |
|----------|----------|------|
| `industry_risk` | 行业风险 | 债务所属行业的系统性风险水平 |

## 环境变量

复制 `.env.example` 为 `.env` 可自定义配置：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| FLASK_PORT | 5301 | 服务端口 |
| FLASK_HOST | 127.0.0.1 | 监听地址 |
| FLASK_DEBUG | false | 调试模式 |
| ENABLE_CACHE | true | 启用训练缓存 |
| CACHE_TTL_HOURS | 24 | 缓存有效期（小时） |
| DEFAULT_N_SAMPLES | 5000 | 默认模拟样本量 |
| DEFAULT_RISK_RATIO | 0.15 | 默认违约比例 |
| DEFAULT_RANDOM_SEED | 42 | 默认随机种子 |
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
| `backend/` | `app.py`（Flask REST API，含 trace）+ `config.py`（环境配置） |
| `frontend/` | `index.html` + `app.js` + `core.css` + `wiki.html`（页面、交互与业务说明） |
| `start.sh` / `start.ps1` | Linux/macOS 与 Windows 一键启动脚本 |
| `requirements.txt` | Web 演示依赖 |
| `.env.example` | 环境变量样例（端口、模拟数据默认值、大模型配置） |

## 配置与安全

- 端口、缓存与模拟数据默认值通过 `.env` 覆盖（复制 `.env.example`）
- 大模型配置（`MAAS_*` / `LLM_*`）仅放在 `.env`，禁止提交 API Key；未配置时自动回退规则建议
- 全部数据为随机模拟生成，演示语料须脱敏，模型输出不构成信贷决策依据

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 无引用 |
