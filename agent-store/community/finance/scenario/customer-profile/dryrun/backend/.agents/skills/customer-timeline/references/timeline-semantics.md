# 时间线语义（customer-timeline 参考）

按需读取。

## 1. 三时间，不混用

| 字段 | 含义 | 常见误用 |
|---|---|---|
| `occurred_at` | 业务实际发生时间 | 用接收时间冒充"客户什么时候说的" |
| `received_at` | 系统接收（批量接入/补录） | 把迟到数据说成实时 |
| `state_valid_from` | 由该证据产生的状态开始生效时间 | 与发生时间混为一谈 |

发生时间未知：单列 `unknown_occurred`，不补 `now`、不参与倒序。

## 2. 来源与流程标记

- `synthetic=true`：来自 seed/demo/seed_relation 或 payload 标注演示——合成数据，不代表真实客户行为。
- `is_marketing`：营销类沟通；与"客户主动表达"不同，解读需求时不得等同。
- `recompute_status`：该事件的语义抽取/重算状态（pending/succeeded/failed）；pending 不代表"没有需求"。

## 3. 分页

- 按 `event.id` 倒序，游标 `next_cursor` 稳定；`has_more` 为真时继续翻页。
- 页内顺序不代表业务因果顺序；不据相邻时间编造流程叙事。

## 4. 引用原文

- 引文取最短可核验片段；"引文 ≠ 整场原文"，也不等于人工核验记录。
- 同一事件多次引用时注明是同一条，不重复计数为多条沟通。
