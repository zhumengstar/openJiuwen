---
name: value-funnel
description: 按行动类型统计创建/触达/反馈/转化/流失漏斗，并区分正式与演练、真实与合成来源；当用户问"这类行动效果如何/转化率多少/分来源怎么样"时使用。只给相关性对照，不做因果结论。
allowed-tools: get_action_funnel_by_type
metadata:
  version: 1.1.0
  zh_name: 行动效果 Skill
---

# 行动效果 Skill

回答"这类行动走到哪一步、量有多大、不同来源有什么差别"，并如实标注样本不足与口径。

## 何时使用

- "教育金类行动的转化率"、"正式 vs 演练的对比"、"真实/合成来源分档"。
- 需要解释分母、去重实体与统计窗口。
- 不适用：单条行动结果回看（用 `action-outcome`）；名单筛选（用 `prospect-list`）。

## 快速开始（自带脚本，独立运行）

```bash
export CDP_SKILL_BASE_URL="http://127.0.0.1:28030"
export CDP_SKILL_TOKEN="__YOUR_TOKEN__"
python scripts/value_funnel.py --window-days 30
python scripts/value_funnel.py --drill false --outcome-origin real
```

脚本只读统计接口；不写数据。

> 在智能体对话内运行时**没有 bash/shell 工具**：以上命令仅供人工或自动化独立运行；对话中请使用已授权工具（get_action_funnel_by_type），统计数字必须引用工具返回的 `authoritative_markdown` 权威表，不要自行重算或改写。

## 步骤

1. 取漏斗（可按正式/演练与来源筛选；两维独立）。
2. 先报窗口、分母与去重口径，再报各类型各阶段计数。
3. 样本不足（`sample_sufficient=false`）只报计数，不给比率。
4. 需要来源对比时用一次调用返回的三档（real/synthetic/unknown），说明跨档可能重叠。

## 输出要求

- 小样本隐藏比率并说明 n；不把 0/1 例样本当稳定结论。
- 常显"相关性对照，非因果"；不输出 uplift/ROI/因果承诺。
- 三档合计不得直接相加当作全量。

## 参考

- `references/funnel-statistics.md`：分母、去重、跨档重叠与非因果口径（按需读取）。

## 约束

- 只读；不改行动、不写结果。
- 统计范围受当前主体授权限制，不跨册聚合。
