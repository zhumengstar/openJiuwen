# 市场风险计量 — 算法规格

> 本文档描述每一项监管公式与代码实现的**一一映射**。
> ⚠️ 全部系数为教学示意值（外置于 `agent/mktrisk_engine/config.yaml`，
> 参数版本 `meta.param_version`），非监管正式阈值；正式计量以国家金融
> 监督管理总局正式文件为准。

## 0. 参数与版本管理（配置与元数据层）

| 项目 | 实现 |
|------|------|
| 参数外置 | `mktrisk_engine/config.yaml`（YAML），代码不硬编码 |
| 参数版本 | `meta.param_version`，随全部结果与报表记录 |
| 引擎版本 | `params.ENGINE_VERSION` |
| 加载入口 | `params.load_params(path=None) -> ParamSet` |
| 重定价桶 | `params.repricing_bucket_of(days, params)`（1M/3M/6M/1Y/3Y/5Y/>5Y） |

## 1. 数据契约与预处理（数据接入层）

`schemas.py` 使用 pydantic 运行时校验：

| 契约 | 关键字段约束 |
|------|-------------|
| `TradingPosition` | `account_type=交易`；`market_value>0`；`factor` 映射风险因子；`direction ∈ {1,-1}`；`delta ≥ 0` |
| `BankingPosition` | `account_type=银行`；`repricing_days ≥ 0`；固定/浮动利率；资产/负债方向 |
| `MarketDataRecord` | 汇率 |

预处理（`data_generator` + `validate_data`）：
- 币种统一折算（汇率来自 `fx_rates`）；
- 多头/空头轧差（`方向 × delta`）；
- 头寸 → 风险因子映射（债券按剩余期限映射 RATE_3M/1Y/5Y）；
- 时间序列对齐（bdate_range 交易日）；校验头寸映射因子均存在。

## 2. 敞口计量（`exposure.py`）

### 2.1 交易账户净敞口

```
净敞口(风险类别/因子) = Σ 市值(折CNY) × direction × delta
```

衍生品以 `delta` 映射底层因子（名义本金不直接参与）。`compute_exposures()`
输出按风险类别（利率/汇率/股票/商品）与按因子两级净敞口，及多空轧差表。

### 2.2 IRRBB（银行账户，`compute_irrbb`）

```
桶缺口 = 桶内资产 − 桶内负债（按 repricing_days 落入 1M~>5Y 桶）
NII 变动 = Σ 桶缺口 × nii_shock（100bp）
EVE 变动 = Σ 桶缺口 × eve_weights[桶] × eve_shock（200bp）
```

`eve_weights` 随期限递增（`config.yaml: irrbb.eve_weights`，教学示意折现敏感度）。

## 3. VaR / sVaR（`var.py`）

公共前提：置信水平 99%（`var.confidence`）、持有期 10 天（`var.holding_days`）；
组合权重 `w = Σ 市值×direction×delta`（按因子）；线性损益
`P&L_t = Σ w_i · r_{i,t}`。

| 方法 | 实现 | 10 天口径 |
|------|------|----------|
| 参数法 `var_parametric` | `σ = √(wᵀΣw)`（Σ=近 250 日因子协方差），`VaR₁ = z₀.₉₉·σ` | `VaR₁ × √10`（平方根缩放**仅适用于参数法**） |
| 历史模拟 `var_historical` | 日损益 1% 分位取负；10 日取 10 日滚动累计损益 1% 分位 | 直接用 10 日滚动累计损益（不缩放） |
| 蒙特卡洛 `var_montecarlo` | 多元正态采样 N=20000 → 情景损益 → 1% 分位 | `VaR₁ × √10`（基于日收益） |

### 3.1 sVaR

`select_stress_window`：对日损益做 60 日滚动累计，取**累计损失最大**窗口
（`np.nanargmin`）；sVaR = 窗口内损益 1% 分位 × √10。

### 3.2 内部模型法资本（教学简化）

```
VaR均值 = 近 60 个交易日 10d-VaR 序列均值（avg_window）
资本   = m × max(VaR均值, VaR当日) + m × max(sVaR均值, sVaR当日)，m = 3
```

`var_series`（10d-VaR 时序）与 `pnl`（日损益时序）同时供回测与可视化。

## 4. 标准法资本（`standard.py`）

| 风险 | 公式（config 系数） |
|------|---------------------|
| 利率 | 三区域（按因子分区域）：`资本_z = |净残差|×w_z + 匹配×w_z×垂直(10%)`；水平抵消减项 = `40%×min(邻区)` + `70%×min(区1,区3)`（分散化收益）；`w = [0.70%, 1.25%, 1.75%]` |
| 汇率 | 分币种净敞口轧差（USD/EUR 分别求和取绝对）→ `总净敞口 × 8%` |
| 股票 | `特定 4% × Σ|头寸| + 一般 8% × |净头寸|` |
| 商品 | `15% × Σ|头寸| + 3% × |净头寸|` |

`compute_standard_capital` 输出分项与合计，`detail` 表含各风险注释与中间量。

## 5. 压力测试（`stress.py`）

两类情景输出 ΔMV / ΔNII / ΔEVE / 资本增幅 / 击穿限额：

- **历史情景**：遍历 `factor_simulation.stress_windows`（注入的压力窗口），
  ΔMV = 窗口内组合累计损益；ΔNII/ΔEVE 由窗口内利率因子累计变动（bp）驱动。
- **假设情景**：8 组参数（`stress_scenarios`）：利率平行上移/下移 200bp、
  曲线陡峭/扁平（长短端分 bp）、汇率贬值 20%、股指暴跌 30%、商品暴跌 40%、
  重度混合。
  - ΔMV = 利率久期冲击（`−Σ 带符号市值×久期×Δy`，5Y 因子用长端冲击）
    + 汇率/股票/商品净敞口 × 对应冲击；
  - ΔNII/ΔEVE 由平均 bp 冲击作用于缺口；
  - 资本增幅 = `m × max(压力VaR − VaR当日, 0)`；
  - 击穿：`|ΔMV| > VaR 限额`。

## 6. VaR 回测（`backtest.py`）

```
1d-VaR 预测_t = 过去 250 日损益 1% 分位（shift(1) 用前一日信息）
异常_t = P&L_t < −VaR_t
突破次数 N = Σ 异常
```

| N | 分区 | 附加乘数（示意） |
|---|------|------------------|
| 0~4 | 绿区 | +0.00 |
| 5 | 黄区 | +0.40 |
| 6~9 | 黄区 | +0.50~+0.85 |
| ≥10 | 红区 | 模型不被接受 |

回测使用**理论损益**（线性重定价）；真实机构应区分理论损益/实际损益分别统计。

## 7. 限额监测（`limits.py`）

| 限额 | 阈值 |
|------|------|
| VaR | 2 亿 |
| sVaR | 4 亿 |
| 利率/汇率/股票/商品净敞口 | 30/15/12/8 亿 |
| 日损益止损 | 1.5 亿 |

状态三态：值 > 阈值 = 超限；> 90% 阈值 = 预警；否则正常（`limits.monitor_limits`）。

## 8. What-If 仿真（`whatif.py`）

| 动作 | 规则 |
|------|------|
| `add_position` | +头寸（风险类别/金额/方向/因子/delta/久期），默认因子按类别 |
| `reduce_position` | 按 `position_id` 或 `risk_category` 等比例调减（金额 ≥ 存量则清空） |

动作应用于**副本**，重算敞口 + VaR + 限额，输出 before/after/delta。

## 9. 输出与存储

| 输出 | 实现 |
|------|------|
| 结构化章节 | `report_export.build_report_sections()`（9 章） |
| Markdown/Excel | `export_markdown_report()` / `export_excel()`（多 sheet） |
| CSV/JSON | `export_results_csv()` / `export_metrics_json()`（含参数与引擎版本） |
| 图表 | `visualizer.generate_all_charts()`：损益分布 / VaR 时序 / 收益率曲线 / 缺口柱状 / 压力 ΔMV |
| 指标时序 | `storage.save_metrics()`：SQLite `metric_history`（时间/指标/值/阈值/超限/版本） |
| 智能分析 | `llm_analysis.generate_analysis_suggestions()`：未配置自动回退规则建议 |

## 10. 单元测试对照（`testcase/ut/`）

- `test_var.py`：3 日×2 因子手算协方差矩阵与 √10 缩放、历史模拟分位数、sVaR 选窗、资本公式；
- `test_standard.py`：利率三区域垂直/水平抵消手算、汇率轧差 × 8%、股票/商品公式；
- `test_backtest.py`：确定性亏损序列控制突破次数，三色区边界 4/5/9/10 与附加乘数；
- `test_exposure.py`：净敞口逐笔手算、IRRBB 缺口/NII/EVE 手算；
- `test_limits.py`：三态判定边界（90%/100%）。

运行：`pytest testcase/ -v`（共 140 项）。
