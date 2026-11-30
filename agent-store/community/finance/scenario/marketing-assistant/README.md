# marketing-assistant — 营销助手

| 中文名称 | 营销助手                |
| ---- | ------------------- |
| 英文名称 | marketing-assistant |

电话/在线坐席智能营销助手场景套件：含 openJiuwen 工作流组件、FAQ 检索服务、知识库检索、预处理与意图识别模块，配合 workshop FAQ 挖掘流水线离线产库，支撑「检索 → 改写 → 意图分类 → 兜底生成」链路。

## 基本功能

- FAQ 检索 API（OpenSearch + LLM rerank）与 Milvus 非结构化 KB 检索 demo
- 预处理：附和识别、去磕巴、query 改写、句子主干提取
- openJiuwen 工作流导出（`agent/workflow/`）与 E2E 用例文档
- 离线 FAQ 挖掘：通话记录 → QA 提取 → 聚类 → 分类入 FAQ
- UT 覆盖 retrieval_api（pytest，见 `testcase/ut/`）

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 金融电话坐席、智能客服运营 |
| 典型触发 | 客户来电咨询产品/流程，需实时话术推荐 |
| 金融子域 | 零售营销 / 智能坐席 |
| 输入 | 客户 query、会话 history |
| 输出 | FAQ 命中话术、改写后检索结果、兜底 LLM 回复 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 工作流组件、检索服务、预处理、运营工具 |
| `dryrun/` | 空 | — |
| `skills/` | 仅引用 | `faq-mining-pipeline.ref.yaml` |
| `mcp/` | 空 | — |
| `tools/` | 仅引用 | `faq-mining-pipeline.ref.yaml` |
| `dataset/` | 空 | — |
| `model/` | 空 | — |
| `doc/` | 空 | 模板与指导书在 `agent/templates/` |
| `testcase/` | 有内容 | UT + E2E 文档 |

## workshop 引用

- skill: `faq-mining-pipeline`
- mcp: 无
- tool: `faq-mining-pipeline`

## 如何运行

优先查看 [`agent/README.md`](agent/README.md) 与 [`agent/STRUCTURE.md`](agent/STRUCTURE.md)；UT：`python -m pytest testcase/ut -v`。
