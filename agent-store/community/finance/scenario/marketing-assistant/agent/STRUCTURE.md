# marketing-assistant 目录结构

智能营销助手场景服务套件(坐席智能助手)。

## 目录说明

### templates/
指导书与营销/交付材料(Office 文档)。
- `marketing/` — 营销材料:主打材料(main-material.pptx)、销售指导书(sales-guide.docx)、服务建议书(service-proposal.docx)、dryrun 案例集
- `delivery/` — 交付材料:技术汇报(tech-report.pptx)、交付指导书(delivery-guide.docx)、实施计划模板(implementation-plan.xlsx)、客服交付指导书(customer-service-delivery-guide.docx)
- `repo-guide.md` — 代码仓库使用手册(模块说明、部署步骤)

### test-case/
测试集。
- `ut/` — 单元测试(pytest,覆盖 `agent/faq-retrieval` 的 retrieval_api 检索服务:models / search API / Retriever 逻辑 / rerank 客户端解析)
- `e2e/` — 端到端测试用例(手工,openJiuwen 工作流:无效附和/一轮检索/磕巴改写/意图分类/兜底大模型)
- `pytest.ini`、`requirements-dev.txt` — 测试配置与依赖

### scripts/
编译构建/部署脚本。
- `inference-deploy/` — 推理服务部署手册(昇腾 A2 服务器模型部署与维护)

### agent/
agent 代码及相关(工作流各组件)。
- `workflow/` — openJiuwen(AgentStudio)工作流导出 JSON
- `preprocess/` — 预处理:附和语句识别、去磕巴、query 改写、句子主干提取
- `faq-retrieval/` — FAQ 检索:retrieval_api(主检索服务 8080)、llm_rerank_server(rerank 服务)、opensearch 建索引脚本、离线跑批评测。FAQ 候选由 [`workshop/skills/faq-mining-pipeline`](../../../workshop/skills/faq-mining-pipeline/) 离线产出（通话记录→QA提取→聚类→分类入FAQ）
- `kb-retrieval/` — 非结构化知识库检索(Milvus:文档解析/建索引/检索 demo)
- `intent-recognition/` — 意图识别与问题改写 prompt
- `ops-tools/` — 运营工具:中文 query 聚类、DS-R1 话术思路提取
- `fastapi-logging/` — FastAPI 服务化:结构化日志埋点、OpenSearch 日志索引管理
- `sentence-completeness/` — 句子完整性判断(设计文档,实现待落地)
- `query-rewrite/` — Query 改写(占位,逻辑见 preprocess)

### skill/
预留扩展位(skill 插件)。当前 Skill 由 `workshop/skills/` 提供，不在此目录内重复：
- FAQ 挖掘流水线见 [`workshop/skills/faq-mining-pipeline`](../../../workshop/skills/faq-mining-pipeline/)（离线产 FAQ 库，供 faq-retrieval 入库）

### mcp/
可选。预留扩展位(MCP 服务)。

## 快速验证

单元测试(retrieval_api 检索服务):
```
cd marketing-assistant
python -m pytest test-case/ut -v
```
依赖:pytest、httpx、pydantic、opensearchpy、requests、numpy(见 `test-case/requirements-dev.txt` + 各模块 requirements)。

E2E(手工,见 `test-case/e2e/E2E_TEST_CASES.md`):需先部署 openJiuwen + retrieval_api,按文档步骤在 Studio 执行。

## 工作流链路(业务)

```
客户输入(query + history)
  → preprocess(附和/磕巴过滤)
  → 选择器:无效附和 → 无效回复;有效 → faq-retrieval(/search)
  → 无结果 → query-rewrite(LLM) → 二轮检索
  → intent-recognition(LLM 分类) → 兜底大模型生成话术
```
