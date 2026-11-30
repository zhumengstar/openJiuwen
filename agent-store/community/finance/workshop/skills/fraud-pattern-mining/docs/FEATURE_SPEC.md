# 特征规范 · FEATURE_SPEC

## 数据格式

`feature_trade` 是一个 **60 维稀疏特征向量**，以字符串形式存储，格式：

```
idx1:val1 idx2:val2 idx3:val3 ...
```

其中 `idx` 为特征索引（0~59），`val` 为分桶值（正整数，通常 1~16）。

缺失的特征索引表示该维为 0（未激活）。

## 特征索引定义

### Part 1: Per-Step 基础单笔交易特征 (Index 0-8)

| 索引 | 特征名 | 业务含义 | 分桶策略 |
|:---:|:---|:---|:---|
| 0 | `delta_t_txn_bin` | 距上一笔交易时间差 | TIME_BINS |
| 1 | `amount_bin` | 交易金额分桶 | AMOUNT_BINS |
| 2 | `balance_bin` | 交易后余额分桶 | AMOUNT_BINS |
| 3 | `drcrf` | 出入金方向（1=出金, 2=入金） | CATEGORY |
| 4 | `delta_balance_sign` | 余额变化方向（负/零/正→1/2/3） | CATEGORY |
| 5 | `drain_flag` | 贴边余额标记（余额<10元→1） | BINARY |
| 6 | `is_new_counterparty` | 24h内新对手标记 | BINARY |
| 7 | `servface_id` | 渠道编码（映射后整数） | CATEGORY |
| 8 | `counterparty_hash` | 对手ID映射（Hash取模） | HASH |

### Part 2: 24h 宏观交易画像 (Index 9-19)

| 索引 | 特征名 | 业务含义 | 分桶策略 |
|:---:|:---|:---|:---|
| 9 | `w24h_event_count_bin` | 近24h事件总数 | COUNT_BINS |
| 10 | `w24h_txn_count_bin` | 近24h交易笔数 | COUNT_BINS |
| 11 | `w24h_behavior_count_bin` | 近24h行为条数 | COUNT_BINS |
| 12 | `w24h_txn_amount_sum_bin` | 近24h交易总额 | AMOUNT_BINS |
| 13 | `w24h_outflow_amount_sum_bin` | 近24h出金总额 | AMOUNT_BINS |
| 14 | `w24h_inflow_amount_sum_bin` | 近24h入金总额 | AMOUNT_BINS |
| 15 | `w24h_netflow_sign` | 近24h净流入符号 | CATEGORY |
| 16 | `w24h_netflow_abs_bin` | 近24h净流入绝对值 | AMOUNT_BINS |
| 17 | `w24h_outflow_ratio_amt_bin` | 近24h出金金额占比 | RATIO_BINS |
| 18 | `w24h_outflow_ratio_cnt_bin` | 近24h出金笔数占比 | RATIO_BINS |
| 19 | `w24h_unique_cp_count_bin` | 近24h唯一对手数 | COUNT_BINS |

### Part 3: 核心高危行为频次及距离 (Index 20-33)

**频次统计（Part 3a, Index 20-26）：**

| 索引 | 特征名 | 业务含义 |
|:---:|:---|:---|
| 20 | `w24h_beh_sec_check_cnt_bin` | 安全检测频次(黑产探针) |
| 21 | `w24h_beh_progress_cnt_bin` | 进度查询频次(转账前试探) |
| 22 | `w24h_beh_screenshot_cnt_bin` | 截屏动作频次(电诈被害人) |
| 23 | `w24h_beh_unfreeze_cnt_bin` | 解控动作频次(冻结后转移) |
| 24 | `w24h_beh_limit_page_cnt_bin` | 查限额频次(大额转账前试探) |
| 25 | `w24h_beh_face_rec_cnt_bin` | 人脸识别频次(强制核身) |
| 26 | `w24h_beh_acct_list_cnt_bin` | 查账户列表频次(寻找可用资金) |

**时间差 Gap（Part 3b, Index 27-33）：**

| 索引 | 特征名 | 业务含义 |
|:---:|:---|:---|
| 27 | `gap_sec_check_bin` | 距最近安全检测的时间差 |
| 28 | `gap_progress_bin` | 距最近进度查询的时间差 |
| 29 | `gap_screenshot_bin` | 距最近截屏动作的时间差 |
| 30 | `gap_unfreeze_bin` | 距最近解控动作的时间差 |
| 31 | `gap_limit_page_bin` | 距最近查限额的时间差 |
| 32 | `gap_face_rec_bin` | 距最近人脸识别的时间差 |
| 33 | `gap_acct_list_bin` | 距最近查账户列表的时间差 |

### Part 4: 扩展特征 (Index 34-59)

索引 34~59 为扩展空间，当前用于存储额外衍生的中间特征，未公开详细定义。

---

## 分桶策略

### TIME_BINS_SEC

时间间隔分桶，聚焦极短期激增：

```
[0, 1, 2, 5, 10, 30, 60, 120, 300, 600,
 1800, 3600, 7200, 21600, 43200, 86400, inf]
```

桶号 1 = 0秒, 2 = 1秒内, 3 = 2秒内, 4 = 5秒内, ...

### AMOUNT_BINS

金额阶梯分桶：

```
[0, 10, 50, 100, 200, 500, 1000, 2000, 5000,
 10000, 20000, 50000, 100000, 200000, 500000, 1000000, inf]
```

### COUNT_BINS

频次统计，斐波那契散列：

```
[0, 1, 2, 3, 5, 8, 13, 21, 34, 55, 89, 144, inf]
```

### RATIO_BINS

比例系数，强化两极：

```
[0, 0.01, 0.05, 0.1, 0.2, 0.4, 0.6, 0.8, 0.95, 0.99, 1.0]
```

---

## 原始字段说明

| 原始字段 | 对应特征索引 | 说明 |
|---------|:----------:|------|
| `customerid` | — | 账户标识 |
| `timestamp` | — | 交易/行为时间 |
| `amount` | 1 | 交易金额（分桶前） |
| `balance` | 2 | 交易后余额（分桶前） |
| `cash direction` / `drcrf` | 3 | 出入金方向 |
| `record_type` | — | 1=交易, 2=行为 |
| `behavior` | 20~26 | 行为编码映射 |
| `counterparty` | 8 | 对手方标识 |
