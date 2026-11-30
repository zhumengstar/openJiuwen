# agentcore-ext-studio-dsl-multiagent-demo — 差旅助手多 Agent Demo

演示 **studio-dsl 多 Agent 控制器运行时（FEAT-031 §5，`com.openjiuwen.studio.dsl.controller` + `multiagent`）运行在 java-runtime 上**：一个 Spring Boot 服务把「差旅助手」`HierarchicalAgentGroup` 通过 `JiuwenCoreAgentHandler` 桥接到 `agent-service-app`，并经 `/a2a/` 端点对外暴露（openjiuwen A2A 变体 `SendMessage` / `SendStreamingMessage`）。

**完整真实的多 Agent**：主成员是 `ControllerMemberAgent`（LLM 意图识别 → 本地工作流 / 子 Agent 转交，含参数追问、中断恢复、防环兜底），两个专业子 Agent 真实调用 LLM 对话，处理不了的请求退回主控制器重新识别。**配置 `LLM_API_KEY` 环境变量即真实 GLM / OpenAI 兼容调用；不配置自动降级为脚本化分类 + 固定话术（离线可跑，e2e 断言可靠）**。

## 架构

```
A2A 请求 (SendMessage / SendStreamingMessage)
        │ POST /a2a/
        ▼
agent-service-app（A2A JSON-RPC 编排器，handler: agentcore）
        │
        ▼
JiuwenCoreAgentHandler ──反射 invoke/stream(Object, AgentSessionApi)──▶ ResumingAdapter
        │                                                                    │
        │                                                                    ▼
        │                                                  HierarchicalAgentGroup
        │                                                   ├── travel-main（ControllerMemberAgent：
        │                                                   │      LLM 意图识别 → 工作流/子 Agent 转交、
        │                                                   │      参数追问、中断恢复、防环兜底）
        │                                                   │      ├─ greeting → wf-assist（通用咨询）
        │                                                   │      ├─ 分类4   → wf-hotel-booking
        │                                                   │      │           （questioner 追问 → 中断/恢复）
        │                                                   │      ├─ 分类5   → flight-query（机票查询子 Agent）
        │                                                   │      └─ 分类6   → trip-change（退改签子 Agent）
        │                                                   └── 子 Agent 域外黑名单 → 14000 退回 travel-main
```

ResumingAdapter（桥接关键）：
- 每次请求前：组已停则 `start()` 或 `start(保存的中断状态)` 恢复；
- 每次请求后：任务完成清理状态；中断则按 conversationId 保存 `AgentGroupState`（`GroupStateStore`）；
- 调组的三参 `astream(inputs, session, kwargs)`，kwargs 顶层注入 `runtime_context`（`conversation_id` + `agent_workflow_context`）——防环 `force_default_workflow` 与控制器 `agent_workflow_context` 解析的注入点。

意图分类表（分类编号与 `TravelAssistantGroupFactory` 组装顺序强一致，`LlmSupport` 降级分类器同序）：

| 分类 | 路由 | 说明 |
|---|---|---|
| 分类1 | defaultWorkflow `wf-default` | 意图不明 / 防环兜底 |
| 分类2 | globalIntent `greeting` → `wf-assist` | 打招呼、自我介绍 |
| 分类3 | `wf-assist` | 通用出行咨询（FlowLlmNode 真实 LLM / 降级话术） |
| 分类4 | `wf-hotel-booking` | 酒店预订：questioner 追问入住日期/晚数 → 中断 → 恢复 |
| 分类5 | child `flight-query` | 机票查询（子 Agent 真实 LLM 对话） |
| 分类6 | child `trip-change` | 退改签（子 Agent 真实 LLM 对话） |

帧协议（`StreamCode`）：9000 START / 7000 intermediate / 1206+5000 message 成对 / 12000 resume / 14000 handoff（组内消费，不 yield）/ 15000 interrupt（组内保存状态，不 yield）/ 10000 FINISH / -1 ERROR。

## LLM 配置（密钥绝不进代码）

真实值只从环境变量读取（demo 目录下的 `.env` 会被 e2e 脚本自动加载，且已被根 `.gitignore` 忽略）：

| 变量 | 说明 | 默认 |
|---|---|---|
| `LLM_API_KEY` | 必填（有值才启用真实 LLM） | — |
| `LLM_API_BASE` 或 `LLM_BASE_URL` | OpenAI 兼容端点 | `https://open.bigmodel.cn/api/coding/paas/v4` |
| `LLM_MODEL_NAME` 或 `LLM_MODEL` | 模型名 | `glm-5.2` |
| `LLM_MODEL_TYPE` | 客户端 provider | `OpenAI` |

无 `LLM_API_KEY` 时：意图识别走 `LlmSupport` 关键词分类器（输出同样的 `{"class":"分类N"}` JSON），工作流用 `FlowMessageNode` 固定话术（含 `【离线降级·脚本话术】` 标记），子 Agent 用脚本化短语——离线可跑、e2e 断言确定。

## 构建

前置：本地 m2 需具备 `agent-runtime-java:0.1.2` BOM、`agent-service-adapters-agentcore:0.1.2`、`agent-core-java:0.1.16`；本仓库依赖 `agent-core-ext-studio-dsl:0.1.1` 需先 install（**无需 install `agent-runtime-ext-java`**，本 demo 用的是外部 BOM 的 `agentcore` adapter）。

```bash
# 1. install studio-dsl（含 controller 包最新代码）
mvn -f common/agent-core-ext-java/pom.xml clean install -pl agent-core-ext-studio-dsl -am

# 2. 构建 demo（务必 clean：maven 增量编译会假绿，旧 class 可能掩盖编译错误）
mvn -f common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-multiagent-demo/pom.xml clean install
```

## 启动

```bash
# 默认端口 18190，可用 DEMO_PORT 覆盖
mvn -f common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-multiagent-demo/pom.xml spring-boot:run
# 或：java -jar common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-multiagent-demo/target/agentcore-ext-studio-dsl-multiagent-demo-0.1.2.jar
```

## 验证

### 端到端验收脚本（推荐）

```bash
# scripted 模式（无 key，离线确定性断言）
./common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-multiagent-demo/scripts/local-e2e.sh

# real 模式（自动加载 demo/.env 的 LLM 参数；复用已构建 jar 加速）
SKIP_BUILD=1 ./common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-multiagent-demo/scripts/local-e2e.sh
```

6 个场景：问候本地工作流 / 转交机票查询子 Agent / 酒店参数追问+中断恢复（两轮）/ 子 Agent 退回重路由（防环收敛）/ 流式+非流式双入口 / 无密钥降级标记（仅 scripted）。

### 手工 curl（流式，帧可见）

```bash
curl -N -X POST http://127.0.0.1:18190/a2a/ \
  -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
  -d '{"jsonrpc":"2.0","id":"2","method":"SendStreamingMessage","params":{"message":{"role":"ROLE_USER","contextId":"demo-2","parts":[{"text":"帮我查一下北京到上海的机票"}]}}}'
```

### 中断 / 恢复（两轮，同一 contextId）

第一轮（酒店预订工作流被追问挂起 → 中断保存状态）：

```bash
curl -N -X POST http://127.0.0.1:18190/a2a/ \
  -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
  -d '{"jsonrpc":"2.0","id":"3","method":"SendStreamingMessage","params":{"message":{"role":"ROLE_USER","contextId":"demo-3","parts":[{"text":"帮我订一间北京的酒店"}]}}}'
```

第二轮（同 contextId 恢复，注入入住信息完成预订）：

```bash
curl -N -X POST http://127.0.0.1:18190/a2a/ \
  -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
  -d '{"jsonrpc":"2.0","id":"4","method":"SendStreamingMessage","params":{"message":{"role":"ROLE_USER","contextId":"demo-3","parts":[{"text":"下周三入住，住两晚"}]}}}'
```

## 设计说明

| 文件 | 职责 |
|---|---|
| `TravelAssistantGroupFactory` | 组装组：`ControllerConfig`（workflows/globalIntents/defaultWorkflow/childAgentsMetadata）+ `WorkflowGraphControllerWorkflowExecutor(TravelWorkflowGraphs.assembler(useLlmNodes), session)` + `ControllerMemberAgent(new ControllerAgent(config, executor, LlmSupport.intentInvoker()))` + 2 子 Agent，懒加载 factory |
| `LlmSupport` | LLM 工厂：环境变量读密钥（绝不进代码）；`intentInvoker()` 真实分类或关键词降级分类；`chat()` 子 Agent 对话（失败兜底不抛）；`llmNodeConfigs()` 给 FlowLlmNode 的 configs |
| `TravelWorkflowGraphs` | 三条手写 core `Workflow` 图（wf-assist / wf-hotel-booking / wf-default，按 `WorkflowContext.workflowId` 分发），`FlowLlmNode`（有 key）或 `FlowMessageNode`（降级）双实现；hotel 图含 `FlowQuestionerNode` 参数追问（中断恢复时执行器把用户回复 seed 进交互输入） |
| `TravelChildAgent` | 子 Agent：域判定（黑名单命中 → 14000 退回 travel-main）→ 真实 LLM 对话或脚本话术 → 1000 答案帧 + 10000 FINISH；`getState/loadState` 演示状态承载 |
| `MultiAgentHandlerConfiguration` | `@Bean AgentHandler`：`JiuwenCoreAgentHandler(ResumingAdapter)`；`ResumingAdapter` 三参 `astream` + 顶层 `runtime_context` 注入（防环依赖），`ensureStarted`/`SavingIterator`/`saveStateAfterRun` 生命周期 |
| `GroupStateStore` | conversationId → `AgentGroupState` 内存存储（生产可改为持久化 `toDict()`，FEAT-003） |
| `scripts/local-e2e.sh` | 端到端验收：构建/启动/健康探测/6 场景 A2A 断言/日志断言/cleanup（模板：versatile-controller-handoff-demo） |

成员收到的 `message` 是控制代理的 dispatch map（不是裸输入）：用户输入在 `message.get("inputs")` 键。

## 已知注意点

1. **agent-core-java 0.1.16 jar 分叉**：`AgentGroupSessionApi`、`BaseTeam extends BaseGroup` 仅存在于 0.1.16 jar；git develop(0.1.14) 不兼容。demo 只使用 jar API，pom 显式 pin `agent-core-java.version=0.1.16`（控制器图执行器依赖 0.1.16-only API）。
2. **`StreamData` 构造器第一参是 int**：控制帧写 `StreamCode.XXX.getValue()`；普通帧用字面量 `1000`。
3. **反射契约**：`JiuwenCoreAgentHandler` 按 `invoke/stream(Object, AgentSessionApi)` 反射查找；覆写不能收窄签名为 `AgentGroupSessionApi`。
4. **组生命周期**：流 drain 完组自动 `stop()`——第二次请求必须 `start()`/`start(savedState)`（`ResumingAdapter` 处理）。
5. **A2A 请求格式**：openjiuwen 变体是 `SendMessage`/`SendStreamingMessage`（非标准 `messages/send`），`ROLE_USER` + `[{text}]`，响应在 `result.task`。
6. **mvn 必须 clean 构建**（增量编译假绿）。
7. **防环依赖顶层 `runtime_context` 注入**：`ResumingAdapter` 的三参 astream 是硬依赖，否则 `force_default_workflow` 静默跳过 → 退化为 max-calls ERROR 帧。
8. **分类编号与降级分类器强耦合**：`TravelAssistantGroupFactory` 组装顺序（globalIntents → workflows → children）一变，`LlmSupport.scriptedClassify` 编号需同步。
9. **FlowLlmNode 无 key 必炸**（`StudioModelConfigs.resolveClient` 抛 `IllegalStateException`）：无 key 分支必须走 `FlowMessageNode`，绝不在 `FlowLlmNode` 里放空 key（`LlmSupport.hasLlm()` 分派）。
10. **测试确定性**：单元/集成测试强制脚本化分类器（`travel.demo.forceScripted` / 显式传 `scriptedClassifier()`），不依赖环境是否导出 `LLM_API_KEY`。
