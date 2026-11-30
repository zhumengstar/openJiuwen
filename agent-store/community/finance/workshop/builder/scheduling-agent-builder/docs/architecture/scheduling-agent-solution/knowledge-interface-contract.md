# Scheduling Knowledge Interface Contract

## 1. 目的与边界

本契约定义 Scheduling Agent Solution 如何按当前任务检索人员、组织关系、业务术语和历史会议模式。Knowledge Service 是独立外部服务，不依赖 Builder、Agent Solution 或 openJiuwen；Solution 通过 openJiuwen Knowledge 扩展点接入。

Knowledge 只提供辅助理解上下文，不提供：

- 当前人员忙闲或实时日程事实；
- 身份凭据、权限授予或跨用户访问能力；
- 对用户本轮明确指令的覆盖；
- 对外部知识内容的构建、修正或写入。

## 2. Agent 能力面

Agent 只面对一个按需检索能力 `retrieve_scheduling_context`。不得把实体解析、画像列表、会议模式列表、按 ID 读取、BM25 或向量检索分别注册为模型 Tool。

模型可见输入：

```json
{
  "query": "和老板约一次项目沟通",
  "purpose": "ENTITY_RESOLUTION",
  "knowledge_types": ["person", "term", "relationship"],
  "top_k": 5
}
```

| 字段 | 约束 | 语义 |
| --- | --- | --- |
| `query` | 1～500 字符 | 由本轮任务和必要指代改写成的独立查询，不包含完整会话 |
| `purpose` | `AUTO`、`ENTITY_RESOLUTION`、`TASK_CONTEXT` | 告知服务如何调整召回权重和是否返回消歧结论 |
| `knowledge_types` | 可选类型集合 | 缩小知识域，不提供租户或用户作用域 |
| `top_k` | 1～20，默认 5 | 限制注入 Agent 上下文的结果数量 |

`tenant_id`、`user_id`、用途授权和下游凭据来自可信 Runtime/AgentSession，通过服务调用上下文传递，禁止模型填写。

## 3. 服务接口

```http
POST /api/v1/knowledge/retrieve
X-Tenant-Id: <trusted tenant>
X-User-Id: <trusted user>
```

服务响应遵循统一 Envelope：

```json
{
  "code": "SUCCESS",
  "message": "Knowledge retrieved",
  "request_id": "knowledge-...",
  "data": {
    "query": "老板",
    "purpose": "ENTITY_RESOLUTION",
    "results": [],
    "count": 0,
    "resolution": {
      "expression": "老板",
      "status": "RESOLVED",
      "selected_id": "employee-a",
      "reason": "UNIQUE_EXACT_ALIAS",
      "candidates": []
    },
    "retrieval_mode": "HYBRID",
    "active_channels": ["exact", "sparse", "structured", "semantic"],
    "degraded_channels": []
  }
}
```

结果项至少包含：

```json
{
  "knowledge_id": "person:employee-a",
  "type": "person",
  "text": "员工甲是员工乙的直属上级",
  "payload": {"person_id": "employee-a", "display_name": "员工甲"},
  "relevance_score": 1.0,
  "confidence": 1.0,
  "authority": "authoritative",
  "source": {},
  "valid_at": "2026-08-14T00:00:00+08:00",
  "matched_by": ["exact", "structured"],
  "matched_fields": ["exact:aliases", "relationship_endpoint"]
}
```

`relevance_score` 只在一次查询内用于排序；`confidence` 表示知识内容可信度，两者不得混用。

## 4. 混合检索要求

服务至少支持以下独立召回通道：

| 通道 | 主要用途 | 要求 |
| --- | --- | --- |
| 精确别名 | 人名、称谓、项目简称、会议别名 | 使用结构化 alias 索引，规范名称和唯一别名优先 |
| 稀疏检索 | 关键词、缩写、名称和编号 | 使用 BM25 或等价方法，别名/标题/正文分字段加权 |
| 语义检索 | 同义改写和无关键词重叠表达 | 使用可配置多语言 embedding；未启用时必须显式降级 |
| 结构关系 | 上下级、协作关系、人员到会议模式关联 | 查询已建模关系边，不能依靠文本相似度猜测关系 |

各通道原始分数不可直接相加。候选先使用加权 RRF 或等价的基于排名融合算法合并，再进行领域重排。权威性、置信度和时效性只用于同相关度候选的证据排序或过滤。

服务不得用词法相似度填充 semantic 通道。Embedding 未配置或调用失败时继续执行其他通道，返回 `HYBRID_DEGRADED` 和 `degraded_channels=["semantic"]`。

## 5. 消歧语义

当 `purpose=ENTITY_RESOLUTION` 时返回：

- `RESOLVED`：存在唯一精确名称/别名，或唯一权威结构关系；
- `AMBIGUOUS`：存在多个精确候选，或只有一个/多个模糊候选；
- `NOT_FOUND`：没有可解释为目标实体的候选。

不得以“检索结果数量等于 1”直接判断 `RESOLVED`。`AMBIGUOUS` 时 Agent 必须向用户澄清。

## 6. 数据与索引约束

- 人员、术语和会议模式的名称/别名必须保存为结构字段，搜索文档由索引流程生成；
- 关系必须保存 `subject_id`、`relation`、`object_id`，不得只保留自然语言描述；
- 统计知识必须携带统计窗口、样本量、置信度和更新时间；
- 可失效知识应提供 `effective_from`、`effective_to`，服务在召回前执行有效性过滤；
- Embedding 索引必须记录模型和内容版本，模型或生成文本改变后重建；
- 所有索引和查询均按可信租户、用户及用途隔离。

## 7. Solution 适配

Solution 实现 `SchedulingKnowledgeBase`，适配 openJiuwen：

```python
async def retrieve(
    query: str,
    config: RetrievalConfig,
    **kwargs,
) -> list[RetrievalResult]:
    ...
```

适配器负责可信身份注入、HTTP 调用、错误映射、结果裁剪和 `RetrievalResult` 转换，不负责重新计算 BM25、向量或图检索。当前 ReActAgent 若不能自动按需调用 KnowledgeBase，则由单一 `retrieve_scheduling_context` Tool 调用该适配器。

Knowledge 不可用时，信息明确的个人日程操作仍可继续；涉及组织关系、别名或业务语义时应澄清。Knowledge 返回的任何内容都不能替代 Schedule Tool 或协作讨论对当前事实的查询。

## 8. 模型配置

Knowledge Service 的 Embedding endpoint、model、API key、超时等模型调用参数从服务根目录 `.env` 读取。仓库提交 `.env.example`，真实 `.env` 必须忽略；部署环境中的同名进程变量优先于 `.env`。

Solution 自身的 LLM、Embedding 和 Reranker 采用相同约定。模型配置不得进入 Prompt、Skill、Knowledge 内容、AgentSession、Checkpoint、Trace 或测试快照。Embedding 提供方会接收待向量化知识文本，配置时必须同时满足租户数据处理和最小披露要求。
