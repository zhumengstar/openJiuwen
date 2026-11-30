# Loop Forest Suite 使用与架构指南

Loop Forest Suite 是 `agent-core-ext-react-rails` 提供的一组可组合 Agent 能力。它把实验 Agent
`common/agents/loop-forest` 中经过验证的分叉探索、轨迹森林、写入约束、预算治理、目标重锚、上下文治理、
确定性验证收敛、搜索和续跑机制，从具体 Agent 的初始化代码中剥离出来，以一个可安装套件的形式复用。

本文档只归档在代码仓库中，不作为运行时资源打入 JAR。套件实现位于
`com.openjiuwen.agents.reactrails.loopforest` 包，类和 prompt 资源随
`agent-core-ext-react-rails` JAR 发布。

## 1. 为什么需要 Loop Forest

普通 ReAct Agent 通常只有一条线性的 reason-act 轨迹。面对深度研究、复杂工件生成、长上下文或存在大量
错误方向的任务时，这条轨迹容易出现几类问题：

- 单一路径过早承诺，缺少并行探索不同假设或资料方向的能力；
- 子任务虽然执行了，但缺少父子关系、贡献、状态和回滚锚点等结构化记录；
- 模型可能写入契约外字段，或者在证据不足时污染最终工件；
- 分叉数量、并发宽度和 token 消耗没有统一硬边界；
- 长任务中目标逐渐漂移，遇到已知死胡同时仍在原路径反复尝试；
- 工具结果持续累积，最终挤压系统提示、用户目标和最近有效上下文；
- 模型输出一句过渡性文本后，被框架误认为已经完成任务；
- 搜索、分叉、治理和观测能力散落在某个 Agent 构造器中，其他 Agent 难以复用。

Loop Forest 的核心思想是：把一次复杂任务看成“受约束的探索森林”，而不是一条不可回头的对话链。主 Agent
负责规划、调度和综合，子 Agent 负责探索局部目标；每次探索形成可寻址的分支，rail 在生命周期钩子中负责约束、
纠偏和资源治理，最终由宿主按照业务规则完成选择和交付。

## 2. 套件的架构思想

### 2.1 能力安装，而不是继承某个 Agent

`LoopForestSuite` 不要求业务 Agent 继承 `LoopForestAgent`，也不接管模型配置、会话或调用入口。调用方先创建
自己的 `BaseAgent`，再执行一次 `install(agent)`：

```text
业务 Agent / ReActAgent / 其他 BaseAgent 宿主
                    |
                    | install
                    v
            +-------------------+
            |  LoopForestSuite  |  统一装配入口
            +-------------------+
              |       |       |
              v       v       v
          tools     rails    state handles
        search/fork  治理层   forest/telemetry
              |       |       |
              +-------+-------+
                      |
                      v
              原宿主 invoke 生命周期
```

这种组合式设计有三个直接收益：

1. 业务 Agent 保持自己的类型、模型、工具和调用协议，只增加需要的能力；
2. loop-forest 核心机制只依赖 `BaseAgent` 和少量 SPI，不反向依赖实验 Agent；
3. 实验 Agent 本身也通过同一个 suite 装配，避免“示例实现”和“可复用实现”长期漂移。

### 2.2 用 SPI 隔离子 Agent 的具体实现

套件通过函数式接口 `SubAgentExecutor` 表达分支执行：

```java
(userInput, subGoal) -> runYourSubAgent(userInput, subGoal)
```

套件不要求子 Agent 属于某个具体框架，也不关心它使用何种模型、会话、工具或提示词。现有 Agent、远程 Agent、
工作流甚至确定性服务都可以适配成这个二参数函数。`ForkOrchestrator` 只负责在执行前后补上森林语义和结果记账。

### 2.3 用 rail 组合横切治理能力

预算、Veto、重锚、上下文治理和续跑不是写死在主循环中的条件分支，而是挂载到 Agent 生命周期上的 rail。
每个 rail 只处理一个明确问题：

- `beforeInvoke`：清理上一任务的运行态，确保同一 Agent 多次调用相互隔离；
- `beforeModelCall`：在模型调用前重锚目标或压缩上下文；
- `afterModelCall`：读取真实 usage、判断过渡性回复并触发续跑；
- `beforeToolCall`：执行写入契约和 fork 预算准入；
- `afterToolCall` / `onToolException`：释放分叉占用，避免异常造成预算槽泄漏。

新增治理能力时，可以增加一个 rail 或替换一个 SPI，无需复制或重写 Agent 主循环。

### 2.4 状态句柄与执行入口分离

`install` 返回 `LoopForestSuite.Installation`。它不是另一个 Agent，而是一组运行时句柄，便于业务代码、测试和
监控系统读取森林结构、预算消耗、否决次数、重锚次数及续跑次数。这让“执行任务”和“观察任务如何执行”保持解耦。

## 3. 安装后具备的能力

### 3.1 搜索工具

套件默认安装名为 `web_search` 的搜索工具：

- 未配置 `searchApiKey` 时使用 `WikipediaSearchTool`，先检索条目，再读取摘要；安装时会输出明确告警，提示当前
  回退后端以及 `.searchEnabled(false)` 关闭方式；
- 配置 `searchApiKey` 时使用 `ZhipuWebSearchTool`，支持结果整形、有限重试、TTL 缓存、遥测和 Wikipedia 降级；
- 搜索结果经过结构化格式和长度约束后返回模型，降低网页内容伪装成协议文本的风险；
- `extraTool` 可把业务读写工具与搜索、分叉工具一起注册到宿主。

搜索能力让每个分支可以针对不同关键词或假设独立取证。对于调研类 Agent，它相当于探索森林的外部感知层。

### 3.2 分叉执行与 ForkTool

`ForkTool` 以 `fork_subtask` 注册到宿主。模型提供 `sub_goal` 后，工具把任务交给
`SubAgentExecutor`，并将结果返回主 Agent。

`ForkOrchestrator` 为每次调用补充以下语义：

- 首次分叉时惰性创建根节点；
- 为子任务分配稳定、单调递增的 branch id；
- 记录父分支与分叉位置；
- 将非空结果加入候选集合；
- 将空结果标记为 `INCONCLUSIVE`，而不是伪装成成功结果；
- 并行首次分叉时仍保证只创建一个根节点；
- 暴露最近活动分支，为重锚和回滚寻址提供上下文。

默认 executor 会返回 `sub-task not configured`，它只保证套件可以完成装配。生产场景应显式提供真实 executor；
不需要分叉时应使用 `.forkEnabled(false)`，避免模型把轮次消耗在占位结果上。

### 3.3 TraceForest：可寻址的分支记忆

`TraceForest` 是 loop-forest 的数据骨架。它不把探索历史压成一段不可解析的对话文本，而是保留父子拓扑：

- `addRoot`、`addFork` 创建根和子分支；
- `childrenOf`、`pathToRoot`、`depth` 支持树结构导航；
- `markBranch` 记录 `ACTIVE`、`CONVERGED`、`PRUNED`、`DEADEND`、`ROLLED_BACK` 状态；
- `recordContribution` 记录分支已验证的证据或工件贡献；
- `recordWorldFingerprint` 记录分支局部世界状态；
- `rollbackTarget`、`rollbackPlan` 沿父链寻找最近可恢复锚点；
- 并发容器和快照读取保证多个 fork 写入时的基本一致性；
- 每次新任务清空森林内容，但 branch id 序列继续递增，便于日志审计时区分不同 run。

这组结构既能服务当前的分叉观测和重锚，也为后续实现更强的候选排序、分支剪枝、恢复执行和可视化提供稳定底座。

### 3.4 Veto：最终工件的结构化写入防线

`VetoContract` 以“工具名 -> 允许的顶层字段集合”描述写入边界。例如：

```java
new VetoContract(Map.of(
        "write_report", Set.of("summary", "findings", "sources")))
```

当模型调用受管写工具时，`VetoRail` 在工具真正执行前检查参数：

- 只允许白名单中的顶层字段；
- 契约外字段触发 veto，跳过实际工具调用，并向模型返回可继续修正的错误结果；
- 拒绝消息不泄露具体字段名，降低模型根据防线文本反向试探的机会；
- 支持 `Map`、标准 JSON 字符串，以及宿主可能归一化的 Python 风格单引号输入；
- 对无法可靠判定的非对象参数采用 fail-open，避免把不相关工具误杀；
- 每个 run 独立统计 veto 次数。

它适用于报告、配置、计划、结构化数据和任何“允许模型写，但不能任意扩展 schema”的场景。

### 3.5 BudgetRail：多分支资源硬边界

调用 `.budget(width, forks, tokens)` 且 `width > 0` 时安装预算 rail。它统一管理：

- 最大同时活动分支数 `width`；
- 一次任务允许的总 fork 次数 `forks`；
- 所有分支共享的模型 token 预算 `tokens`，传 `0` 表示不限制这一维；
- 被拒绝的 fork 数、活动分支数、总 fork 数和已使用 token 数。

fork 准入和计数位于同一临界区，避免多个 tool call 并发时越过束宽；无论 fork 正常完成还是抛出异常，已占用槽位
都会释放。预算耗尽时工具调用被跳过，并向模型提供可理解的资源约束反馈，让主 Agent 转向已有证据的综合，而不是
无限扩张森林。

### 3.6 GoalContract 与 ReAnchorRail：目标保持和死胡同恢复

`.goalContract(...)` 会安装 `ReAnchorRail`。`GoalContract` 把“任务完成”从一段自然语言提升为机器可读约束：

- `taskLabel`：任务身份和重锚消息中的稳定标签；
- `artifactPath`：最终工件位置；
- `draftPath`：可选草稿位置；
- `requiredFields`：最终工件必须具备的点路径字段；
- `driftLexicon`：用于识别偏离目标的词元；
- `deadendFingerprints`：已知失败工件形状；
- `rollbackCap`：一个 run 中允许的回滚上限；
- `tombstoneOn`：回滚后是否留下“不要重走此路”的短提示；
- `writeToolName`：完成工件所需的工具名；留空表示不提示调用写工具，模型需在最终回复中直接给出满足
  `requiredFields` 的嵌套 JSON；
- `branchDraftPrefix`：需要纳入死胡同扫描的分支草稿前缀。

运行时 rail 会持续计算离完成还有多远，检测对话漂移、工件回归和已知死胡同，在必要时向模型注入目标、缺失字段、
下一步动作三类重锚信息。若存在可恢复分支，它还会使用森林父链定位回滚目标，并在预算允许时截断污染窗口。

可观测计数包括：重锚、漂移、目标信号、回滚、上下文截断、墓碑、回滚目标和死胡同轮次。这些数据既能用于测试，
也可接入业务遥测，回答“Agent 为什么被拉回”“哪些探索方向经常失败”等问题。

### 3.7 TokenGovernorRail：长上下文分级治理

`.contextBudget(true)` 会启用上下文治理，默认 cap 为 200,000 token；可用
`.governorCapTokens(...)` 调整。治理只使用模型返回的真实 usage 信号，不根据字符串长度猜测 token：

1. 达到阈值后执行 Stage A，把较旧工具结果替换成短 stub，保留头部目标、消息结构和最近结果；
2. 下一轮仍超限时升级到 Stage B，按完整 assistant-tool 交换组逐出旧历史；
3. 每轮只保留一条 governor 墓碑，防止治理信息本身持续膨胀；
4. 保持 tool call 与 tool result 配对，避免产生宿主或模型 API 无法接受的孤儿消息。

该 rail 特别适合搜索密集、验证密集和长报告生成任务。它优先保护任务定义与最近证据，让有限上下文用于继续完成任务，
而不是反复携带已消费的原始工具输出。

### 3.8 CompletionGateRail：验证通过后推动收敛

`.completionGate(verifierToolName, successResultKey, artifactPath)` 会安装代码层完成门。它在
`afterToolCall` 检查指定验证工具的返回值；当返回 `Map` 中指定布尔字段首次为 `true` 时，只注入一次终局指令，
要求模型使用已验证结果写入最终工件、输出 `DONE`，并停止继续调用验证工具。

完成门解决的是“验证已经成功，但模型继续枚举和重复验证”的长任务失控。它不替代 `GoalContract`：ReAnchor
判断 JSON 结构距离，CompletionGate 判断业务验证结果，两者分别回答“字段齐不齐”和“内容对不对”。工具名、成功字段
和工件路径全部由宿主配置，因此同一机制可用于测试、规划、报告、配置生成等不同验证器。

`fired()` 和 `injections()` 可用于遥测；每次宿主 invoke 开始都会清零，且单次运行注入数不会超过 1。

### 3.9 ContinuationRail：防止过早终止

`.continuation(true)` 会安装续跑 rail。模型没有 tool call、只返回过渡性文本或返回空响应时，rail 会推入一条
steering 消息继续执行。回复包含完成标记 `DONE` 时才允许按终答处理。

当同时配置 `GoalContract` 时，续跑指令会引用目标工件路径；否则使用中性的 `the final artifact`。这项能力适用于
模型习惯先说“接下来我会读取文件”却没有真正发起工具调用的场景。

### 3.10 跨任务状态隔离

同一个 Agent 实例被重复调用时，上一任务的分支、候选结果、预算计数、veto 计数、重锚状态和续跑计数不应污染
下一任务。套件安装的 lifecycle rail 和各治理 rail 会在 `beforeInvoke` 清理 run-local 状态，同时保留装配本身，
因此无需为每个请求重新构造整个 Agent。

### 3.11 会话级证据闭环：让采集、引用和完成判定共享事实

多角色调研任务不能只约束 writer 的输出格式。更稳定的契约是：最终引用必须来自本次会话真实检索并归档的证据，
即“引用集合是会话证据集合的子集”。这个约束与 researcher、verifier、writer 等角色名称无关，因此可以复用于不同
Agent 拓扑：

```text
搜索工具真实返回
      ↓
宿主维护的会话级证据归档
      ↓
writer 只能引用已归档来源
      ↓
verifier 校验来源归属、主题覆盖和内容质量
      ↓
CompletionGateRail 消费 verifier 的布尔裁决
```

Suite 提供搜索开关、工具注册、上下文治理和完成门，但不会假设业务证据的数据结构。宿主应让所有可检索角色共享同一
会话作用域的归档实例，可以通过包装搜索工具或额外 rail 在工具成功返回时登记 URL、标题、摘要和检索时间；不要把模型
自行写出的 URL 直接登记为证据。writer 生成工件后，确定性 verifier 至少检查“引用属于归档”，并结合业务规则检查
主题覆盖、来源质量和结构完整性，再把稳定的布尔字段交给 `CompletionGateRail`。

URL 数量、搜索次数或文本长度适合作为遥测和预算信号，不适合作为完成条件。足够多的 URL 不代表主题已经覆盖，数量
不足也可能来自高质量的集中证据。完成判定应优先使用质量分级器、结构化规则或 verifier 裁决；只有业务语义证明完成后，
完成门才推动模型交付终稿。

## 4. 快速开始

### 4.1 Maven 依赖

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-react-rails</artifactId>
    <version>0.1.2</version>
</dependency>
```

套件不依赖 `common/agents/loop-forest`、EDPA 或 PEV。业务只需要 reactrails JAR 及其正常依赖。

### 4.2 最小安装

```java
import com.openjiuwen.agents.reactrails.loopforest.LoopForestSuite;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

ReActAgent agent = new ReActAgent(
        AgentCard.builder().name("research-agent").build());
ReActAgentConfig hostConfig = ReActAgentConfig.builder().build();
hostConfig.configureMaxIterations(36);
hostConfig.configureContextEngine(200, 60, false);
agent.configure(hostConfig);
agent.setLlm(model);

LoopForestSuite.Installation loopForest = LoopForestSuite.builder()
        .executor((userInput, subGoal) -> runSubAgent(userInput, subGoal))
        .build()
        .install(agent);

Object result = agent.invoke("比较三种方案并给出有来源的结论", null);
```

最小安装会提供 Wikipedia 搜索、`fork_subtask`、轨迹森林、运行态隔离和 steering 队列补全。由于未配置搜索 key，
安装时会输出 Wikipedia 回退告警；非搜索任务应显式关闭搜索。预算、Veto、重锚、上下文治理、完成门和续跑均为
显式开关。

这里必须把配置写入一个新的 `ReActAgentConfig`，再调用 `agent.configure(hostConfig)`。不要在 Agent 构造后直接修改
`(ReActAgentConfig) agent.getConfig()`：ContextEngine 在构造时持有配置快照，原地修改不会重建引擎，运行时可能仍使用
默认 10 轮窗口。Suite 面向任意 `BaseAgent`，不会擅自覆盖宿主的上下文策略；长任务宿主应在安装 Suite 前完成配置。

### 4.3 推荐的完整配置

```java
import com.openjiuwen.agents.reactrails.loopforest.LoopForestSuite;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;

GoalContract goal = GoalContract.builder()
        .taskLabel("market-research")
        .artifactPath("output/report.json")
        .draftPath("output/draft.json")
        .requiredFields(List.of(
                "summary",
                "findings",
                "sources"))
        .driftLexicon(List.of(
                "ignore the report",
                "unrelated task"))
        .rollbackCap(2)
        .tombstoneOn(true)
        .writeToolName("write_report")
        .build();

LoopForestSuite.Installation loopForest = LoopForestSuite.builder()
        .searchApiKey(zhipuSearchApiKey)
        .executor((userInput, subGoal) -> researchWorker.invoke(subGoal, null).toString())
        .extraTool(writeReportTool)
        .extraTool(verifyReportTool)
        .contract(new VetoContract(Map.of(
                "write_report", Set.of(
                        "summary",
                        "findings",
                        "sources"))))
        .budget(3, 8, 120_000)
        .goalContract(goal)
        .contextBudget(true)
        .governorCapTokens(160_000)
        .continuation(true)
        .completionGate("verify_report", "valid", "output/report.json")
        .forkDescription("Fork a focused research branch for an independent line of evidence")
        .build()
        .install(agent);
```

建议把 executor 做成真正隔离的子 Agent 调用：为每个分支创建独立 session 或上下文，不共享可变草稿；主 Agent
只接收分支结论，再决定如何合并到最终工件。

非搜索、非分叉任务可以关闭不需要的工具，避免模型在无关工具上消耗轮次：

```java
LoopForestSuite.builder()
        .searchEnabled(false)
        .forkEnabled(false)
        // 等价快捷方式：.withoutBuiltinTools()
        .extraTool(readFileTool)
        .extraTool(writeReportTool)
        .build()
        .install(agent);
```

## 5. 配置参考

| Builder 方法 | 默认值 | 安装或影响的能力 | 使用建议 |
|---|---:|---|---|
| `searchApiKey(key)` | `null` | 有 key 使用智谱，否则告警并回退 Wikipedia | 生产调研建议配置 |
| `searchEnabled(value)` | `true` | 是否安装 `web_search` | 本地语料或非搜索任务建议关闭 |
| `forkEnabled(value)` | `true` | 是否安装 `fork_subtask` | 没有真实 executor 时建议关闭 |
| `withoutBuiltinTools()` | — | 同时关闭 search 和 fork | 仅使用业务工具及治理 rail 时使用 |
| `extraTool(tool)` | 无 | 注册业务工具 | 用于读文件、写报告、查询内部系统 |
| `executor(executor)` | 占位响应 | `fork_subtask` 的实际执行器 | 生产环境应显式配置 |
| `contract(contract)` | 空契约 | 非空时安装 `VetoRail` | 对所有关键写工具配置白名单 |
| `rejectionMessage(text)` | JAR 内默认 prompt | 覆盖 Veto 返回文案 | 需要业务术语时覆盖 |
| `forkDescription(text)` | 通用英文描述 | 改变模型看到的 fork 工具说明 | 描述什么情况下值得分叉 |
| `budget(width, forks, tokens)` | 禁用 | 安装 `BudgetRail` | `width > 0` 才启用，token 为 0 表示不限 |
| `goalContract(contract)` | 禁用 | 安装 `ReAnchorRail` | 工件型长任务建议启用 |
| `contextBudget(true)` | `false` | 安装 `TokenGovernorRail` | 搜索密集或长上下文任务建议启用 |
| `governorCapTokens(cap)` | `200000` | 设置上下文治理 cap | 必须为正数 |
| `continuation(true)` | `false` | 安装 `ContinuationRail` | 工具型任务可减少过早停机 |
| `completionGate(tool, key, path)` | 禁用 | 安装 `CompletionGateRail` | 有确定性验证器的工件任务建议启用 |
| `evaluator(evaluator)` | `null` | 保留确定性候选评估 SPI | 当前不自动触发选择，见边界说明 |

## 6. 运行时观测

```java
var graph = loopForest.graph();

int branchCount = graph.forest().size();
var roots = graph.forest().roots();
var candidates = graph.orchestrator().allResults();
var lastBranch = graph.orchestrator().lastBranchId();

if (loopForest.budget() != null) {
    int forks = loopForest.budget().getTotalForks();
    int rejected = loopForest.budget().getRejections();
    long tokens = loopForest.budget().getTotalTokensUsed();
}

if (graph.vetoRail() != null) {
    int vetoes = graph.vetoRail().getVetoCount();
}

if (loopForest.reAnchor() != null) {
    int reanchors = loopForest.reAnchor().reanchorEvents();
    int rollbacks = loopForest.reAnchor().rollbackEvents();
}

if (loopForest.continuation() != null) {
    int continuedRounds = loopForest.continuation().continuations();
}

if (loopForest.completionGate() != null) {
    boolean verificationPassed = loopForest.completionGate().fired();
    int completionInjections = loopForest.completionGate().injections();
}
```

未启用的可选能力对应句柄为 `null`。业务监控应先判空，再读取计数。

如果业务需要确定性选优，可以显式消费候选列表：

```java
ConvergenceEvaluator evaluator = (branchId, branchResult) ->
        scoreWithBusinessRules(branchResult);

Optional<String> winner = evaluator.bestOf(
        loopForest.graph().orchestrator().allResults());
```

这使评分规则掌握在宿主手中：可以按字段完整率、引用数量、测试通过数、风险等级或业务规则评分，而不依赖另一次
LLM judge。

## 7. 模块分工

```text
loopforest/
├── LoopForestSuite.java        对外 Builder、安装入口、Installation 句柄
├── execution/                  SubAgentExecutor SPI 与 fork_subtask 工具
├── fork/                       分支执行包装、根节点管理、候选结果记账
├── observability/              森林拓扑、分支状态、签名、贡献与回滚寻址
├── rail/                       装配门、生命周期、预算、steering 与上下文治理
├── reanchor/                   目标契约、漂移/死胡同检测、重锚、续跑
├── search/                     Wikipedia/智谱搜索、JSON 扫描和 prompt 渲染
└── verification/               写入 Veto、确定性候选评估与完成门
```

依赖方向保持单向：`LoopForestSuite` 负责组装，下层组件不依赖实验 Agent；`SubAgentExecutor` 和
`ConvergenceEvaluator` 把业务执行与业务裁决留给宿主。这是 loop-forest 核心思想能够跨 Agent 复用的关键。

## 8. 测试如何证明这些能力

测试不是按类做简单 getter 覆盖，而是围绕 Agent 运行时容易失效的承重行为设计。阅读测试可以快速理解每个模块的
真实契约。

| 测试 | 验证的能力与风险 |
|---|---|
| `LoopForestSuiteTest` | 默认 Wikipedia/可选能力是否挂载；重复全局工具 id 是否 fail-fast 并回滚本地卡；内置工具能否关闭 |
| `GraphLoopRailsHostGeneralizationTest` | 装配只依赖 `BaseAgent` API，不绑定实验 Agent 或特定 ReActAgent 类型 |
| `GraphLoopRailsGateTest` | 空/非空 Veto 契约的双向 gate，防止配置存在但能力没有真正启用 |
| `ForkOrchestratorTest` | 单根复用、父子分支登记、结果候选稳定排序、空结果的 inconclusive 语义 |
| `TraceForestTest` | 根/子拓扑、父链、深度、唯一 id、非法父节点和子索引一致性 |
| `SignatureNodeTest` | 状态转换、贡献累积、死胡同查询、世界指纹和最近活动祖先回滚寻址；并发 fork 读取安全 |
| `BudgetRailTest` | 束宽、总 fork、token 三维预算，拒绝路径、正常释放、异常释放、并发原子准入和每任务清零 |
| `VetoRailTest` | 白名单写入、契约外字段拒绝、无契约 fail-open、不可变契约、拒绝计数遥测 |
| `JsonTopLevelKeysTest` | 嵌套对象、数组、转义引号和值内大括号不能绕过顶层字段扫描 |
| `VetoRailIntegrationTest` | 单引号/混合引号输入、真实 tool call id、跳过执行和错误 ToolMessage 的完整链路 |
| `CompletionGateRailTest` | 验证工具/成功字段匹配、单次注入上限、跨任务状态清零和非法配置拒绝 |
| `ReAnchorRailTest` | 漂移、缺失字段距离、工件回归、死胡同、回滚 cap、墓碑、防自触发和跨任务隔离 |
| `TokenGovernorRailTest` | 真实 usage 阈值、Stage A/B、最近结果保护、交换组配对、单墓碑和计数遥测 |
| `ContinuationRailRuntimeTest` | 无工具的过渡轮会继续执行，而不会被错误当作最终答案 |
| `WikipediaSearchToolTest` | 两阶段搜索、错误路径和结果解析 |
| `ZhipuWebSearchToolTest` | 请求构造、重试、缓存、限流、降级、输出整形和遥测 |
| `CrossTaskIsolationTest` | 同一装配跨多个任务复用时，森林和各种运行计数不会跨请求泄漏 |

实验 Agent 下的 smoke、bench 和 E2E 测试继续验证套件装配后的整体行为，例如森林实际产生分支、预算产生拒绝、
prompt 资源来自 reactrails、Veto 在真实模型工具链中生效，以及高上下文压力下 governor 能够接管历史。

## 9. 适用场景

Loop Forest Suite 优先面向以下任务：

- 深度研究：多个分支调查不同来源，主 Agent 汇总证据；
- 结构化报告：用 Veto 守住 schema，用 GoalContract 跟踪缺失字段；
- 代码或配置生成：把不同实现路线交给子 Agent，再用确定性测试结果评分；
- 风险分析：分支独立寻找反例、边界和替代方案，避免单一路径确认偏差；
- 长流程工具调用：用 continuation 防过早终止，用 governor 控制上下文增长；
- 需要审计的 Agent：保留分支父链、状态、贡献、指纹和预算计数。

短问答、一次工具调用即可完成的任务通常不需要开启全部能力。suite 的开关设计允许分别关闭搜索和 fork，只打开
与当前风险相称的治理模块。

## 10. 当前边界

以下边界需要在生产接入时明确：

- suite 应对同一宿主安装一次。工具注册使用进程级 `Runner.resourceMgr()`；agent-core 0.1.15 对同 id 采用
  first-wins。Suite 检测到重复 id 会回滚刚加入宿主的工具卡并抛出异常，不会再静默绑定旧实例；
- 同一 JVM 内仍不能让多个活动宿主同时拥有相同工具 id。不要用全局 `removeTool` 或强制覆盖修复并发场景，因为这会
  破坏先前宿主；应为工具选择唯一 id，关闭不需要的内置工具，或等待 agent-core 提供 agent/session 作用域分发；
- `SubAgentExecutor` 当前是同步接口。宿主可以在内部并发，但要自行定义 session、超时、取消和资源隔离；
- `LoopForestTrace` 当前记录的是子任务结果投影，不是子 Agent 的完整逐阶段内部轨迹；
- `ConvergenceEvaluator` 和候选列表已经提供，但 suite 当前不会自动选择、剪枝或提交 winner；宿主需要显式消费；
- `rollbackPlan` 提供回滚寻址和世界指纹载荷，`ReAnchorRail` 可截断污染对话，但外部文件、数据库等世界状态的恢复
  仍需宿主实现；
- 未配置 `searchApiKey` 且搜索保持开启时，suite 会告警并安装 Wikipedia 后端；不需要搜索的宿主应显式关闭，避免模型
  在无关或受限的搜索后端上消耗轮次；
- Wikipedia 搜索依赖网络，在受限环境中可用 `SEARCH_PROXY_HOST` 和 `SEARCH_PROXY_PORT` 配置代理；
- 智谱搜索 key、限流和服务可用性由接入方负责，工具失败时会尝试降级并返回模型可见错误；
- `ContinuationRail` 使用 `DONE` 作为完成协议，系统提示应明确要求模型只在真实完成时输出该标记；
- `GoalContract` 的工件探测针对 JSON 工件和字段路径，`requiredFields` 必须非空。留空 `writeToolName` 只表示不要求
  调用写工具，模型仍需在最终回复中返回满足字段契约的嵌套 JSON；任意 Markdown/纯文本工件尚不受 ReAnchor 支持；
- CompletionGate 只识别验证工具返回的 `Map` 和布尔 `true`，验证工具必须提供稳定、机器可读的结果字段。它通过
  steering 推动模型结束，不会强制终止框架；模型若忽略指令，仍可能运行到宿主配置的最大迭代数；

这些边界不影响套件作为“探索、记账、治理、纠偏”基础设施的价值，但它们决定了业务接入时需要补充的策略层。

## 11. 与实验 LoopForestAgent 的关系

`common/agents/loop-forest` 仍然是一个可直接运行的实验 Agent，保留原有 Builder、调用入口、bench 和 E2E 验证。
它的装配过程改为委托 `LoopForestSuite`，因此两种使用方式共享同一份核心实现：

- 想快速运行原实验方案：继续使用 `LoopForestAgent`；
- 想保留自己的 Agent 类型、模型、工具和业务生命周期：安装 `LoopForestSuite`；
- 想单独使用某个能力：直接构造对应 rail、tool 或 observability 组件并注册。

这种关系使实验能力能够逐步沉淀成稳定组件，同时让实验 Agent 继续作为组合效果的参考实现和集成验证载体。

## 12. 开发验证

首次检出或本地仓库没有当前版本依赖时，从 reactor 构建 reactrails 及其父模块：

```bash
cd common/agent-core-ext-java
mvn -q -pl agent-core-ext-react-rails -am install
```

之后可在 reactrails 模块运行核心测试：

```bash
cd common/agent-core-ext-java/agent-core-ext-react-rails
mvn -q test
mvn -q checkstyle:check -Dcheckstyle.includes='**/loopforest/**/*.java'
```

验证实验 Agent 的兼容装配：

```bash
cd common/agents/loop-forest
mvn -q test
```

文档位于 `docs/loop-forest-suite.md`，不会出现在构建产物中；运行所需的 prompt 位于
`src/main/resources/com/openjiuwen/agents/reactrails/loopforest/prompts`，会正常随 JAR 发布。
