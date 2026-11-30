# 银行市场风险计量引擎

| 中文名称 | 银行市场风险计量引擎         |
| ---- | ------------------ |
| 英文名称 | bank-mktrisk-kit-agent |

纯 Python 计算引擎：模拟头寸与风险因子数据 → 敞口计量（净敞口 + IRRBB）→ VaR/sVaR 三方法 → 内部模型法与标准法资本 → 压力测试 → 回测与限额监测 → What-If 仿真 → 报表、图表与指标时序，并提供全流程 CLI 脚本。

## 基本功能

- **模拟数据生成**：生成模拟交易/银行账户头寸与风险因子时序（含压力窗口），按 `schemas.py` 的 pydantic 契约强校验
- **敞口与 IRRBB**：四类风险（利率/汇率/股票/商品）净敞口计量；银行账户重定价缺口（1M~>5Y 七桶）、NII 与 EVE 冲击
- **VaR / sVaR**：参数法（方差-协方差）、历史模拟、蒙特卡洛（99% 置信、10 日持有期），并自动选取压力窗口计算 sVaR
- **市场风险资本**：内部模型法 `3×max(VaR) + 3×max(sVaR)` 与标准法（利率/汇率/股票/商品分项）双轨
- **压力测试与回测**：历史压力情景 + 8 组假设情景，输出 ΔMV / ΔNII / ΔEVE；VaR 回测给出绿/黄/红区与附加资本乘数
- **限额监测与 What-If**：VaR/sVaR、敞口、止损限额三态告警；假设操作下的指标即时仿真
- **报表与归档**：CSV/JSON/Markdown/Excel 报表、PNG 图表、SQLite 指标时序
- **一键演示**：`run_pipeline.py` 串联十步全流程；大模型分析未配置时回退规则建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 银行市场风险计量、资本计量与限额监测引擎，供 CLI 与 Web DryRun 复用 |
| 触发方式 | CLI 流水线（`python agent/run_pipeline.py`）/ DryRun Web（`../dryrun/`） |
| 输入 | 模拟头寸规模与情景参数（监管/模型/情景/限额参数集中在 `mktrisk_engine/config.yaml`） |
| 输出 | VaR/sVaR、资本计量结果、压力测试与回测结论、限额告警、报表与图表（`output/`） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/run_pipeline.py`、`agent/mktrisk_engine/` | 数据生成、敞口/IRRBB、VaR、资本、压力测试、回测、限额、报表与可视化 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 引擎为目录内自实现 |
| 验收 | `../testcase/{ut,e2e}/` | UT / E2E（140 项） |

## 目录结构

```
agent/
├── README.md
├── run_pipeline.py            # 全流程 CLI 演示脚本
└── mktrisk_engine/
    ├── config.yaml            # 监管/模型/情景/限额参数（外置，禁止硬编码）
    ├── schemas.py             # pydantic 数据契约（交易/银行头寸）
    ├── params.py              # 参数加载 / 重定价桶 / 版本管理
    ├── data_generator.py      # 模拟数据生成（头寸 + 因子时序含压力窗口）
    ├── exposure.py            # 敞口计量（净敞口）+ IRRBB（缺口/NII/EVE）
    ├── var.py                 # VaR 三方法 + sVaR + 内部模型法资本
    ├── standard.py            # 标准法资本（利率抵消/汇率/股票/商品）
    ├── backtest.py            # VaR 回测（绿/黄/红区与资本乘数）
    ├── limits.py              # 限额监测与告警
    ├── stress.py              # 压力测试（历史 + 假设情景）
    ├── whatif.py              # What-If 仿真
    ├── call_inputs.py         # 可赎回/隐含期权类输入处理
    ├── storage.py             # SQLite 指标时序
    ├── report_export.py       # 报表导出（MD/Excel/CSV/JSON）
    ├── visualizer.py          # 可视化（VaR 分布/回测/缺口/压力）
    └── llm_analysis.py        # 大模型智能分析（未配置回退规则建议）
```

## 快速开始

```bash
cd community/finance/scenario/bank-mktrisk-kit
pip install -r requirements.txt

# 安装与启动
python agent/run_pipeline.py

# 验收
# 检查 output/ 下生成的 CSV / JSON / Markdown / Excel / PNG 与 SQLite 时序库
# 或执行 pytest ../testcase/ -v
```

## 配置与安全

- 监管/模型/情景/限额参数集中在 `mktrisk_engine/config.yaml`，参数版本与引擎版本随结果记录，不在代码中硬编码
- 禁止提交 API Key；大模型相关变量仅通过 `.env.example` 说明变量名
- 全部数据为模拟生成，内置系数仅作演示，不能用于银行生产合规与监管报送
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
