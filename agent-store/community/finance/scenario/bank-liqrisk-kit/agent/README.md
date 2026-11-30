# 银行流动性风险计量引擎

| 中文名称 | 银行流动性风险计量引擎        |
| ---- | ------------------ |
| 英文名称 | bank-liqrisk-kit-agent |

纯 Python 计算引擎：模拟流动性台账生成与校验 → 现金流分桶 → LCR/NSFR 等五大监管指标 → 压力测试 → What-If 仿真 → 报表、图表与指标时序，并提供全流程 CLI 脚本。

## 基本功能

- **模拟数据与契约校验**：生成模拟流动性台账，按 `schemas.py` 的 pydantic 契约做运行时强校验
- **现金流分桶**：六档时间桶 + 活期存款沉淀率行为模型，支持多币种与本外币合并
- **监管指标计算**：LCR、NSFR、流动性比例、流动性匹配率、优质流动性资产充足率，附阈值告警
- **压力测试与 What-If**：9 组压力情景（含生存周期）与五类假设操作的指标即时仿真
- **输出与归档**：CSV/JSON/Markdown/Excel 报表、matplotlib 图表、SQLite 指标时序
- **一键演示**：`run_pipeline.py` 串联八步全流程；大模型分析未配置时回退规则建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 银行流动性风险计量与压力测试引擎，供 CLI 与 Web DryRun 复用 |
| 触发方式 | CLI 流水线（`python agent/run_pipeline.py`）/ DryRun Web（`../dryrun/`） |
| 输入 | 模拟台账规模与情景参数（`liqrisk_engine/config.yaml` 中的监管折算系数与默认参数） |
| 输出 | 五大指标与告警、压力测试 / What-If 结果、报表与图表（`output/`） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/run_pipeline.py`、`agent/liqrisk_engine/` | 数据生成、现金流分桶、监管指标、压力测试、What-If、报表与可视化 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 引擎为目录内自实现 |
| 验收 | `../testcase/{ut,e2e}/` | UT / E2E（106 项） |

## 目录结构

```
agent/
├── README.md
├── run_pipeline.py            # 全流程 CLI 演示脚本
└── liqrisk_engine/
    ├── config.yaml            # 监管折算系数（外置配置，含参数版本）
    ├── schemas.py             # pydantic 数据契约
    ├── params.py              # 参数加载 / 时间桶 / 版本管理
    ├── data_generator.py      # 模拟数据生成 + 数据校验
    ├── ledger_input.py        # 台账输入适配
    ├── cashflow.py            # 现金流分桶计算器（行为模型）
    ├── lcr.py                 # LCR 流动性覆盖率
    ├── nsfr.py                # NSFR 净稳定资金比例
    ├── ratios.py              # 辅助监管指标 + 全指标汇总与告警
    ├── stress.py              # 压力测试引擎（9 情景 + 生存周期）
    ├── whatif.py              # What-If 仿真
    ├── storage.py             # SQLite 指标时序
    ├── report_export.py       # 报表导出（MD/Excel/CSV/JSON）
    ├── visualizer.py          # 可视化（缺口堆叠/指标/压力/生存曲线）
    └── llm_analysis.py        # 大模型智能分析（未配置回退规则建议）
```

## 快速开始

```bash
cd community/finance/scenario/bank-liqrisk-kit
pip install -r requirements.txt

# 安装与启动
python agent/run_pipeline.py

# 验收
# 检查 output/ 下生成的 CSV / JSON / Markdown / Excel / PNG 与 SQLite 时序库
# 或执行 pytest ../testcase/ -v
```

## 配置与安全

- 监管折算系数与默认参数集中在 `liqrisk_engine/config.yaml`，不在代码中硬编码
- 禁止提交 API Key；大模型相关变量仅通过 `.env.example` 说明变量名
- 全部数据为模拟生成，系数为教学示意值，不可用于银行生产合规与监管报送
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
