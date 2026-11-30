# 银行 FTP 客户转移定价引擎

| 中文名称 | 银行 FTP 客户转移定价引擎                  |
| ---- | ------------------------------ |
| 英文名称 | bank-ftp-transfer-pricing-agent |

纯 Python 计算引擎：模拟存贷业务数据 → 构建 FTP 收益率曲线 → FTP 定价 → 客户维度利差与 EVA 拆分 → 报表与图表，并提供全流程 CLI 脚本。

## 基本功能

- **模拟数据生成**：生成模拟客户、存款与贷款业务数据，样本量、随机种子等参数集中在 `ftp_engine/config.yaml`
- **FTP 收益率曲线**：期限曲线 + 流动性/风险点差，支持升息/降息场景扰动
- **FTP 定价**：期限匹配法与现金流拆分法两种定价方法
- **客户盈利分析**：客户 FTP 净损益、平均利差、EVA 拆分与高价值/亏损客户识别
- **报表与可视化**：Excel 报表、Markdown 分析报告、收益率曲线与盈利分布 PNG 图表
- **一键演示**：`run_pipeline.py` 串联全流程；大模型分析未配置时回退规则建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 银行内部资金转移定价（FTP）与客户盈利分析引擎，供 CLI 与 Web DryRun 复用 |
| 触发方式 | CLI 流水线（`python agent/run_pipeline.py`）/ DryRun Web（`../dryrun/`） |
| 输入 | 模拟数据规模参数（客户数、存贷款笔数、随机种子）、定价与场景参数 |
| 输出 | FTP 逐笔定价 CSV、客户盈利汇总、Excel/Markdown 报表与 PNG 图表（`output/`） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/run_pipeline.py`、`agent/ftp_engine/` | 数据生成、曲线构建、FTP 定价、客户盈利、场景、报表与可视化 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 引擎为目录内自实现 |
| 验收 | `../testcase/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── run_pipeline.py            # 全流程 CLI 演示脚本
└── ftp_engine/
    ├── config.yaml            # 引擎配置
    ├── data_generator.py      # 模拟银行存贷业务数据生成
    ├── curve_builder.py       # FTP 收益率曲线构建（期限、点差、场景扰动）
    ├── ftp_calc.py            # 核心 FTP 定价引擎（期限匹配法 / 现金流拆分法）
    ├── customer_profit.py     # 客户层转移定价、客户利差、EVA 拆分
    ├── scenario.py            # 升息 / 降息场景模拟
    ├── report_export.py       # Excel、Markdown 分析报告输出
    ├── visualizer.py          # 收益率曲线、盈利分布等图表
    └── llm_analysis.py        # 大模型智能分析（未配置回退规则建议）
```

## 快速开始

```bash
cd community/finance/scenario/bank-ftp-transfer-pricing
pip install -r requirements.txt

# 安装与启动
python agent/run_pipeline.py

# 验收
# 检查 output/ 下生成的 CSV / Excel / Markdown / PNG 产物
```

## 配置与安全

- 禁止提交 API Key；大模型相关变量仅通过 `.env.example` 说明变量名
- 全部数据由代码随机合成，仅用于教学演示，不可用于真实银行业务
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
