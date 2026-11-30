# bank-mktrisk-kit · 市场风险计量开源课题


| 中文名称 | 市场风险计量开源课题       |
| ---- | ---------------- |
| 英文名称 | bank-mktrisk-kit |

基于 Python 的银行市场风险计量学习/研究工具库，对标金融监管总局商业银行市场风险资本计量相关规则框架，实现市场风险计量的完整演示流程：**模拟数据生成 → 敞口计量（净敞口 + IRRBB）→ VaR/sVaR（参数法/历史模拟/蒙特卡洛）→ 内部模型法资本 → 标准法资本 → 压力测试 → VaR 回测 → 限额监测 → What-If 仿真 → 报表可视化 + 指标时序存储**。

> ## ⚠️ 合规声明（使用前必读）
>
> 1. 本项目仅为**算法原型演示**，不等于银行生产系统，**不能直接用于监管报送**；
> 2. 监管系数、规则以国家金融监督管理总局正式文件为准，代码内置参数（`config.yaml`）**仅作演示**，监管更新需人工同步；
> 3. VaR 模型存在**模型风险**，蒙特卡洛、历史模拟均依赖模拟历史数据；真实机构需基于自身头寸与真实市场数据校准；
> 4. **全部运行依赖模拟数据集，不接入真实敏感业务数据**。

---

## 基本功能

- **模拟数据生成**：生成模拟交易/银行账户头寸与风险因子时序（含压力窗口），按 pydantic 数据契约强校验
- **敞口与 IRRBB 计量**：四类风险（利率/汇率/股票/商品）净敞口；银行账户重定价缺口、NII 与 EVE 冲击
- **VaR / sVaR 三方法**：参数法、历史模拟、蒙特卡洛（99% 置信、10 日持有期），并自动选取压力窗口计算 sVaR
- **市场风险资本双轨**：内部模型法 `3×max(VaR) + 3×max(sVaR)` 与标准法（利率/汇率/股票/商品分项）
- **压力测试与回测**：历史压力情景 + 8 组假设情景，输出 ΔMV / ΔNII / ΔEVE；回测给出监管三色区与附加资本乘数
- **限额监测与 What-If**：VaR/sVaR、敞口、止损限额三态告警；业务动作前后的指标增量仿真
- **输出与可视化**：CSV/JSON/Markdown/Excel 报表、PNG 图表与 SQLite 指标时序；大模型分析未配置时回退规则建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 银行市场风险管理与资本计量人员、资金/交易条线风控、金融工程教学研究者 |
| 典型触发 | 需计量交易账户 VaR 与市场风险资本、评估利率冲击对 NII/EVE 的影响、开展压力测试与限额管控 |
| 金融子域 | 市场风险管理 / 资本计量 / 银行账户利率风险（IRRBB） |
| 输入 | 模拟交易与银行账户头寸、风险因子时序（含压力窗口）与情景参数 |
| 输出 | VaR/sVaR、内部模型法与标准法资本、压力测试与回测结论、限额告警、报表与图表 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 市场风险计量引擎 `mktrisk_engine/` + 全流程 CLI，须有 `agent/README.md` |
| `dryrun/` | 有内容 | FastAPI 后端 + Streamlit 看板 + 业务 Wiki 可运行样板，须有 `dryrun/README.md` |
| `notebooks/` | 有内容 | Jupyter 全流程演示 |
| `doc/` | 有内容 | 业务介绍 / 算法规格 / 样例结果 |
| `testcase/` | 有内容 | 单元测试 + 端到端测试（140 项） |
| `skills/` | 空 | 未封装 skill |
| `mcp/` | 空 | 未对接 MCP 协议 |
| `tools/` | 空 | 核心逻辑集成在 `agent/mktrisk_engine/` 中 |
| `dataset/` | 空 | 输入为运行时生成的模拟数据 |
| `model/` | 空 | 无模型训练/微调产物 |

## workshop 引用

- skill: 无
- mcp: 无
- tool: 无

本场景的计量引擎、模拟数据生成与报表输出均为目录内自实现（`agent/mktrisk_engine/`），未引用 `workshop/` 下的 skill / mcp / tool 资产。

## 如何运行

- 命令行全流程：`python agent/run_pipeline.py`，详见 [快速开始](#快速开始)
- Web 演示（FastAPI 后端 + Streamlit 看板）：见 [dryrun/README.md](dryrun/README.md)
- 引擎模块与参数说明：见 [agent/README.md](agent/README.md)

## 特性

- **覆盖四大风险类别**：利率风险、汇率风险、股票风险、商品风险；**交易账户与银行账户严格隔离**（银行账户走 NII/EVE，不计入交易 VaR 资本）。
- **VaR 三方法 + sVaR**：参数法（方差-协方差，√10 平方根缩放）、历史模拟（10 日直接用滚动累计损益）、蒙特卡洛（多元正态向量化采样）；置信水平 99%、持有期 10 天（监管标准）。
- **sVaR 压力风险价值**：自动选取对组合损失最大的历史压力窗口，在压力样本上运行历史模拟。
- **市场风险资本双轨**：内部模型法 `3×max(VaR均值,当日) + 3×max(sVaR均值,当日)`；标准法利率/汇率/股票/商品分项汇总。
- **银行账户利率风险 IRRBB**：重定价缺口（1M~>5Y 七桶）、NII 短期收益冲击、EVE 长期经济价值冲击。
- **压力测试**：历史压力情景（注入的压力窗口）+ 8 组假设情景（曲线平移/陡峭/扁平化、汇率贬值、股指/商品暴跌、混合），输出 ΔMV / ΔNII / ΔEVE / 资本增幅 / 击穿限额。
- **VaR 回测**：对比实际损益与预测 VaR，统计突破次数，输出监管**绿区/黄区/红区**与附加资本乘数。
- **限额监测**：VaR/sVaR 限额、四类风险敞口限额、止损限额，三态（正常/预警/超限）告警。
- **衍生品 delta 映射**：利率衍生品以名义本金转换 + delta 映射底层风险因子，不直接使用名义本金。
- **参数外置不硬编码**：全部监管/模型/情景/限额参数位于 `config.yaml`，参数版本 + 引擎版本随结果记录，可复现可审计。
- **Web 演示**：FastAPI 后端 + Streamlit 看板 + 业务逻辑 Wiki。
- **工程规范**：140 项单元/端到端测试（标准法/VaR/回测/限额逐项手工断言）、模拟样例数据集、公式映射文档、示例 notebook。

## 快速开始

### 1. 安装依赖

```bash
pip install -r requirements.txt
```

### 2. 命令行全流程

```bash
python agent/run_pipeline.py
```

执行 10 个步骤，在 `output/` 产出 CSV / JSON / Markdown / Excel / PNG / SQLite 时序库。

### 3. Web 演示（FastAPI + Streamlit）

```bash
cd dryrun
pip install -r requirements.txt
# 一键启动（Windows）：
./start.ps1
# 或手动：
python backend/app.py                 # FastAPI 后端  →  http://127.0.0.1:5305/docs
python -m streamlit run frontend/dashboard.py --server.port 8502   # Streamlit 看板
```

### 4. 测试

```bash
pytest testcase/ -v
```

## 目录结构

```
bank-mktrisk-kit/
├── agent/
│   ├── mktrisk_engine/            # 核心引擎
│   │   ├── config.yaml            # 监管/模型/情景/限额参数（外置，禁止硬编码）
│   │   ├── schemas.py             # pydantic 数据契约（交易/银行头寸）
│   │   ├── params.py              # 参数加载 / 重定价桶 / 版本管理
│   │   ├── data_generator.py      # 模拟数据生成（头寸 + 因子时序含压力窗口）
│   │   ├── exposure.py            # 敞口计量（净敞口）+ IRRBB（缺口/NII/EVE）
│   │   ├── var.py                 # VaR 三方法 + sVaR + 内部模型法资本
│   │   ├── standard.py            # 标准法资本（利率抵消/汇率/股票/商品）
│   │   ├── stress.py              # 压力测试（历史 + 假设情景）
│   │   ├── backtest.py            # VaR 回测（监管三色区）
│   │   ├── limits.py              # 限额监测（三态告警）
│   │   ├── whatif.py              # What-If 仿真
│   │   ├── storage.py             # SQLite 指标时序
│   │   ├── report_export.py       # 报表导出（MD/Excel/CSV/JSON）
│   │   ├── visualizer.py          # 可视化（损益/VaR时序/曲线/缺口/压力）
│   │   └── llm_analysis.py        # 大模型智能分析（未配置回退规则建议）
│   └── run_pipeline.py            # CLI 全流程（10 步）
├── dryrun/                        # Web 演示（FastAPI 后端 + Streamlit 看板 + Wiki）
├── testcase/{ut,e2e}/             # 单元 + 端到端测试（140 项）
├── doc/                           # 业务介绍 / 算法规格 / 样例结果
├── notebooks/mktrisk_demo.ipynb   # Jupyter 演示
└── pyproject.toml / requirements.txt / tox.ini / .gitignore / LICENSE
```

## 计量公式（教学简化口径）

| 指标 | 公式 |
|------|------|
| 参数法 VaR | `VaR₁₀ = VaR₁ × √10`，`VaR₁ = z₉₉ · √(wᵀΣw)`（平方根缩放仅限参数法） |
| 历史模拟 VaR | 10 日：直接用 10 日滚动累计损益分位数（不做平方根缩放） |
| sVaR | 自动选压力窗口 → 压力样本历史模拟 × √10 |
| 内部模型法资本 | `m × max(VaR均值, VaR当日) + m × max(sVaR均值, sVaR当日)`，m=3 |
| 标准法利率 | 三区域期限加权 + 区域内垂直抵消(10%) + 区域间水平抵消(相邻40%/跨区70%) |
| 标准法汇率 | 轧差后总净敞口 × 8% |
| 标准法股票 | 特定 4% × 总额 + 一般 8% × 净额 |
| 标准法商品 | 15% × 总额 + 3% × 净额 |

> 系数为**教学示意值**（`config.yaml`），非监管阈值，详见 [doc/algorithm_spec.md](doc/algorithm_spec.md)。

## 关键业务难点（已实现并有测试覆盖）

1. 交易账户与银行账户严格隔离：银行账户计量 NII/EVE，不计入交易 VaR 资本；
2. 衍生品 delta 映射底层风险因子，不直接用名义本金；
3. VaR 1d→10d：平方根缩放仅用于参数法，历史模拟直接用 10 日滚动累计损益；
4. sVaR 自动选取对组合显著损失的历史压力期；
5. VaR 回测区分理论损益/实际损益，输出监管三色区；
6. IRRBB：重定价缺口 + NII 短期冲击 + EVE 长期冲击。

## 版本规划

| 版本 | 内容 | 状态 |
|------|------|------|
| V0.1 | 模拟数据集、敞口计量、重定价缺口 | ✅ |
| V0.2 | VaR/sVaR 三方法、标准法资本、单元测试、CSV 报表 | ✅ |
| V0.3 | 压力测试、回测三色区、限额监测、What-If 仿真 | ✅ |
| V0.4 | Web 可视化（FastAPI + Streamlit + Wiki） | ✅ |
| V0.5 | 公式映射文档、示例 notebook、合规声明 | ✅ |

## 文档

- [业务介绍](doc/business_intro.md)
- [算法规格（公式 ↔ 代码映射）](doc/algorithm_spec.md)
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
