# 问题链可视化

| 中文名称 | 问题链可视化 |
| ---- | ---- |
| 英文名称 | question_chain_visualization |

基于 openjiuwen PregelGraph + React Flow + dagre 的深度研究场景：输入话题后自动拆解递进式子问题链，多引擎搜索、LLM 分析、知识缺口识别，并实时可视化整个研究过程。

## 基本功能

- **问题拆解**：LLM 将话题拆解为 3-4 层递进子问题，由浅入深
- **多引擎搜索**：Tavily（优先）→ DuckDuckGo → Bing，自动 fallback
- **实时分析与缺口识别**：每层搜索后自动分析结论，识别信息不足的方向并生成更深层问题
- **问题链可视化**：dagre 层次布局 + React Flow 画布，节点状态与结论实时更新
- **报告导出**：支持 Markdown / Word / PDF / HTML 四种格式导出完整研究报告

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 投研分析、行业研究、售前调研等需要快速形成结构化研究结论的人员 |
| 典型触发 | 输入一个待研究话题，期望得到有来源、可追溯的问题链与研究结论 |
| 金融子域 | 投研 / 行业研究 |
| 输入 | 研究话题文本、模型与搜索服务配置 |
| 输出 | 问题链可视化画布、研究结论、来源列表、可导出的研究报告 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 深度研究智能体实现（前后端 + 设计文档） |
| `dryrun/` | 空 | 标准目录占位 |
| `skills/` | 有内容（5 个 `*.ref.yaml` → workshop） | 原子 Skill：topic-decompose / web-search / result-analyze / gap-detect / report-generate |
| `mcp/` | 空 | 标准目录占位 |
| `tools/` | 空 | 标准目录占位 |
| `dataset/` | 空 | 标准目录占位 |
| `model/` | 空 | 标准目录占位 |
| `doc/` | 空 | 标准目录占位 |
| `testcase/` | 空 | 标准目录占位 |

## workshop 引用

- skill: 通过 `skills/*.ref.yaml` 引用 `community/finance/workshop/skills/question-chain-visualization/` 下的 5 个原子 Skill
- mcp: 无
- tool: 无

## 如何运行

优先查看 `agent/` 下 README；启动步骤、配置项与常见问题见该文档。
