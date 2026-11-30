# 银行操作风险计量引擎

| 中文名称 | 银行操作风险计量引擎        |
| ---- | ----------------- |
| 英文名称 | bank-oprisk-kit-agent |

纯 Python 计算引擎：模拟数据生成 → 四大工具（LDC / RCSA / KRI / 情景分析）→ 监管资本（基本指标法 BIA + 新标准法 TSA）→ 实验扩展（非监管）→ 报表与可视化，并提供全流程 CLI 脚本。

## 基本功能

- **模拟数据生成**：生成损失事件、自评估、指标与财务数据，按 `schemas.py` 的 pydantic 契约强校验
- **四大风险工具**：损失数据收集（LDC）、风险与控制自评估（RCSA）、关键风险指标（KRI）、情景分析（蒙特卡洛）
- **监管资本计量**：基本指标法 `K = avg(GI⁺) × α`；新标准法 `ORC = BIC × ILM`，逐步产出 `BI = ILDC + SC + FC`、BIC 分档、`ILM = ln(e−1+(LC/BIC)^0.8)` 中间量
- **实验扩展（非监管）**：Logistic 回归评分、z-score / IQR 异常检测
- **输出与可视化**：CSV/Markdown/Excel 报表与 PNG 图表，逐步代入过程可追溯（trace）
- **一键演示**：`run_pipeline.py` 串联八步全流程；大模型分析未配置时回退规则建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 操作风险计量与监管资本计算引擎，供 CLI 与 Web DryRun 复用 |
| 触发方式 | CLI 流水线（`python agent/run_pipeline.py`）/ DryRun Web（`../dryrun/`） |
| 输入 | 模拟损失/自评估/KRI/财务数据规模与情景参数 |
| 输出 | LDC / RCSA / KRI / 情景分析结果、监管资本（BIA/TSA）、报表与图表（`output/`） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/run_pipeline.py`、`agent/oprisk_engine/` | 数据生成、四大工具、资本计量、实验扩展、报表与可视化 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 引擎为目录内自实现 |
| 验收 | `../testcase/{ut,e2e}/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── run_pipeline.py            # 全流程 CLI 演示脚本
└── oprisk_engine/
    ├── data_generator.py      # 模拟数据生成（损失/自评估/KRI/财务）
    ├── schemas.py             # pydantic 数据契约
    ├── ldc.py                 # 损失数据收集
    ├── rcsa.py                # 风险与控制自评估
    ├── kri.py                 # 关键风险指标
    ├── scenario_analysis.py   # 情景分析（蒙特卡洛）
    ├── capital.py             # 监管资本（BIA + 新标准法 TSA）
    ├── experimental.py        # 实验扩展（非监管：评分/异常检测）
    ├── report_export.py       # 报表导出（MD/Excel/CSV）
    ├── visualizer.py          # 可视化图表
    └── llm_analysis.py        # 大模型智能分析（未配置回退规则建议）
```

## 快速开始

```bash
cd community/finance/scenario/bank-oprisk-kit
pip install -r requirements.txt

# 安装与启动
python agent/run_pipeline.py

# 验收
# 检查 output/ 下生成的 CSV / Markdown / Excel / PNG 产物
# 或执行 pytest ../testcase/
```

## 配置与安全

- 禁止提交 API Key；大模型相关变量仅通过 `.env.example` 说明变量名
- 全部数据为模拟生成，仅做国内监管框架演示，不实现旧 AMA 高级计量法，不可用于银行生产合规
- 实验扩展中的 Logistic 回归/评分模型不能替代监管资本计量
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
