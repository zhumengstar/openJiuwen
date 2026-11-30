---
name: relationship-graph
description: 解读客户的关系网络、家庭/企业关联与股权穿透路径，并说明私有边裁剪与双时态可见性；当用户问"这个客户和谁有关系/家庭成员/股权结构/这条关系能不能看到"时使用。只读。
allowed-tools: get_customer_states, get_evidence_texts
metadata:
  version: 1.1.0
  zh_name: 关系图谱 Skill
---

# 关系图谱 Skill

回答"谁和谁有关、方向如何、凭什么、现在是否可见"。**节点可见 ≠ 边可见**：私有边会被裁剪并计数，不返回明细。

## 何时使用

- "这个客户的家庭成员/企业关联有哪些"、"穿透股权到实际控制人"。
- 关系方向、有效期、核验状态与证据来源核对。
- 不适用：单个客户需求解读（用 `customer-insight`）；名单筛选（用 `prospect-list`）。

## 快速开始（自带脚本，独立运行）

```bash
export CDP_SKILL_BASE_URL="http://127.0.0.1:28030"
export CDP_SKILL_TOKEN="__YOUR_TOKEN__"
python scripts/relationship_graph.py --subject-id cust001 --max-depth 2
python scripts/relationship_graph.py --subject-id ent_001 --predicate director,shareholder --json
```

脚本只读图谱接口；授权、私有边裁剪与双时态裁决都在服务端完成。

> 在智能体对话内运行时**没有 bash/shell 工具**：以上命令仅供人工或自动化独立运行；对话中请使用已授权工具（get_customer_states / get_evidence_texts），不要声称已执行脚本或已做股权穿透。

## 步骤

1. 取图谱（可限定深度与谓词类型）。
2. 先报节点与边的数量，再列高价值关系（家庭/持股/控制），最后说明被裁剪数与截断。
3. 对每条关系说明：方向、谓词类型、状态（已核验/待核验/争议）、有效窗口。
4. 股权穿透给路径与依据；缺控制证据时如实标注"未确认控制"，不宣布法律结论。

## 输出要求

- `hidden_restricted > 0` 时明确"存在因授权不可见的关系"，不给猜测内容。
- 节点可读不等于边可读；不因能看到公司节点推断股权比例。
- 区分 `valid_from/valid_to`（业务有效）与 `known_from`（系统获知）。

## 参考

- `references/graph-privacy.md`：私有边裁决、双时态回放与穿透口径（按需读取）。

## 约束

- 只读；不创建关系、不核验、不撤回、不合并主体。
- 不把同一关系的多个版本重复计为多条关系。
