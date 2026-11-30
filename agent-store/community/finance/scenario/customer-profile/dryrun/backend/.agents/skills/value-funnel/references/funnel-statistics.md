# 漏斗统计口径（value-funnel 参考）

按需读取。

## 1. 分母与去重

- 转化率分母 = `contacted`（不是 `created`）；反馈率同理。
- 去重实体 = 行动行；`unique_customers` 单独列，二者不等价。
- 窗口按 `created_at` 落窗；contacted/converted/lost 取当前状态值口径。

## 2. 两个独立维度

- `drill`：行动流程（正式/演练）。
- `outcome_origin`：结果证据来源（real/synthetic/unknown）；`unknown` 不默认真实。
- 两维可同时筛选；未指定即 `all`，响应里如实回显 scope。

## 3. 来源分档与重叠

- `by_origin` 一次返回 real/synthetic/unknown 三档；与分别传 `outcome_origin=X` 同口径。
- 同一行动若并存不同来源的 converted 结果，会在多档各计一次 → **三档合计可能大于 all 档，不得直接相加**。

## 4. 小样本与因果

- `sample_sufficient=false`：只展示计数与"样本不足"原因，隐藏比率。
- 漏斗是相关性对照：不证明行动导致转化，无随机/准实验，不报 uplift/ROI。
- 存在暴露与选择偏差：触达样本非随机，不与未触达人群直接比较。
