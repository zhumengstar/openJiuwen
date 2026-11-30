# question-chain-visualization — 问题链可视化 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。
> - 组合包根目录：本 `README.md`（必填）
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）

| 中文名称 | 问题链可视化技能组合包 |
| ---- | ----------------- |
| 英文名称 | question-chain-visualization |

覆盖深度研究场景的端到端工作流：话题拆解 → 网页搜索 → 结果分析 → 缺口检测 → 报告生成。

## 基本功能

- 把「输入一个研究话题」拆解为可执行的子问题链
- 通过多引擎搜索 + LLM 分析得到结论，识别知识缺口并追问
- 综合所有节点结论输出结构化 Markdown 研究报告

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/question_chain_visualization/`](../../../scenario/question_chain_visualization/) |
| 典型流程 | topic-decompose → web-search → result-analyze → gap-detect → （循环）→ report-generate |
| 目标用户 | 投研分析、行业研究、售前调研人员 |

## 子 Skill 清单

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| `topic-decompose/` | topic-decompose | 研究话题拆解技能 | 拆解话题为递进子问题链 | 是 |
| `web-search/` | web-search | 多引擎网页搜索技能 | 调用 Tavily/DDG/Bing 搜索 | 是 |
| `result-analyze/` | result-analyze | 搜索结果分析技能 | 提炼结论并标注完善度 | 是 |
| `gap-detect/` | gap-detect | 知识缺口检测技能 | 判断是否有缺口并给出追问 | 是 |
| `report-generate/` | report-generate | 研究报告生成技能 | 综合节点结论生成 Markdown 报告 | 是 |

每个子目录下的 `SKILL.md` 是符合标准的叶子 Skill。

## 目录约定

```
question-chain-visualization/
├── README.md                  # 本文件（组合包根 README）
├── topic-decompose/
│   └── SKILL.md
├── web-search/
│   └── SKILL.md
├── result-analyze/
│   └── SKILL.md
├── gap-detect/
│   └── SKILL.md
└── report-generate/
    └── SKILL.md
```

## 场景侧引用

场景侧通过 `scenario/question_chain_visualization/skills/*.ref.yaml` 声明引用，
运行时由 `agent/backend/utils/skill_refs.py::resolve_ref_skills()` 解析 ref 并加载本目录真源。
