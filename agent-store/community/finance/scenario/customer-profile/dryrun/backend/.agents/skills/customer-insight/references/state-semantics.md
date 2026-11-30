# 状态字段与语义（customer-insight 参考）

按需读取；只在使用到具体字段解释时加载，不必每次全文读取。

## 1. 有效 ≠ 已核验

| 字段 | 含义 | 易错点 |
|---|---|---|
| `status` | 状态生命周期：`active` / `review_due` / `revoked` / `expired` / `corrected` 等 | 非当前不等于到期 |
| `verification` | 该状态是否经独立核验（`verified` / `unverified` 等） | 证据 `verified` 不代表客户需求"已确认" |
| `is_current_effective` | 服务端裁决：同 `state_key` 最新提交且当前可消费 | 不要自行按 TTL 推断 |
| `noncurrent_reason` | 非当前行成因：`superseded` / `revoked` / `expired` / `future` / `corrected` | 用成因解释，不笼统说"已过期" |

## 2. 三时间

- `occurred_at`：业务发生时间（客户说的/做的）。
- `received_at`：系统接收时间（接入批）。
- `valid_from` / `valid_to`（`display_from` / `display_to`）：状态生效窗口（半开区间）。

未知发生时间不补 `now`；展示优先用 `display_*` 权威北京时间，不自行换算时区。

## 3. 窗口与截止

- 状态窗口 = 客户明示期限（若有）∩ 政策 TTL 窗口；交集为空时不发布当前有效状态（`no_effective_window`）。
- 客户明示截止已过：不复活为当前需求，成因与"自然到期"分开。
- 拒听介绍/未回复不等于撤回；只有明确撤回才终止。

## 4. 引用与证据

- `evidence_ids` 用于回看原始证据；`assertions` 给出逐条来源与窗口。
- 引用原文时截取最短可核验片段，不拼接不同时间点的陈述。

## 5. 授权边界

- 一切读取由服务端按当前主体（角色/归属/用途/接收方/同意）裁决；403/404 如实转述为"无权查看/客户不存在"。
- 不做跨客户聚合推断，不据数量差额推断"还有未展示的客户"。
