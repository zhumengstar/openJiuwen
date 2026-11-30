# FTP 算法说明

> 本文档描述本工程的 FTP 定价算法实现，仅用于教学演示。

## 一、收益率曲线构建与插值

### 期限点与基准利率

工程内置一条模拟的内部资金收益率曲线，期限点与基准利率（小数）如下：

| 期限标签 | 期限（年） | 基准利率 |
| --- | --- | --- |
| 0D | 1/365 ≈ 0.0027 | 1.50% |
| 1M | 1/12 ≈ 0.0833 | 1.80% |
| 3M | 0.25 | 2.00% |
| 6M | 0.50 | 2.20% |
| 1Y | 1.00 | 2.50% |
| 3Y | 3.00 | 3.00% |
| 5Y | 5.00 | 3.30% |

曲线正常上倾（期限越长利率越高）。

### 插值

任意期限 `term`（年）的基准利率通过**线性插值**得到：

```
              rate[i+1] - rate[i]
rate(term) = rate[i] + ------------------- * (term - tenor[i])
              tenor[i+1] - tenor[i]
```

- 期限落在曲线两端之外时，取最近端点的利率（平延外推）。
- 实现见 `curve_builder.YieldCurve.interpolate`。

### 场景扰动

场景模拟采用**平行移动**：整条曲线每个利率同时加上 `bps / 10000`（小数）。

- 升息：`+50 bps`
- 降息：`-50 bps`

## 二、期限匹配法（match_maturity）

最常用的 FTP 定价方法。按业务的**完整期限**取曲线基准利率，叠加业务点差。

### 负债端（存款）

```
FTP_负债 = curve(term) + deposit_type_spread + risk_spread(risk_level)
           + liquidity_premium_liability

负债利差 = FTP_负债 - contract_rate(存款合同利率)
```

其中：

- `deposit_type_spread`：产品类型点差。定期期限越长，稳定资金溢价越高（活期 -10bps，定期 3Y +20bps）。
- `risk_spread(risk_level)`：客户风险等级加点（1 级 0bp … 5 级 +40bps）。
- `liquidity_premium_liability`：负债端流动性溢价（+15bps）。

### 资产端（贷款）

```
FTP_资产 = curve(term) + loan_type_spread + risk_spread(risk_level)
           + collateral_adj + liquidity_premium_asset

资产利差 = contract_rate(贷款合同利率) - FTP_资产
```

其中：

- `loan_type_spread`：产品类型点差（流贷 +10bps，固贷 +15bps，项目贷 +25bps）。
- `collateral_adj`：有抵质押 -10bps（风险低），无抵质押 +15bps（风险高）。
- `liquidity_premium_asset`：资产端流动性溢价（+10bps）。

## 三、现金流拆分法（cashflow）

对**分期还本**业务，期限匹配法只用完整期限一个点，不够精细。现金流拆分法把本金拆成逐期现金流，每一期按自己的到期时间匹配曲线利率，再按本金加权平均。

### 现金流表构建

采用「等额本金」简化：

- `n = round(term)`（按年取整，钳制在 1~10 期）
- 每期本金 `= principal / n`
- 现金流落在第 1、2、…、n 年

到期还本业务退化为单笔现金流（时间 = 完整期限），此时现金流法等价于期限匹配法。

### 加权基准利率

```
weighted_rate = Σ ( curve(t_i) * amount_i ) / Σ amount_i
```

即每期现金流按各自到期时间取曲线利率，再按本金加权平均。

### 说明

- 现金流拆分法只影响「分期还本」的贷款；存款与到期还本贷款等价于期限匹配法。
- 得到的 `weighted_rate` 之后，仍叠加与期限匹配法相同的业务点差。
- 生产系统还会对每期现金流做折现、考虑提前还款/提前支取期权，本工程省略。

## 四、客户维度聚合与 EVA

### 单笔利差收益额

```
spread_amount = principal * margin * term
```

（简化年化口径：本金 × 利差 × 期限。）

### 客户聚合

对每个 `cust_id` 汇总：

```
net_income = Σ(存款 spread_amount) + Σ(贷款 spread_amount)

平均利差 = Σ(principal * margin * term) / Σ(principal * term)
```

### EVA

```
资本占用 = Σ(贷款本金) * capital_ratio        # capital_ratio = 10%
资本成本 = 资本占用 * capital_cost_rate       # capital_cost_rate = 10%
EVA     = net_income - 资本成本
```

简化假设：存款业务不占用资本，资本只覆盖贷款这类信用风险资产。

### 客户分类

- `高价值客户`：`net_income > 0` 且 `eva > 0`
- `亏损客户`：`eva < 0`
- `一般客户`：其余

## 五、场景模拟

对基准曲线做平行移动后，重新执行「FTP 定价 → 客户聚合」，对比基准与场景下每个客户的 EVA：

- `EVA > 0` 视为盈利，`EVA <= 0` 视为亏损。
- 盈亏状态发生变化的客户记为**盈亏翻转客户**（`盈利→亏损` 或 `亏损→盈利`）。

## 六、数值口径约定

- 利率均以**小数**存储（如 0.025 表示 2.5%），显示时转百分比。
- 基点（bps）与小数换算：`1 bps = 0.0001`。
- 本金单位为**元**。
- 期限单位为**年**（由起息日/到期日差值折算，按 365 天/年）。
