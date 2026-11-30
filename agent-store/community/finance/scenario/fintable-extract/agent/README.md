# fintable-extract — 财报目录提取 Agent

| 中文名称 | 财报目录提取引擎                       |
| ---- | ------------------------------ |
| 英文名称 | fintable-extract / doc_indexer |

PDF 财报目录树提取与章节表格抽取的核心引擎，供同场景 DryRun Web（端口 5100）调用。

## 基本功能

- 目录树提取：正则 + 可选 LLM 增强（`doc_indexer/toc_engine.py`）
- 混合模式：LLM 提结构 + 正则补页码，按标题相似度合并
- 深度 1–5 层可配；未配置 LLM 时降级纯正则；SHA-256 缓存复用
- `vector_store.py` 预留向量扩展；表格抽取能力主要在 `../dryrun/backend/`

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 财报分析 / 信审文档处理的解析引擎 |
| 触发方式 | 被 DryRun API 或脚本调用 |
| 输入 | PDF 路径；`use_llm`、`max_depth`、`force` 等 |
| 输出 | 目录 JSON 树（node_id、页码范围等） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/doc_indexer/`、`agent/vector_store.py` | 目录树解析（正则 + LLM 增强）、混合模式合并与缓存 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 解析逻辑为目录内自实现 |
| 验收 | `../testcase/{ut,e2e}/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── .env.example
├── vector_store.py
└── doc_indexer/
    ├── toc_engine.py
    ├── llm_client.py
    └── config.yaml
```

## 快速开始

优先通过 DryRun 联调：

```bash
cd community/finance/scenario/fintable-extract/dryrun
# 见 dryrun/README.md 启动说明（默认端口 5100）
```

引擎细节见 [`../README.md`](../README.md)、[`../dryrun/README.md`](../dryrun/README.md)。

## 配置与安全

- 模型配置仅放在 `.env`（参考 `.env.example`），禁止提交 API Key；未配置时自动降级为纯正则模式
- 目录解析参数（扫描页数、层级深度、节点 token 上限等）集中在 `doc_indexer/config.yaml`
- 上传的 PDF 与解析结果须脱敏，缓存按 PDF SHA-256 复用
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
