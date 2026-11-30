# 操作风险计量 · 算法规格

> ⚠️ 本文档为教学简化口径的算法说明，非监管正式文件；不可直接用于银行生产合规。

## 1. 数据契约（schemas.py）

输入数据用 pydantic `BaseModel` 强校验：

| 模型 | 关键字段 | 约束 |
|------|----------|------|
| `LossEventRecord` | `loss_amount` / `recovery_amount` | `ge=0`；`net_loss = loss − recovery`（property） |
| `RcsaRecord` | `inherent_risk` / `control_effectiveness` | `ge=1, le=5` |
| `KriRecord` | `direction` | `Literal["higher","lower"]` |
| `ScenarioRecord` | `frequency` / `severity_sigma` | `gt=0` |
| `GrossIncomeRecord` | 利息/分红/手续费/其他 | 计算 `gross_income`（property） |

计算结果用 `dataclass`（含 DataFrame / 聚合指标）承载，与输入契约解耦。

## 2. 模拟数据生成（data_generator.py）

- **损失事件**：事件类型按 `EVENT_FREQUENCY`（年度频率 λ）加权抽样，严重度服从对数正态 `LogNormal(μ, σ)`，不同事件类型的 μ/σ 体现「高频低损 / 低频高损」；追回金额 = 损失的 0~50%。
- **RCSA**：`n_units × 7` 条自评估，固有风险 / 控制有效性 ∈ 1..5 均匀抽样。
- **KRI**：direction-aware 生成，低向指标值偏高为优（阈值低于值），高向指标值偏低为优（阈值高于值），保证存在合理的三态混合。
- **情景**：频率 ~ U(0.1, 5)，严重度 μ ~ U(ln 10⁵, ln 5×10⁷)，σ ~ U(0.5, 2)。
- **损益表**：各科目围绕 `income_scale`（默认 10 亿）量级逐年波动。
- 全部由 `np.random.default_rng(seed)` 驱动，**可复现**。

## 3. 四大工具

### 3.1 损失数据收集（LDC）

按 `biz_line` / `event_type` 分组聚合：

```
笔数 count、损失总额 Σ loss、净损失 Σ(loss − recovery)、均值、最大值
```

严重度统计：`mean / median / p999（99.9% 分位）/ max`；`top_n` 大额事件按损失降序。

### 3.2 风险与控制自评估（RCSA）

控制有效性（1~5）→ 控制保留系数：

| 控制有效性 | 1 | 2 | 3 | 4 | 5 |
|------------|---|---|---|---|---|
| 保留系数 | 0.90 | 0.75 | 0.60 | 0.45 | 0.30 |

```
残余风险分值 = 固有风险 × 保留系数
残余风险等级 = ceil(分值)，clamp 到 [1,5]
```

输出：固有 × 残余 5×5 计数矩阵、高风险单元（残余 ≥ 阈值 4）、平均残余等级。

### 3.3 关键风险指标（KRI）

三态判定（`direction=higher`）：

```
值 ≥ critical → 超限；值 ≥ warning → 预警；否则正常
```

`direction=lower` 反向。输出三态计数、违规指标明细、分条线统计。

### 3.4 情景分析（蒙特卡洛）

对每个情景，复合泊松损失模型：

```
N ~ Poisson(λ)；X_i ~ LogNormal(μ, σ)；S = Σ_{i=1..N} X_i
EL = E[S]；VaR_q = quantile(S, q)；UL = VaR_q − EL
```

实现用 `np.repeat + np.bincount` 向量化，避免逐次循环。默认 `q = 0.999`、`n_simulations = 100000`。情景间独立加总（教学简化）。

## 4. 监管资本

### 4.1 基本指标法（BIA）

```
K_BIA = avg( max(GI_i, 0) ) × α，α = 15%
```

`GI` = 利息净收入 + 分红净收入 + 手续费净收入 + 其他营业收入。仅正毛收入年份计入；全负则资本为 0。

### 4.2 新标准法（TSA / SMA）

```
ORC = BIC × ILM
```

#### 业务指标 BI = ILDC + SC + FC

```
ILDC = min(|II|, 2.25%·|IĪ|) + min(|FD|, 2.25%·|FD̄|) + 其他营业收入
SC   = 3% · max(|手续费净收入|, 1.5%·|手续费̄|)
FC   = 12% · (|交易账簿净损益| + |银行账簿净损益|)
```

其中 `II = 利息净收入`、`FD = 分红净收入`，`̄` 表示近三年均值（绝对值），II/FD/手续费均取最近一年值。

> **教学简化说明**：正式 SMA 的 ILDC 与 SC 采用三阶段分段函数；本工程将 ILDC 简化为「封顶 + 其他营业收入」，SC 简化为「单手续费项」，避免对同一科目双重计费，便于教学演示。

#### BIC 分档（人民币示意，非监管阈值）

| BI 区间 | 边际税率 |
|---------|----------|
| ≤ 10 亿 | 12% |
| 10 亿 ~ 300 亿 | 15% |
| > 300 亿 | 18% |

BIC 为分段累进：`BIC = Σ(各档 BI 区间 × 对应税率)`。

#### 内部损失乘数 ILM

```
LC  = 15 × 平均年度损失（教学简化，15 倍）
ILM = ln( e − 1 + (LC / BIC)^0.8 )
```

边界：`LC = BIC → ILM = 1`；`LC = 0 → ILM = ln(e−1)`；`BIC ≤ 0 → ILM = 1`。

### 4.3 结果结构

`TsaResult` 携带逐步分量（`ildc / sc / fc / bi / bic / bic_bucket / lc / ilm / orc` + 各科目序列），供 `/api/debug/trace` 与报告展示「计算中间过程」。

## 5. 实验扩展（非监管）

### 5.1 Logistic 回归评分

```
特征 X = one-hot(biz_line + event_type)（15 维）
标签 y = 1{ loss_amount > threshold }，threshold = 75% 分位（默认）
模型 = numpy 梯度下降，交叉熵损失，sigmoid 数值稳定实现
```

输出训练集准确率与各特征权重排序（正权 = 更易重大损失）。

### 5.2 异常检测

- **IQR**：`[Q1 − 1.5·IQR, Q3 + 1.5·IQR]` 之外为异常。
- **z-score**：`|x − μ| / σ > 3` 为异常。

## 6. 报表与可视化

- **Markdown**：8 章节（LDC / RCSA / KRI / 情景 / BIA / TSA / 实验扩展 / 资本对比与合规声明）。
- **Excel**：多 sheet（损失分条线、分类型、风险矩阵、高风险单元、违规 KRI、情景、资本汇总）。
- **PNG**：损失分布直方图、RCSA 风险矩阵热力图、BIA vs TSA 资本对比、KRI 状态饼图。
