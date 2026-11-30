---
name: feature-engineering
description: 多维度特征提取详解 — 从混合事件序列中提取用于聚类的特征向量
---

# 多维度特征提取

## 特征提取总览

从混合事件序列中提取 4 大类特征，总计约 40~60 维。

---

## 维度一：时序统计特征（~15 维）

| 特征名 | 计算方法 | 说明 |
|--------|---------|------|
| `tx_total_cnt` | 窗口内交易总笔数 | 交易频率 |
| `tx_daily_freq` | 总笔数 / 窗口天数 | 日均交易频次 |
| `tx_hourly_freq` | 总笔数 / 窗口活跃小时数 | 活跃时段密度 |
| `total_in_amount` | 转入金额合计 | 入金总量 |
| `total_out_amount` | 转出金额合计 | 出金总量 |
| `net_flow` | 入金 - 出金 | 净流入 |
| `in_out_ratio` | 入金 / 出金（防止除零:+1） | 出入金比 |
| `max_single_amount` | 单笔最大交易金额 | 最大放量 |
| `min_single_amount` | 单笔最小交易金额 | 最小测试 |
| `avg_amount` | 金额均值 | 平均交易规模 |
| `amount_std` | 金额标准差 | 波动性 |
| `amount_cv` | 标准差 / 均值 | 变异系数 |
| `night_tx_cnt` | 23:00~05:00 交易笔数 | 深夜交易数 |
| `night_tx_ratio` | 深夜笔数 / 总笔数 | 深夜交易占比 |
| `avg_tx_interval` | 交易间隔均值（秒） | 交易密度 |
| `tx_interval_std` | 交易间隔标准差 | 节奏稳定性 |
| `last_activity_days` | 距最后交易天数 | 活跃新鲜度 |

---

## 维度二：金额模式特征（~8 维）

| 特征名 | 计算方法 | 说明 |
|--------|---------|------|
| `integer_multi_ratio` | 金额为 10000/50000/100000/200000 整数倍的笔数占比 | 整数交易密度 |
| `near_threshold_ratio` | 金额在 [49500,50000] / [99500,100000] 区间的笔数占比 | 规避上报线 |
| `round_amount_ratio` | 金额为 100/500/1000/5000/10000 整数的笔数占比 | 取整金额 |
| `test_tx_flag` | 是否有 ≤ 2 元的交易 | 测试交易标识 |
| `large_tx_ratio` | 单笔 ≥ 5 万的笔数占比 | 大额交易密度 |
| `amount_entropy` | 金额分布的 Shannon 熵 | 金额多样性 |
| `balance_sweep_ratio` | 交易后余额 / 交易额 < 1% 的笔数占比 | 余额归零密度 |
| `repeated_amount_cnt` | 重复出现相同金额的次数 | 金额重复度 |

**金额熵值计算**：
```python
# 将金额分桶，计算熵
import numpy as np
bins = [0, 100, 1000, 5000, 10000, 50000, 100000, 500000, np.inf]
counts = np.histogram(amounts, bins=bins)[0]
probs = counts / counts.sum()
entropy = -np.sum(probs * np.log(probs + 1e-10))
# 熵值越低 → 金额集中在少数几个区间 → 异常
```

---

## 维度三：行为序列特征（~12 维）

**交易类型转移矩阵**：
```python
# trans_type 编码: 0=转入, 1=转出, 2=消费, 3=充值, 4=提现, 5=其他
# 构建 6×6 转移矩阵
trans_matrix = np.zeros((6, 6))
for i in range(len(types) - 1):
    trans_matrix[types[i], types[i+1]] += 1
trans_matrix = trans_matrix / (trans_matrix.sum(axis=1, keepdims=True) + 1e-10)
# 提取特征: 对角线值（自转移概率）、转入→转出概率等
```

| 特征名 | 计算方法 | 说明 |
|--------|---------|------|
| `self_transition_prob` | 转移矩阵对角线的均值 | 交易类型切换程度 |
| `transfer_in_to_out_ratio` | 转入→转出概率 | 资金快转概率 |
| `trans_type_entropy` | 交易类型分布的 Shannon 熵 | 类型多样性 |
| `seq_markov_score` | 马尔可夫链异常得分 | 序列异常度 |
| `burst_cnt` | 3 分钟内 ≥ 3 笔交易的爆发次数 | 交易突发度 |
| `max_burst_intensity` | 单次爆发中的最大交易笔数 | 爆发强度 |
| `time_series_entropy` | 时间序列的近似熵 | 时间节奏规律性 |
| `pause_after_large_tx` | 大额交易后是否有 ≥ 30 分钟停顿 | 大额后沉寂 |
| `morning_tx_ratio` | 06:00~09:00 交易占比 | 晨间活跃度 |
| `workday_tx_ratio` | 工作日交易占比 | 周末/节假日倾向 |
| `channel_switching_cnt` | 交易渠道切换次数 | 渠道切换频率 |
| `reverse_sequence_flag` | 是否存在 A→B→A 的往返交易 | 循环交易 |

---

## 维度四：关系特征（~6 维）

| 特征名 | 计算方法 | 说明 |
|--------|---------|------|
| `unique_counterparty_cnt` | 不同对手方数量 | 对手分散度 |
| `counterparty_concentration` | top1 对手交易额 / 总交易额 | 对手集中度（赫芬达尔） |
| `counterparty_entropy` | 对手方分布熵 | 对手多样性 |
| `self_loop_tx_cnt` | 与自己交易的次数 | 自转账（异常） |
| `repeat_counterparty_ratio` | 出现 ≥ 3 次的对手占比 | 频繁对手 |
| `new_counterparty_ratio` | 新对手交易占比 | 对手新鲜度 |

---

## 维度五：非实时行为聚合特征（~10 维）

| 特征名 | 计算方法 | 说明 |
|--------|---------|------|
| `account_age_days` | 当前日期 - 开户日期 | 账户年龄 |
| `device_count` | 关联设备数 | 换设备频繁度 |
| `mobile_change_cnt` | 换绑手机次数 | 手机变更 |
| `unlock_cnt` | 风险解控次数 | 被管控后解控 |
| `unlock_frequency` | 解控次数 / 账户年龄 | 解控频率 |
| `transfer_exception_cnt` | 转账异常次数 | 异常交易反馈 |
| `face_ratio` | 人脸识别次数 / 交易笔数 | 人脸认证密度 |
| `face_fail_ratio` | 人脸失败次数 / 总人脸次数 | 人脸失败率 |
| `security_alert_cnt` | 安全告警次数 | 风控告警 |
| `security_alert_density` | 告警次数 / 活跃月数 | 告警密度 |
| `ip_change_cnt` | IP变更次数 | 登录漂移 |
| `device_change_cnt` | 设备变更次数 | 设备漂移 |

---

## 特征选择方法

| 方法 | 适用场景 | 说明 |
|------|---------|------|
| Variance Threshold | 低方差特征过滤 | 删除几乎不变的维度 |
| Correlation Filter | 高相关特征剔除 | |r| > 0.95 的保留其一 |
| Feature Importance | 配合 XGBoost/LGBM | 用有标签数据辅助选择 |
| PCA | 无监督降维 | 损失可解释性 |
| UMAP | 非线性降维 | 保留局部结构 |

**推荐流程**：
```
原始特征 (50~60维)
  → VarianceThreshold (剔除近零方差)
  → Correlation Filter (去除高相关)
  → StandardScaler (标准化)
  → UMAP (降至 5~20 维，可选)
  → HDBSCAN 聚类
```
