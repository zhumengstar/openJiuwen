# Vector Similarity Router 架构说明

## 1. 文档定位

本文描述 Vector Similarity Router 作为一种 Intent Router SPI 实现的架构设计，包括 Query 处理、Knowledge Service 调用、样本候选处理、Intent 聚合和置信度决策。

IntentAgent 的公共入口和系统边界见 [Intent Agent Developer L1 架构](./L1-architecture.md)；IntentRequest、IntentResult、Router SPI、Router Registry 和配置扩展点见 [Intent Agent Developer L2 架构](./L2-architecture.md)。本文只描述该 Router 的专属流程和配置，不将这些步骤定义为其他 Router 的公共能力。

## 2. Router 输入输出

Vector Similarity Router 通过 Intent Router SPI 接收：

```text
IntentRequest
├── query
├── context?
├── candidate_intents?
└── excluded_intents?
```

实现分为两个明确阶段：候选生成阶段根据标准意图 JSONL 和检索样本输出不可变的样本级 `SampleCandidate`；聚合决策阶段负责 Intent 聚合、置信度计算，并按照统一 IntentResult 契约返回 Gate、Loop 或 No Match 结果。

标准意图 JSONL 每行包含：

```jsonl
{"intent_name":"基金业务.咨询","intent_description":"用户咨询基金产品、规则或基础信息"}
{"intent_name":"基金业务.购买","intent_description":"用户希望购买或申购基金产品"}
```

标准意图 JSONL 是 Router 可返回标签的权威集合。Knowledge Service 返回的样本如果无法映射到其中的完整 `intent_name`，不能进入最终候选。

## 3. 处理流程

```mermaid
flowchart LR
    REQUEST["IntentRequest"] --> CONTEXT{"Context 是否为空"}
    CONTEXT -->|是| ORIGINAL["使用原始 Query"]
    CONTEXT -->|否| REWRITE["Query Rewrite"]
    ORIGINAL --> RETRIEVAL["Knowledge Service Retrieval"]
    REWRITE --> RETRIEVAL
    RETRIEVAL --> MERGE["多路候选融合与去重"]
    MERGE --> FILTER["标准 Intent 与请求范围过滤"]
    FILTER --> ENABLED{"是否启用 Reranker"}
    ENABLED -->|否| AGGREGATE["Intent 聚合"]
    ENABLED -->|是| RERANK["Knowledge Service Reranker"]
    RERANK --> CANDIDATES["SampleCandidate"]
    ENABLED -->|否| CANDIDATES
    CANDIDATES --> AGGREGATE
    AGGREGATE --> CONFIDENCE["置信度与区分度"]
    CONFIDENCE --> RESULT["IntentResult"]
```

处理语义如下：

1. `context` 为空时，使用原始 `query` 检索；
2. `context` 非空时，必须先将当前表达改写为可独立检索的 Query；
3. 通过用户提供的 Retrieval 接口执行一个或多个检索路径；
4. 合并、去重检索结果，并使用标准意图和请求范围过滤；
5. Reranker 未配置或未启用时，融合后的召回结果直接进入 Intent 聚合；
6. Reranker 已启用时，通过用户提供的 Reranker 接口重新排序候选；
7. 按完整 `intent_name` 将样本级候选聚合为 Intent 级候选；
8. 计算 Intent 置信度与候选区分度，并按照模式和该 Router 的专属阈值配置形成 Gate、Loop 或 No Match 结果。

## 4. Query Rewrite

Router 必须保留原始 `query` 作为本次处理输入。

| Context 状态 | 处理方式 |
|---|---|
| 未提供或为空 | 直接使用原始 `query` |
| 非空 | 必须执行 Query Rewrite，使用改写后的 Query 检索 |

“Context 非空时必须执行 Query Rewrite”是该 Router 的固定行为。Query Rewrite 使用的模型配置和 Prompt 是 Router Schema 开放的配置项，Developer 可以生成和优化这些配置；改写算法实现仍由预置 Router 实现提供。

配置示例：

```yaml
query_rewrite:
  model_client:
    client_provider: __YOUR_LLM_PROVIDER__
    api_base: __YOUR_BASE_URL__
    api_key: __YOUR_API_KEY__
    timeout: 60
    verify_ssl: true
    ssl_cert: /path/to/cert.pem
  model_request:
    model: __YOUR_MODEL_ID__
  prompt: |
    结合上下文，将当前 Query 改写为可独立检索的表达。
    上下文：{{context}}
    当前 Query：{{query}}
```

模型配置直接映射 agent-core 的 `ModelClientConfig` 和 `ModelRequestConfig`：

- `model_client.client_provider` 当前只允许 `OpenAI`、`DeepSeek`、`DashScope`、`SiliconFlow`、`Anthropic`、`OpenRouter`；不接受自定义 Provider；
- `model_client.api_base`、`model_client.api_key` 和 `model_client.timeout` 分别对应服务地址、凭据和调用超时；`api_key` 必须使用环境变量占位符；
- `model_client.verify_ssl` 必须显式配置；为 `true` 时必须同时提供 `ssl_cert`，证书路径可使用环境变量占位符；
- `model_request.model` 指定模型名称，可以使用环境变量占位符；
- `prompt` 的输入变量及占位符格式由 Schema 和 Runtime 契约共同定义，至少能够引用当前 Query 和 Context。

Developer 校验 Provider 白名单、字段约束和环境变量占位符格式，但不读取真实凭据。目标 IntentAgent 启动时若 Provider 不受支持、模型配置无效或缺少必需环境变量，属于 `INVALID_CONFIG`。运行中模型调用超时或失败属于技术错误，由 Core 返回 IntentError，不得使用原始 Query 继续检索。

Context 非空但改写失败时，不生成 IntentResult，由 Core 返回 `status: ERROR`；不能继续使用未改写 Query 检索，也不能将失败返回为 Loop 或 No Match。

## 5. Knowledge Service

Knowledge Service 是用户提供的外部服务。Router 只通过配置中的接口和 Header 调用它，不管理服务实例，也不定义其内部模型、数据库、索引或部署。

Knowledge Service 提供两个调用接口：

| 接口 | 是否必需 | 功能 |
|---|---|---|
| Retrieval | 必需 | 根据 Query 和多路召回参数返回样本候选 |
| Reranker | 可选 | 对 Retrieval 候选重新排序并截断 |

配置结构示例：

```yaml
knowledge_service:
  headers:
    Content-Type: application/json
    Authorization: "Bearer ${KNOWLEDGE_TOKEN}"

  retrieval:
    endpoint: https://knowledge.example.com/retrieve
    routes:
      - name: semantic
        top_k: 20
      - name: keyword
        top_k: 10
    max_candidates: 30

  reranker:
    enabled: true
    endpoint: https://knowledge.example.com/rerank
    input_limit: 30
    output_limit: 10
```

配置只允许描述：

- Retrieval 和 Reranker 的调用 endpoint；
- 调用所需 Header；
- Retrieval route 和每路 `top_k`；
- Retrieval 最大候选数量；
- 是否启用 Reranker；
- Reranker 输入和输出候选数量。

不提供以下配置：

- `knowledge_service_ref` 或本地服务实例；
- Knowledge Base ID；
- Embedding 或 Reranker 模型；
- 数据库、索引和存储结构；
- 服务发现和部署信息；
- Knowledge Service 内部算法参数。

具体可配置字段、类型、必填性和范围以该 Router 的版本化配置 Schema 为准。Knowledge Service 的模型限制不影响 Query Rewrite 模型配置。

Header 敏感值的占位符语法由 `vector_similarity` Router Schema 定义：只允许 `${ENV_NAME}`，其中变量名必须匹配 `[A-Z_][A-Z0-9_]*`。Developer 只写入并校验占位符，不负责接收或保存真实值；目标运行环境在启动时展开环境变量。缺少必需环境变量时以 `INVALID_CONFIG` 失败，不得以未认证请求继续调用，也不得返回 `NO_MATCH`。

endpoint 不属于敏感值占位符，但如果其变更受部署策略限制，仍只能使用用户明确提供且 Schema 允许的值。

## 6. Retrieval 与 Reranker 结果处理

Retrieval 返回的每条样本候选至少需要能够表达：

```text
intent_name
sample content
retrieval score
retrieval route
```

Router 对多路结果执行：

- 候选合并；
- 相同样本去重；
- 标准意图目录过滤；
- `candidate_intents` 范围过滤；
- `excluded_intents` 排除过滤；
- 候选数量限制。

Reranker 接收 Query 和经过融合过滤、按 Intent 保留最高分样例的候选，并返回重新排序的候选。v0.1.1 的请求契约为：

```json
{
  "query": "我想买基金",
  "candidates": [
    {
      "sample_id": "sample-001",
      "intent_name": "基金业务.购买",
      "intent_description": "用户希望购买或申购基金产品",
      "content": "想申购一只基金",
      "score": 0.91,
      "route": "semantic"
    }
  ],
  "output_limit": 10
}
```

其中，`intent_description` 来自本次运行使用的标准 Intent 目录，是判断业务边界的权威定义；`content` 保持为当前 Query 对应的最高分知识样例，用作 few-shot 证据；`score` 是检索相关度，只作为弱证据。三者不能互相替代，也不能把目录定义拼接进 `content`。启用 Reranker 的服务必须支持本契约；采用严格字段校验的既有服务需要与 v0.1.1 Router 同步升级。

Reranker 成功响应的契约为：

```json
{"candidate_ids":["sample-001"]}
```

`candidate_ids` 必须引用本次请求中的 `sample_id`，不得重复，数量不得超过 `output_limit`。

Reranker 的失败语义固定为：

| 配置状态 | 行为 |
|---|---|
| 未配置或 `enabled: false` | 使用融合后的 Retrieval 结果 |
| `enabled: true` 且调用成功 | 使用 Reranker 结果 |
| `enabled: true` 但调用失败 | 不生成 IntentResult，由 Core 返回 `status: ERROR` |

当前不提供可调整的 `failure_policy`，也不在 Reranker 调用失败时回退为 Retrieval 结果。

## 7. Intent 聚合与结果

Knowledge Service 返回的是样本级候选，Router 最终返回的是标准 Intent。

Router 按完整 `intent_name` 聚合样本证据，并需要避免某个 Intent 仅因样本数量更多而自然获得更高最终分数。聚合后形成：

```text
Intent candidate
├── intent_name
├── intent_description
├── confidence
└── supporting samples
```

`confidence` 的范围为 0 到 1，表示当前 Intent 可以被采用的可信程度。Router 可以同时使用 Top1 confidence 和 Top1/Top2 区分度判断是否存在唯一 Intent。

模式行为遵循 IntentAgent 公共结果契约，但阈值和候选数量是 `vector_similarity` 的 Router 专属配置：

```yaml
router:
  type: vector_similarity
  config:
    confidence:
      gate_threshold: 0.85
      margin_threshold: 0.10
    loop:
      candidate_limit: 3
```

| 模式 | 结果 |
|---|---|
| Gate | 无有效候选时返回 `NO_MATCH`；有候选时，未配置 Gate 阈值则返回 Top1，配置阈值后满足条件返回 Gate，否则返回 `NO_MATCH` |
| Loop | 有有效候选时返回 `LOOP`，无有效候选时返回 `NO_MATCH` |
| Gate + Loop | 有唯一可采用 Intent 时返回 `GATE`；有候选但不能唯一确定时返回 `LOOP`；无有效候选时返回 `NO_MATCH` |

原因码属于 `vector_similarity` Router 的专属结果契约：显式 Loop 模式使用 `LOOP_MODE_REQUESTED`；Gate + Loop 因置信度或区分度不足进入 Loop 时分别使用 `LOW_CONFIDENCE` 或 `LOW_MARGIN`；无有效候选使用 `NO_VALID_CANDIDATE`；Gate 候选未满足已配置条件使用 `BELOW_GATE_THRESHOLD`。这些值通过公共 `IntentResult.reason` 字段返回，但不构成所有 Router 必须实现的全局枚举。同时存在多个阻断条件时，本 Router 按版本化设计声明的固定优先级选择一个主原因。

`NO_MATCH` 表示 Router 正常完成但没有有效候选，或 Gate 模式下候选未满足已配置阈值；此时 `intents` 必须为空。配置或引用无效映射为 `INVALID_CONFIG`，超时映射为 `ROUTER_TIMEOUT`，其他 Query Rewrite、Retrieval 或 Reranker 技术失败映射为 `ROUTER_EXECUTION_FAILED`，不符合契约的 Router 输出映射为 `INVALID_ROUTER_RESPONSE`；这些情况不生成 IntentResult，由 Core 返回 `status: ERROR`。

## 8. 配置与 Developer 的关系

Vector Similarity Router 必须在 Router Registry 中提供：

- Router Descriptor；
- 版本化配置 Schema；
- 默认配置模板；
- Router SPI 实现；
- 实现所需依赖和验证入口。

Intent Agent Developer 在用户选定该 Router 后：

1. 读取该 Router 的 Schema 和模板；
2. 确认 Query Rewrite 模型客户端、模型名称和 Prompt 配置；
3. 要求用户提供 Retrieval 接口和 Header；
4. 在启用 Reranker 时要求用户提供 Reranker 接口和 Header；
5. 只生成 Schema 允许的配置；
6. 从预置工程组装公共 IntentAgent 代码和该 Router 实现；
7. 不修改 Router 源码、Schema 或外部 Knowledge Service。

## 9. 实现位置与阶段边界

可发现的 Router 包位于 `src/intent-agent-developer/intent_agent/routers/vector_similarity/`：

- `router-descriptor.yaml`、`config.schema.json` 和 `config.template.yaml` 定义版本化配置契约；
- `implementation/contracts.py` 定义不可变配置和 `SampleCandidate`；
- `implementation/clients.py` 定义 Query Rewrite 与 Knowledge Service 注入协议，提供基于 openJiuwen `Model` 的 Query Rewrite 适配器和标准库 JSON HTTP Knowledge Service 适配器；
- `implementation/workflow.py` 只执行 Query Rewrite、Retrieval、融合过滤和可选 Reranker。

该工作流不创建 `IntentResult`。无 Context 时直接使用原始 Query；有 Context 时改写失败立即作为技术错误结束。Retrieval 与启用后的 Reranker 超时保留为 `TimeoutError`，其他不可用响应映射为不包含敏感下游细节的 `VectorWorkflowError`。启用 Reranker 后不存在 Retrieval 结果回退。

聚合决策组件只消费候选生成组件返回的 `SampleCandidate`，实现样本到 Intent 的聚合、置信度与最终路由决策；此边界避免把最终决策提前耦合到外部服务调用流程。

## 10. 聚合与最终决策

`implementation/decision.py` 以完整 `intent_name` 聚合样本，并按 `sample_id` 再次防御性去重。每个 Intent 只保留 `evidence_limit_per_intent` 条最高分证据，Intent 排名使用最佳证据而不是证据求和，因此增加同一 Intent 的样本数量不会自然抬高最终分。

任意有限原始分数通过固定 Logistic 函数映射到 `[0, 1]` 置信度；该映射避免把外部服务的任意量纲直接作为公共置信度。候选按置信度降序、完整 Intent 名升序稳定排序。

`VectorIntentDecisionEngine` 的决策顺序固定为：

1. 空候选在所有模式下返回 `NO_MATCH / NO_VALID_CANDIDATE`；
2. 显式 Loop 返回有限候选和 `LOOP_MODE_REQUESTED`；
3. Gate 在未配置阈值时采用 Top1，配置后同时检查置信度和区分度，失败返回 `BELOW_GATE_THRESHOLD`；
4. Gate+Loop 先检查置信度并返回 `LOW_CONFIDENCE`，再检查 Top1/Top2 区分度并返回 `LOW_MARGIN`，两者通过后返回 Gate。

`implementation/router_impl.py` 的 `VectorSimilarityRouter` 实现 L2 定义的 Router SPI：先生成样本候选，再执行本节聚合和决策。配置错误映射为 `RouterConfigurationError`，Query Rewrite、Retrieval 或 Reranker 的技术失败继续抛给 Core，绝不转换为 Loop 或 No Match。
