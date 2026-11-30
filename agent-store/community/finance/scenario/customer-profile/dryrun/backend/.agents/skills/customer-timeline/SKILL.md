---
name: customer-timeline
description: 还原单个客户的事件与证据时间线，区分业务发生时间、系统接收时间与状态生效时间；当用户问"这个客户最近发生了什么/什么时候说的/哪次沟通产生了这个需求"时使用。只读。
allowed-tools: get_evidence_texts, get_customer_states
metadata:
  version: 1.1.0
  zh_name: 客户时间线 Skill
---

# 客户时间线 Skill

把事件、证据与状态串成可核对的时间线。先回答"什么时候、谁说的、产生了什么状态"，再回答"现在是否仍然有效"。

## 何时使用

- "最近三个月这个客户发生了什么"、"教育金需求是哪次沟通提出的"。
- 需要核对某条状态对应的原始证据与发生时间。
- 不适用：单个状态字段解释（用 `customer-insight`）；名单筛选（用 `prospect-list`）。

## 快速开始（自带脚本，独立运行）

```bash
export CDP_SKILL_BASE_URL="http://127.0.0.1:28030"
export CDP_SKILL_TOKEN="__YOUR_TOKEN__"
python scripts/customer_timeline.py --customer-id cust001 --limit 20
```

脚本只读取时间线接口；不写数据、不发送消息。

> 在智能体对话内运行时**没有 bash/shell 工具**：以上命令仅供人工或自动化独立运行；对话中请使用已授权工具（get_evidence_texts / get_customer_states），不要声称已执行脚本。

## 步骤

1. 取时间线（默认页大小 20，可按页游标翻页）。
2. 按业务发生时间叙述；发生时间未知的事件单列，不参与排序、不补当前时间。
3. 对每条给出：事件类型、渠道、说话人、状态生效时间（若有证据关联）。
4. 需要原文时用证据读取工具取最短可核验片段，并说明"引文≠整场原文"。

## 输出要求

- 三时间分开表述：发生 / 接收 / 状态生效；不混用。
- 合成/演示来源（`synthetic=true`）明确标注，不当作真实业务往来。
- 迟到数据（接收晚于发生）如实说明，不简化为"实时"。

## 参考

- `references/timeline-semantics.md`：三时间、来源标记与分页口径（按需读取）。

## 约束

- 只读；不创建事件、不触发重算、不改状态。
- 未返回的事件不代表不存在，只说"本次时间线未包含"。
