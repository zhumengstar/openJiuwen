# 流动性风险计量 — 算法规格

> 本文档描述每一项监管公式与代码实现的**一一映射**。
> ⚠️ 全部系数为教学示意值（外置于 `agent/liqrisk_engine/config.yaml`，
> 参数版本 `meta.param_version`），非监管正式阈值；正式计量以国家金融
> 监督管理总局正式文件为准。

## 0. 参数与版本管理（配置与元数据层）

| 项目 | 实现 |
|------|------|
| 监管系数外置 | `liqrisk_engine/config.yaml`（YAML），代码不硬编码系数 |
| 参数版本 | `meta.param_version`，每次调整递增；写入全部计算结果与报表 |
| 引擎版本 | `params.ENGINE_VERSION`，与参数版本一并记录（可复现、可审计） |
| 加载入口 | `params.load_params(path=None) -> ParamSet` |

时间桶定义（`config.yaml: buckets`）：

| 桶 | 上限（天） |
|----|-----------|
| 隔夜 | 1 |
| 1d-7d | 7 |
| 7d-30d | 30 |
| 30d-90d | 90 |
| 90d-1Y | 365 |
| >1Y | 无上限（无确定到期行为模型沉淀部分也计入此桶） |

分桶函数：`params.bucket_of(remaining_days, params)`，`remaining_days=-1`
表示无确定到期。

## 1. 数据契约与校验（数据接入层）

`schemas.py` 使用 pydantic 运行时校验：

| 契约 | 关键字段约束 |
|------|-------------|
| `AssetRecord` | `book_amount > 0`；`hqla_level ∈ {非HQLA,一级,2A,2B}`；币种 ∈ {CNY,USD,EUR,HKD} |
| `LiabilityRecord` | `balance > 0`；`product_type ∈ {零售/对公存款,同业负债,发行债券,权益}` |
| `OffBalanceRecord` | `amount > 0`；`ob_type ∈ {贷款承诺,担保,未使用授信}` |
| `MarketDataRecord` | 汇率与债券流动性折扣 |

`data_generator.validate_data()` 逐行契约校验 + 资产负债折 CNY 平衡校验
（容差 0.5%）。

## 2. 现金流分桶（`cashflow.py`）

**映射规则**

| 业务 | 规则 |
|------|------|
| 现金 | 隔夜桶流入 |
| 央行存款 | >1Y 桶（法定准备黏性假设） |
| 有到期资产 | 按 `remaining_days` 分桶为流入 |
| 无到期贷款 | `loan_no_maturity_turnover`（50%）→ 隔夜，其余 → >1Y |
| 活期存款 | 沉淀率 `core_deposit_rate`（零售 70%/对公 55%）→ >1Y，其余 → 隔夜 |
| 有到期负债 | 按 `remaining_days` 分桶为流出（权益无流出） |
| 表外项目 | 名义金额 × `revolving_drawdown_rate`（10%）计入到期桶（无到期 → 1d-7d） |

输出 `CashflowResult`：分币种（折 CNY）缺口表 × {本币/外币/合并}，每桶
`inflow / outflow / gap / cumulative_gap`，另输出资产/负债到期分布明细
（供堆叠图）。

## 3. LCR 流动性覆盖率（`lcr.py`）

```
LCR = HQLA / NCOF ，阈值 100%（config.yaml: thresholds.lcr）
```

### 3.1 分子 HQLA（`compute_hqla`）

1. 剔除 `is_pledged=True` 资产（`hqla.exclude_pledged`）；
2. 扣减：`一级 ×(1−0%) + 2A ×(1−15%) + 2B ×(1−50%)`；
3. **上限瀑布（教学简化）**：
   - 二级上限：`L2 ≤ level2_cap/(1−level2_cap) × L1 = 40/60 × L1`，超出**先扣 2B**；
   - 2B 上限：`L2B ≤ level2b_cap/(1−level2b_cap) × (L1 + L2A计入)` = 15/85 × (…)。

### 3.2 分母 NCOF

现金流出（`lcr.outflow_rates`，对 30 天内到期或可随时支取余额）：

| 类别 | 折算率 | 基数口径 |
|------|--------|----------|
| 零售存款-稳定 | 5% | 活期全额 + 30 天内到期定期 |
| 零售存款-其他 | 10% | 同上 |
| 对公存款-运营性 | 25% | 运营性存款全额 |
| 对公存款-其他 | 40% | 活期 + 30 天内到期 |
| 同业负债 | 100% | 30 天内到期 |
| 发行债券 | 100% | 30 天内到期 |
| 表外-贷款承诺 | 10% | 名义金额 |
| 表外-担保 | 5% | 名义金额 |
| 表外-未使用授信 | 5% | 名义金额 |

现金流入（`lcr.inflow_rates`，30 天内到期）：

| 类别 | 折算率 |
|------|--------|
| 贷款 | 50% |
| 同业资产 | 100% |
| 非 HQLA 债券 | 100%（HQLA 债券已计入分子，不重复计入流入） |

**流入封顶（强制约束）**：`计入流入 = min(流入, 0.75 × 流出)`；
`NCOF = 流出 − 计入流入`；`NCOF ≤ 0` 时 LCR 记为 ∞（报表显示 "—"）。

## 4. NSFR 净稳定资金比例（`nsfr.py`）

```
NSFR = ASF / RSF ，阈值 100%
```

### 4.1 ASF（`nsfr.asf_rates`，负债+权益）

| 类别判定 | 系数 |
|----------|------|
| 权益 | 100% |
| 剩余期限 ≥ 1 年负债 | 100% |
| 批发融资（同业/发债，<1 年） | 0% |
| 零售稳定存款 | 95% |
| 零售其他存款 | 90% |
| 对公运营性存款 | 50% |
| 对公其他存款 | 0% |

### 4.2 RSF（`nsfr.rsf_rates`，资产+表外）

| 类别判定 | 系数 |
|----------|------|
| 现金 / 央行存款 / HQLA 一级 | 0% |
| HQLA 2A | 15% |
| HQLA 2B | 50% |
| 贷款 <6 个月 | 50% |
| 贷款 6 个月~1 年 / >1 年 / 无到期 | 85% |
| 同业资产 <1 年 / ≥1 年 | 15% / 100% |
| 非 HQLA 债券 <1 年 / ≥1 年 | 50% / 100% |
| 其他资产 | 100% |
| 表外敞口（名义合计） | 5% |

教学简化：资产抵质押状态在 NSFR 中不做差异化处理。

## 5. 辅助监管指标（`ratios.py`）

| 指标 | 公式 | 阈值 | 实现口径（教学简化） |
|------|------|------|----------------------|
| 流动性比例 | 流动性资产/流动性负债 | 25% | 资产：现金+央行存款+剩余期限≤1 年；负债：活期+剩余期限≤1 年（除权益） |
| 流动性匹配率 | 加权资金来源/加权资金运用 | 100% | 三档期限加权（≤3m/3m~1y/>1y），权益 100%，现金权重 0（系数见 `liquidity_match_ratio`） |
| 优质流动性资产充足率 | HQLA/短期现金流出 | 100% | 分母教学简化取 30 天现金流出合计（即 LCR 流出明细合计） |

`compute_all_metrics()` 汇总 5 大指标并生成告警表
（`check_alerts`：值 < 阈值 → 告警行）。

## 6. 压力测试（`stress.py`）

9 组情景 = 轻/中/重 × {机构特有, 市场系统性, 混合}，参数
（`config.yaml: stress_scenarios`）：

| 参数 | 含义 |
|------|------|
| `retail_outflow_rate` | 零售存款额外流失率 |
| `corporate_outflow_rate` | 对公存款额外流失率 |
| `wholesale_cutoff_rate` | 同业负债断裂比例 |
| `drawdown_rate` | 表外承诺额外支取率 |
| `hqla_discount` | HQLA 市场折价率 |
| `inflow_reduction` | 现金流入减少比例 |

叠加公式：

```
压力后 HQLA   = 基期 HQLA × (1 − hqla_discount)
额外流出     = 零售余额×r₁ + 对公余额×r₂ + 同业负债×r₃ + 表外名义×r₄
压力后流出   = 基期流出 + 额外流出
压力后流入   = 基期流入 × (1 − inflow_reduction)
压力后 NCOF  = 流出 − min(流入, 75%×流出)
压力后 LCR   = 压力后 HQLA / 压力后 NCOF
```

**生存周期**：初始缓冲 = 压力后 HQLA − 现金（避免与现金流中现金流入重复
计算）；额外流出集中于隔夜桶兑现（保守）；30 天内各桶流入按
`inflow_reduction` 衰减；逐桶累计 `缓冲 + Σ(流入−流出)`，首次 < 0 的桶
上限天数即生存周期；全部桶未转负记为「全桶存活」。

## 7. What-If 仿真（`whatif.py`）

| 动作 | 落账规则（教学简化资金平衡） |
|------|------------------------------|
| `add_bond` | +债券（指定 HQLA 分级/期限）；现金出资，不足部分新增同期限同业负债 |
| `deposit_outflow` | −指定类型存款（从大额行起消耗）；等额 −现金 |
| `interbank_asset_maturity` | −同业资产（短期限优先）；+等额现金 |
| `new_loan` | +贷款；现金出资，不足部分新增同业负债 |
| `pledge_bond` | HQLA 债券标记已质押（HQLA 减少） |

动作应用于台账**副本**（原台账不变），重算 `compute_all_metrics` 后输出
前后对比 `before / after / delta`。

## 8. 输出与存储

| 输出 | 实现 |
|------|------|
| 结构化章节 | `report_export.build_report_sections()`（8 章，前端渲染） |
| Markdown / Excel | `export_markdown_report()` / `export_excel()`（多 sheet） |
| CSV / JSON | `export_results_csv()`（监管指标/缺口/告警）/ `export_metrics_json()`（含参数与引擎版本） |
| 图表 | `visualizer.generate_all_charts()`：缺口堆叠图 / 指标对比 / 压力 LCR / 生存曲线（matplotlib，中文字体回退） |
| 指标时序 | `storage.save_metrics()`：SQLite 表 `metric_history`（时间/情景/指标/值/阈值/参数版本/引擎版本），可迁移 PostgreSQL |
| 智能分析 | `llm_analysis.generate_analysis_suggestions()`：OpenAI 兼容接口，未配置自动回退内置规则建议 |

## 9. 单元测试对照（`testcase/`）

每项监管公式均有手工可算断言：

- `test_lcr.py`：上限瀑布数值（L1=100/2A=200/2B=200 → HQLA=166.67）、
  质押剔除、75% 封顶触发/未触发、分币种口径比例不变性；
- `test_nsfr.py`：ASF/RSF 逐类系数手工断言；
- `test_cashflow.py`：活期沉淀 70%/55%、无到期贷款周转、表外支取；
- `test_stress.py`：9 情景逐情景公式复算；
- `test_whatif.py`：5 类动作落账规则与指标方向断言。

运行：`pytest testcase/ -v`（共 106 项）。
