# marketing-assistant — 营销助手 Agent

| 中文名称 | 营销助手 Agent          |
| ---- | ------------------- |
| 英文名称 | marketing-assistant |

坐席智能营销助手 **组件库与工作流资产**：含 FAQ 检索服务、预处理、意图识别、KB 检索 demo 及 openJiuwen 工作流导出；与 workshop `faq-mining-pipeline` 配合完成离线 FAQ 产库与在线检索闭环。

## 基本功能

- **FAQ 检索**（`faq-retrieval/retrieval_api/`）：OpenSearch + embedding + LLM rerank，`/search` API
- **预处理**（`preprocess/`）：附和识别、去磕巴、query 改写、句子主干提取
- **意图识别**（`intent-recognition/`）：分类与改写 prompt
- **KB 检索 demo**（`kb-retrieval/`）：Milvus 文档解析与检索
- **工作流**（`workflow/`）：AgentStudio 导出 JSON，串联检索→改写→兜底
- **运营工具**：中文聚类、DS-R1 话术思路提取

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 坐席话术推荐链路各节点实现 |
| 触发方式 | 工作流节点 HTTP 调用 / 独立启动 retrieval_api |
| 输入 | 客户 query、history、FAQ 索引 |
| 输出 | 检索候选、改写 query、意图标签、兜底话术 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 检索服务 | `faq-retrieval/retrieval_api/` | 在线 FAQ 检索 |
| workshop 精品真源 | `community/finance/workshop/skills/faq-mining-pipeline/` 等 | Skill/Tool 唯一源，本目录不维护副本 |
| 本目录引用声明 | `../skills/*.ref.yaml`、`../tools/*.ref.yaml` | 指向 workshop 资产 |
| 工作流资产 | `workflow/` | Studio 导入 |
| 模板文档 | `templates/` | 交付与营销材料 |
| 验收 | `../testcase/` | pytest UT + E2E 文档 |

## 目录结构

```
agent/
├── README.md
├── STRUCTURE.md          # 详细目录说明
├── workflow/             # openJiuwen 工作流 JSON
├── faq-retrieval/        # 检索 + rerank + OpenSearch 脚本
├── preprocess/           # 附和/磕巴/query 处理
├── intent-recognition/
├── kb-retrieval/
└── templates/            # 指导书与交付模板
```

## 快速开始

```bash
# 单元测试（retrieval_api）
cd community/finance/scenario/marketing-assistant
pip install -r testcase/requirements-dev.txt
python -m pytest testcase/ut -v

# FAQ 检索服务（需配置 .env，见 retrieval_api/.env.example）
cd agent/faq-retrieval/retrieval_api
uvicorn main:app --host 0.0.0.0 --port 8080
```

E2E：见 `testcase/e2e/E2E_TEST_CASES.md`（需部署 openJiuwen + retrieval_api）。

## Workshop 引用

| 角色 | 位置 |
|------|------|
| Skill | `community/finance/workshop/skills/faq-mining-pipeline/` |
| Tool | `community/finance/workshop/tools/faq-mining-pipeline/` |
| 场景声明 | `../skills/faq-mining-pipeline.ref.yaml`、`../tools/faq-mining-pipeline.ref.yaml` |

## 配置与安全

- 检索与 LLM 密钥见各模块 `.env.example`
- 通话语料与 FAQ 须脱敏；禁止提交生产索引凭据
