# studio-dsl-ir-a2a-bridge-demo

FEAT-031 §4 + FEAT-002 示例：**查账 IR** 经 `agent-service-app` Spring Boot A2A 宿主对外提供服务。

```text
Studio IR (start → LLM → end)
  → StudioIrSdk.loadResult + in-memory model extension
  → StudioIrSdk.toWorkflowAgent
  → @Bean JiuwenCoreAgentHandler
  → agent-service-app（/a2a JSON-RPC、Agent Card、Query）
```

对齐 [`agent-a-deepagent-runtime`](../agentcore-ext-deepagent-remote-a2a-demo/agent-a-deepagent-runtime) /
[`balance-agent-runtime`](../bank-intent-routing-a2a-demo/balance-agent-runtime)：依赖 **`agent-service-app`**，
用 `@SpringBootApplication` + `@Bean AgentHandler` 挂 runtime。

与 [`studio-dsl-ir-runtime-demo`](../studio-dsl-ir-runtime-demo) 的区别：那个直接 `Workflow.invoke`；本 demo 走完整 FEAT-002 runtime 宿主。

## 安全

- 密钥只用环境变量 / `application.yml` 占位（`${LLM_API_KEY:}`），不入库。
- IR 里的 `api_key`/`api_base` 仅在进程内存 patch。

## 前置

1. `agent-core-ext-studio-dsl:0.1.2`、`agent-core-java:0.1.17`（本地 develop 快照，未发布）、`agent-runtime-java:0.1.4`
2. Java 17+
3. DeepSeek（或其它 OpenAI 兼容）API Key

```bash
mvn -f ../../agent-core-ext-java/pom.xml \
  -pl :agent-core-ext-studio-dsl -am install -DskipTests
```

## 运行（A2A 服务常驻）

```bash
cd common/example/studio-dsl-ir-a2a-bridge-demo

export LLM_API_KEY='你的key'
# 可选：不设则用 application.yml 默认值
# export LLM_BASE_URL='你的 OpenAI 兼容 Base URL'
# export LLM_MODEL='你的模型名'
# export LLM_PROVIDER='OpenAI'

./scripts/run.sh
# 默认端口 18310（可用 STUDIO_DSL_BRIDGE_PORT 覆盖）
```

### 1) 确认 Agent Card

```bash
# 填成服务实际地址，例如与 STUDIO_DSL_BRIDGE_PORT 对应的 host:port
export DEMO_BASE_URL='http://<host>:<port>'
curl -sS "${DEMO_BASE_URL}/.well-known/agent.json"
```

应看到 `name` / `skills`（含 `balance_inquiry`）以及指向本服务 `/a2a` 的 `url`。

### 2) 发查账请求（A2A 流式）

另开终端（同样先设 `DEMO_BASE_URL`）：

```bash
curl -sS -N --max-time 120 -X POST "${DEMO_BASE_URL}/a2a/" \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  --data-binary @- <<'JSON'
{
  "jsonrpc": "2.0",
  "id": "balance-1",
  "method": "SendStreamingMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "contextId": "balance-demo-1",
      "parts": [{"text": "请帮我查一下账户 6222****8899 的余额"}]
    }
  }
}
JSON
```

### 怎样算成功（A2A）

- SSE 状态：`TASK_STATE_SUBMITTED` → `TASK_STATE_WORKING` → `TASK_STATE_COMPLETED`
- 产物里出现「查账」或「余额」相关文本（例如 `查账结果：账户 … 当前余额为 ¥…`）
- 通常还有 `message_end` / `workflow_end` / `workflow_final`

## 进程内冒烟（断言后退出）

```bash
DEMO_SMOKE=true ./scripts/run.sh
# 或指定问句：
DEMO_SMOKE=true LLM_QUERY='请帮我查一下账户 6222****8899 的余额' ./scripts/run.sh
```

流程：`ApplicationReady` 上只做 Handler 断言 → `main` 在 `SpringApplication.run` **返回之后**再
`AgentHandler.stop()` + `OpenJiuwenExecutors.shutdownAll()` + `SpringApplication.exit`
（避免在事件回调里关 context 触发 `has been closed already`；并关掉非 daemon 的
`workflow-stream` 线程以便进程自然结束）。`run.sh` 在冒烟时默认
`SPRING_MAIN_WEB_APPLICATION_TYPE=none`。

成功标志：`OK: balance-inquiry smoke via agent-service-app Handler succeeded`，随后进程退出（exit 0）。

## 多字段 Start 入参（`metadata.inputs`）

标准 A2A / Query 默认只把自然语言映射为顶层 `query`。若 IR Start 还声明了业务字段（如 `UNION_NO`），调用方应放在消息 metadata 的 `inputs` 袋中；本 demo 的 `StudioDslModelMappingHandler` 会在进 Runner 前合并进 inputs（**不覆盖** `query` / `conversation_id` / `messages` / `user_id` / `space_id` / `tenant_id` / `run_context`）。

```bash
curl -sS -N --max-time 120 -X POST "${DEMO_BASE_URL}/a2a/" \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  --data-binary @- <<'JSON'
{
  "jsonrpc": "2.0",
  "id": "multifield-1",
  "method": "SendStreamingMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "contextId": "balance-demo-mf-1",
      "metadata": {
        "inputs": {
          "UNION_NO": "U001"
        }
      },
      "parts": [{"text": "请帮我查一下账户余额"}]
    }
  }
}
JSON
```

无 `metadata.inputs` 时行为与改前一致（仅 `query`）。此能力落在本 demo Handler（包内 `ServeRequestInputsMerge`），**不修改** `agent-runtime-java` 基类，也不提前暴露 Ext 公共 API；纯 `new JiuwenCoreAgentHandler(...)` 路径仍只有 query。

## 与 §4 的关系

证明装配后的查账 IR 可被 **agent-service-app + JiuwenCoreAgentHandler**（本 demo 为 `StudioDslModelMappingHandler`）消费；装配保真仍以模块单测 / acceptance 为准。
