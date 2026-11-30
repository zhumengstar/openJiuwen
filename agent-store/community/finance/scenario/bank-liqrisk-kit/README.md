# bank-liqrisk-kit · 流动性风险计量开源课题


| 中文名称 | 流动性风险计量开源课题      |
| ---- | ---------------- |
| 英文名称 | bank-liqrisk-kit |

基于 Python 的银行流动性风险计量学习/研究工具库，对标《商业银行流动性风险管理办法》框架，实现国内监管口径下流动性风险计量的完整演示流程：**模拟数据生成 → 数据校验 → 现金流分桶（行为模型）→ 监管指标（LCR / NSFR / 辅助指标）→ 压力测试 → What-If 仿真 → 报表可视化 + 指标时序存储**。

> ## ⚠️ 合规声明（使用前必读）
>
> 1. **全部使用模拟数据集，不接入真实生产敏感数据**；
> 2. **不可直接用于银行生产合规与监管报送**（不满足生产级内控、审计、数据质量校验）；
> 3. **代码内置监管折算系数仅做演示**，正式计量请以国家金融监督管理总局正式文件为准，规则更新需人工同步；
> 4. **行为模型（活期存款沉淀等）为假设模拟**，真实银行需基于自身历史数据校准；
> 5. 面向学习、研究、算法复现与原型验证。

---

## 基本功能

- **模拟数据生成与校验**：生成模拟流动性台账（资产/负债/表外），运行时按 pydantic 数据契约强校验
- **现金流分桶**：六档时间桶（隔夜 / 1d-7d / 7d-30d / 30d-90d / 90d-1Y / >1Y），活期存款沉淀率行为模型，多币种（CNY/USD/EUR/HKD）与本外币合并口径
- **监管指标计量**：流动性覆盖率 LCR、净稳定资金比例 NSFR、流动性比例、流动性匹配率、优质流动性资产充足率，低于阈值自动告警
- **压力测试**：机构特有 / 市场系统性 / 混合三类情景 × 轻/中/重三档（9 组），输出压力后 LCR、LCR 变化与生存周期
- **What-If 仿真**：新增债券投资、存款流失、同业到期、新增贷款、债券质押等假设下的五大指标即时变动
- **输出与可视化**：CSV/JSON/Markdown/Excel 报表、matplotlib 图表、SQLite 指标时序，Web 演示提供指标卡片与缺口图表

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 银行司库/资产负债管理人员、流动性风险管理与监管研究人员 |
| 典型触发 | 需评估监管流动性指标达标情况、开展流动性压力测试或流动性风险教学研究 |
| 金融子域 | 银行流动性风险管理 / 监管指标计量 |
| 输入 | 模拟流动性台账（资产负债明细、币种、期限、抵质押状态）与情景参数 |
| 输出 | LCR/NSFR 等五大指标、告警标记、压力测试与 What-If 结果、报表与图表 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 流动性风险计量引擎 `liqrisk_engine/` + 全流程 CLI，须有 `agent/README.md` |
| `dryrun/` | 有内容 | FastAPI 后端 + Streamlit 看板可运行样板，须有 `dryrun/README.md` |
| `skills/` | 空 | 未封装 skill |
| `mcp/` | 空 | 未对接 MCP 协议 |
| `tools/` | 空 | 核心逻辑集成在 `agent/liqrisk_engine/` 中 |
| `dataset/` | 空 | 输入为运行时生成的模拟数据 |
| `model/` | 空 | 无模型训练/微调产物 |
| `doc/` | 有内容 | 业务介绍 / 算法规格 / 样例结果 |
| `testcase/` | 有内容 | 单元测试 + 端到端测试（106 项） |

## workshop 引用

- skill: 无
- mcp: 无
- tool: 无

本场景的计量引擎、模拟数据生成与报表输出均为目录内自实现，未引用 `workshop/` 下的 skill / mcp / tool 资产。

## 如何运行

- 命令行全流程：`python agent/run_pipeline.py`，详见 [快速开始](#快速开始)
- Web 演示（FastAPI + Streamlit）：见 [dryrun/README.md](dryrun/README.md)
- 引擎模块与参数说明：见 [agent/README.md](agent/README.md)

## 特性

- **监管系数外置**：全部折算系数存放于 `agent/liqrisk_engine/config.yaml`（YAML），不与代码硬编码；参数版本 + 引擎版本随结果记录，可复现、可审计。
- **五大监管指标**：流动性覆盖率 LCR（HQLA 上限扣减瀑布 + 75% 流入封顶）、净稳定资金比例 NSFR（ASF/RSF 加权）、流动性比例、流动性匹配率、优质流动性资产充足率，低于阈值自动告警。
- **现金流分桶**：六档时间桶（隔夜 / 1d-7d / 7d-30d / 30d-90d / 90d-1Y / >1Y），活期存款沉淀率行为模型，多币种（CNY/USD/EUR/HKD）+ 本外币合并口径。
- **压力测试**：机构特有 / 市场系统性 / 混合三类情景 × 轻/中/重三档（9 组），输出压力后 LCR、LCR 变化、生存周期（现金流耗尽时间）。
- **What-If 仿真**：新增债券投资 / 存款流失 / 同业到期 / 新增贷款 / 债券质押，即时观测五大指标变动。
- **pydantic 数据契约**：台账输入运行时强校验（金额、枚举、币种）。
- **Web 演示**：FastAPI 后端 + Streamlit 看板（指标卡片 / 缺口图表 / 压力测试 / What-If / 告警 / 报表下载）。
- **输出服务**：结构化结果、告警标记、CSV/JSON/Markdown/Excel 报表、matplotlib 图表、SQLite 指标时序。
- **工程规范**：106 项单元 + 端到端测试（监管公式逐项手工断言）、模拟样例数据集、监管公式映射文档。

## 快速开始

### 1. 安装依赖

```bash
pip install -r requirements.txt
```

### 2. 命令行全流程

```bash
python agent/run_pipeline.py
```

执行 8 个步骤，在 `output/` 产出 CSV / JSON / Markdown / Excel / PNG / SQLite 时序库。

### 3. Web 演示（FastAPI + Streamlit）

```bash
cd dryrun
pip install -r requirements.txt
# 一键启动（Windows）：
./start.ps1
# 或手动：
python backend/app.py                 # FastAPI 后端  →  http://127.0.0.1:5304/docs
streamlit run frontend/dashboard.py   # Streamlit 看板 →  http://127.0.0.1:8501
```

### 4. 测试

```bash
pytest testcase/ -v
```

## 目录结构

```
bank-liqrisk-kit/
├── agent/
│   ├── liqrisk_engine/            # 核心引擎
│   │   ├── config.yaml            # 监管折算系数（外置配置，含参数版本）
│   │   ├── schemas.py             # pydantic 数据契约
│   │   ├── params.py              # 参数加载 / 时间桶 / 版本管理
│   │   ├── data_generator.py      # 模拟数据生成 + 数据校验
│   │   ├── cashflow.py            # 现金流分桶计算器（行为模型）
│   │   ├── lcr.py                 # LCR 流动性覆盖率
│   │   ├── nsfr.py                # NSFR 净稳定资金比例
│   │   ├── ratios.py              # 辅助监管指标 + 全指标汇总与告警
│   │   ├── stress.py              # 压力测试引擎（9 情景 + 生存周期）
│   │   ├── whatif.py              # What-If 仿真
│   │   ├── storage.py             # SQLite 指标时序
│   │   ├── report_export.py       # 报表导出（MD/Excel/CSV/JSON）
│   │   ├── visualizer.py          # 可视化（缺口堆叠/指标/压力/生存曲线）
│   │   └── llm_analysis.py        # 大模型智能分析（未配置回退规则建议）
│   └── run_pipeline.py            # CLI 全流程
├── dryrun/                        # Web 演示（FastAPI 后端 + Streamlit 看板）
├── testcase/{ut,e2e}/             # 单元 + 端到端测试（106 项）
├── doc/                           # 业务介绍 / 算法规格 / 样例结果
├── notebooks/liqrisk_demo.ipynb   # Jupyter 演示
└── pyproject.toml / requirements.txt / tox.ini / .gitignore / LICENSE
```

## 监管指标公式（教学简化口径）

| 指标 | 公式 | 阈值 |
|------|------|------|
| 流动性覆盖率 | `LCR = HQLA / NCOF`，`NCOF = 流出 − min(流入, 75%×流出)` | ≥ 100% |
| 净稳定资金比例 | `NSFR = ASF / RSF` | ≥ 100% |
| 流动性比例 | 流动性资产 / 流动性负债 | ≥ 25% |
| 流动性匹配率 | 加权资金来源 / 加权资金运用 | ≥ 100% |
| 优质流动性资产充足率 | HQLA / 短期现金流出 | ≥ 100% |

**HQLA 上限瀑布**：二级资产（2A+2B）≤ 40%、2B ≤ 15%（超出先扣 2B）；剔除已抵质押资产——LCR 最容易出错点，均有单元测试覆盖。

> 系数为**教学示意值**（`config.yaml`），非监管阈值，详见 [doc/algorithm_spec.md](doc/algorithm_spec.md)。

## 数据模型关键要点

1. **HQLA 处理**：剔除已质押/已抵押资产；严格执行二级资产额度上限扣减逻辑；
2. **不确定到期业务**：活期存款采用沉淀系数建模（零售 70% / 对公 55%），区分零售/对公，不全部算作隔夜流出；
3. **现金流入封顶**：压力情景现金流入不超过流出的 75%，强制约束；
4. **表内外全覆盖**：表外授信承诺/担保/未使用额度均产生现金流出；
5. **多币种**：分币种计算 + 本外币合并（折 CNY）。

## 版本规划

| 版本 | 内容 | 状态 |
|------|------|------|
| V0.1 | 模拟数据集、现金流分桶、基础流动性比例与缺口 | ✅ |
| V0.2 | 完整 LCR/NSFR、监管系数、单元测试、明细与 CSV 报表 | ✅ |
| V0.3 | 多情景压力测试、参数调参仿真、生存周期 | ✅ |
| V0.4 | Web 可视化（FastAPI + Streamlit：数据生成、指标、缺口图、告警） | ✅ |
| V0.5 | 监管规则对照文档、用户/开发者文档、示例 notebook | ✅ |

## 文档

- [业务介绍](doc/business_intro.md)
- [算法规格（监管公式 ↔ 代码映射）](doc/algorithm_spec.md)
- [样例结果](doc/sample_result.md)
- [Web 演示说明](dryrun/README.md)
- [测试说明](testcase/README.md)

## 代码检查（fcc）

金融仓规自检：

```bash
fcc scan --path . --mode changed --report .finance-code-check-report.md
```

## License

Apache License 2.0，详见 [LICENSE](LICENSE)。
