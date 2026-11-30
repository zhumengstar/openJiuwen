# concurrency-throttling-acceptance-demo

DFX-002（运行时任务级并发与限流）的验收示例。它是一个**单服务 SUT**：一个激活了
任务级准入控制（TaskAdmissionGate）与 per-Task Agent 实例管理的 agent-runtime，配合一套
**并发 driver + 确定性工具**驱动的验收测试，验证 DFX-002 的准入/限流、额度生命周期、
活跃任务查询、任务执行隔离，以及**并发场景下共享可变数据的线程安全**。

对应测试方案：`docs/develop/04-testplan/DFX-002-runtime-concurrency-and-throttling.md`
（F 功能 / T 线程安全 / P 压测三个用例族，本文与其一一对应）。

默认 Maven 构建仅编译 `acceptance-tests`，不启动 SUT。执行验收时使用 `run-acceptance.sh` / `.ps1`，或显式启用 `-Pexample-acceptance`；脚本已包含该 profile。

> ✅ **代码已合入**（runtime PR #165 / solution PR #360，2026-08-25）。DFX-002 实现代码
> （`TaskAdmissionControl` / `AgentInstanceManager` / `TaskQuotaTracker` / `AgentFactory` SPI /
> `A2aJsonRpcController` 准入检查 / `ActiveTaskController`）已合入上游。本 demo 已切换到
> per-Task 准入限流模式（`JiuwenCoreAgentExtHandler` + `ConcurrencyAgentFactory`），
> 全量 F/T/P 用例可跑。版本号未 bump，本地需源码 install 新代码（见 §6）。

---

## 1. 被测系统拓扑

```text
acceptance test driver (JDK HttpClient + ExecutorService 并发 worker)
  -> concurrency-agent-runtime (:18210)
       DeepAgent（确定性工具集 + mock LLM）
       任务级准入控制 TaskAdmissionGate（max-concurrent-tasks）
       per-Task Agent 实例管理（AgentFactory SPI + AgentInstanceManager）
       活跃任务查询 GET /v1/current_active_tasks
```

边界要求：

- test driver 只通过 SUT 的公开面（`/a2a` JSON-RPC、`/health`、`/v1/current_active_tasks`）观察系统。
- SUT 的 Agent 工具全部**确定性**（sleep / echo / 确认中断 / 抛异常），LLM 用 **mock 模式**（固定延迟 +
  按输入 token 确定性路由到工具），隔离真实 LLM 波动，保证并发断言可重复。

## 2. 与现有 concurrency demo 的区别

`agent-runtime-java/service/agent-service-demo/example/concurrency`（`agent-service-demo-concurrency`）
是**并发性能/稳定性压测** demo（验证 DeepAgent + Redis + A2A 在多会话并发下是否稳定、QPS/延迟指标）。
本 demo 是**并发准入/限流验收** demo，验证 DFX-002 的契约行为：

| 维度 | 现有 concurrency demo | 本 demo（DFX-002 验收） |
|------|----------------------|------------------------|
| 验证目标 | 并发稳定性、QPS/延迟 | 准入 503、额度生命周期、活跃任务查询、隔离、线程安全 |
| 核心组件 | Redis checkpoint、tool-call 池 | TaskAdmissionGate、AgentInstanceManager、TaskQuotaTracker |
| 断言对象 | successRate/qps/p50/p95 | 状态码 503、额度计数、active_tasks 快照、失败传播 |
| LLM | real（默认）或 mock | **mock（默认）**，确定性路由 |

两者手法可复用（mock LLM、并发 client、负载 harness），但验证契约不同，不互相替代。

## 3. Agent 设计（确定性工具集）

SUT 的 DeepAgent 装配 4 个确定性工具，每个工具对应一个明确触发 token，mock LLM 按输入 token
确定性选择工具（`temperature=0`）：

| 工具 | 触发 token | 行为 | 用于验证 |
|------|-----------|------|---------|
| `echo` | `echo:` | 立即返回原文 | 正常任务、额度释放（F-20/F-25） |
| `slow_task` | `slow:` | sleep 可配置时长（`demo.throttle.slow-ms`，默认 3000）后返回 | 占用额度、超限 503（F-10/F-11）、并发限流（P 系列） |
| `confirm_action` | `confirm:` | 触发确认型中断，等待用户输入 | INPUT_REQUIRED 释放额度 + 续传（F-21/F-23/F-24） |
| `fail_task` | `fail:` | 抛 RuntimeException | 任务失败后额度释放（F-22）、失败传播 |

工具实现纯 Java、无 Spring 依赖（对齐 OpenJiuwen SPEC 的 `agent/` 语义层），由
`ConcurrencyDemoAgentFactory`（HarnessFactory）创建 DeepAgent。并发控制激活后，该工厂改为实现
DFX-002 的 `AgentFactory` SPI，使每个任务持有独立 Agent 实例（per-Task 模式）。

## 4. 测试用例映射

### 4.1 功能验收场景（F 系列）

| 用例 ID | 场景 | 关键断言 |
|---------|------|---------|
| F-10 | 并发数达 max-concurrent-tasks 后新请求被拒 | 返回 503 + 结构化 error payload |
| F-11 | max-concurrent-tasks=-1 不限额 | 超额并发全部通过 |
| F-20 | 任务完成释放额度 | 完成后新请求可通过 |
| F-21 | INPUT_REQUIRED 任务驻留不占额度 | 驻留时新请求可通过 |
| F-22 | 任务失败（异常）释放额度 | 失败后新请求可通过 |
| F-23 | 中断续传恢复占用额度 | 续传任务重新占额度 |
| F-24 | 中断续传失败传播 | 续传阶段异常如实 FAILED |
| F-25 | 额度无泄漏长跑 | 顺序 N 轮后额度归零 |
| F-40 | 活跃任务快照结构正确 | tasks/currentActiveTasks/maxConcurrentTasks 字段齐全 |
| F-41 | 活跃任务快照随任务生命周期变化 | 任务开始/结束时快照增减 |
| F-42 | 无活跃任务时快照为空 | tasks=[]、currentActiveTasks=0 |
| F-43 | 快照不泄露敏感字段 | 不含 prompt/token 等 |
| F-50 | 不同 conversation_id 任务隔离 | 每任务独立 Agent 实例（per-Task） |
| F-51 | 同 conversation_id 串行复用 | 会话串行约束下复用实例 |
| F-52 | 任务间无状态串扰 | 慢任务不影响其他任务工具调用 |

### 4.2 线程安全场景（T 系列 + D 系列）

| 用例 ID | 场景 | 关键断言 |
|---------|------|---------|
| T-01 | 并发 Agent 创建（AgentFactory.create）线程安全 | 无 HashMap 损坏、无异常、实例互不串扰 |
| T-02 | TaskAdmissionControl 并发 tryAcquire/release 计数精确 | count 不超 max、不为负 |
| T-03 | AgentInstanceManager 并发 acquire/release | activeAgents 无泄漏 |
| T-04 | TaskQuotaTracker 并发 onTaskWorking/onTaskReleased | activeTasks 无残留 |
| D-1 | streaming 路径 acquired 标志时序（额度泄漏） | 流终结前异常时额度仍释放 |
| D-2 | count 与 activeTasks 快照一致性 | currentActiveTasks == tasks.size() |
| D-3 | currentTaskAgent ThreadLocal 跨线程 | per-Task Agent 不静默回退 singleton |
| D-4 | 现有 HashMap 写路径（ResourceMgr/ToolMgr）并发安全 | 并发创建不损坏内部状态 |

### 4.3 并发压测（P 系列）

| 用例 ID | 场景 | 关键断言 |
|---------|------|---------|
| P-01 | 固定并发 + 慢任务限流压测 | 503 数 == 提交数 - maxConcurrentTasks |
| P-02 | 高并发短任务额度无泄漏 | 结束后 currentActiveTasks == 0 |
| P-03 | 快照一致性压力 | 压测期间 snapshot 的 currentActiveTasks 恒 <= max |

## 5. 模块结构

```
concurrency-throttling-acceptance-demo/
├── pom.xml                          # 父 pom（modules + 版本属性）
├── concurrency-demo-common/         # 语义层：Agent 定义 + 4 确定性工具 + 中断 Rail + Agent 工厂
├── concurrency-agent-runtime/       # SUT：单服务 runtime（激活并发控制）
├── acceptance-tests/                # 验收测试（并发 driver + 断言 + mock LLM）
├── application-concurrency-example.yml
├── run-acceptance.sh / .ps1         # 一键构建 + 跑验收
└── README.md
```

## 6. 依赖版本

当前本地 Maven 仓库已 install 的版本（对齐 `agent-runtime-acceptance/docs/compatibility.md`）：

| artifact | 版本 | 说明 |
|----------|------|------|
| `com.openjiuwen:agent-core-java` | 0.1.14.post1 | DeepAgent 基础 |
| `com.openjiuwen:agent-service-app` / `agent-service-adapters-agentcore` | 0.1.1.post1 | agent-runtime base（含 spec 的 concurrency 包 + 准入检查） |
| `com.openjiuwen:agent-service-adapters-agentcore-ext` | 0.1.0 | agent-runtime ext（**含 DFX-002 并发控制实现**） |

> 版本号未随合入 bump，本地 Maven 仓库仍是旧 jar。跑本 demo 前需源码 install：
> ```bash
> # 1) base（agent-service-spec 的 concurrency 包 + A2aJsonRpcController 准入 + ActiveTaskController）
> cd agent-runtime-java && mvn install -DskipTests
> # 2) ext（TaskAdmissionControl / AgentInstanceManager / ConcurrencyAutoConfiguration）
> cd agent-solution/common/agent-runtime-ext-java \
>   && mvn install -pl agent-service-adapters/agent-service-adapters-agentcore-ext -am -DskipTests
> ```

## 7. 合入后的激活方式

DFX-002 已合入，本 demo 直接激活（无需渐进阶段）：

| 组件 | 装配方式 | 说明 |
|------|---------|------|
| `ConcurrencyAgentFactory`（`AgentFactory` SPI） | Application `@Bean` | per-Task 创建 `DeepAgent`（`create()` 用 ReentrantLock 串行化 + `ensureInitialized`） |
| `TaskAdmissionControl` / `TaskQuotaTracker` / `AgentInstanceManager` | `ConcurrencyAutoConfiguration` 自动装配 | 依赖 `AgentFactory` bean 存在 |
| 准入检查 | `A2aJsonRpcController` | 超限返回 HTTP 503 + error code -32603 |
| 活跃任务查询 | `ActiveTaskController` | `GET /v1/current_active_tasks` |

## 8. 已合入核对结果（实测签名）

> 以下为合入后**实际源码核实**的签名（对应测试文档 T/D 系列与测试代码断言）：

1. `com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory` — `Object create()` + `void destroy(Object agent)`
2. `com.openjiuwen.service.spec.concurrency.TaskAdmissionGate` — `tryAcquire()` / `release()` / `currentCount()` / `default limit()` / `shutdown()` / `reset()`
3. `com.openjiuwen.service.spec.concurrency.ActiveTaskQuery` — `ConcurrencyLoadSnapshot snapshot()`
4. `com.openjiuwen.service.spec.concurrency.ConcurrencyLoadSnapshot` — `getMaxConcurrentTasks()` / `getCurrentActiveTasks()` / `getTasks()`（`ActiveTaskInfo`: taskId/conversationId/status/startedAt）
5. `ConcurrencyProperties` — `@ConfigurationProperties("openjiuwen.service.concurrency")`，`maxConcurrentTasks`（默认 -1）
6. `ConcurrencyAutoConfiguration` — `TaskAdmissionControl`（@ConditionalOnMissingBean(TaskAdmissionGate)）+ `TaskQuotaTracker`（@ConditionalOnMissingBean(ActiveTaskQuery)）+ `AgentInstanceManager`（@ConditionalOnBean(AgentFactory)）
7. `A2aJsonRpcController.isAdmissionOverloaded()` — `limit() >= 0 && currentCount() >= limit()` → 503，body 为 `error.code=-32603`
8. `ActiveTaskController` — `GET /v1/current_active_tasks`，响应 `{maxConcurrentTasks, currentActiveTasks, tasks:[{taskId,conversationId,status,startedAt}]}`
9. `JiuwenCoreAgentExtHandler` — 继承 `JiuwenCoreAgentHandler`，构造器 `(Object agent)`；per-Task 经 `resolveTaskAgent → agentManager.acquire(conversationId)`，`currentTaskAgent` ThreadLocal 传递，`finally` 清理
