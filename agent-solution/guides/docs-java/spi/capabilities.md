---
title: Java 能力 Provider 与执行扩展 SPI
description: 使用 SkillHub、Harness Provider、Agent Rail、回调和策略接口扩展 Agent 能力与执行行为
audience: both
---

# Java 能力 Provider 与执行扩展 SPI

能力 Provider 用于替换外部能力目录，或向声明式 DeepAgent 增加可发现资源。发布构件包含 solution 的
`SkillHubCatalogProvider`，以及 core 的 `HarnessConfigRegistry.ConfigPathProvider` 和
`HarnessConfigBuilder.HarnessRailProvider`。存储、Session、Checkpointer、Workspace、Todo 和 Memory Provider 属于基础设施与状态域，见[基础设施 SPI](infrastructure.md)。

同一能力域还包括执行过程中的 Rail、底层回调和策略接口。它们不是同一种注册机制：Provider 负责发现或创建对象，Rail/Callback 负责进入执行链，策略接口由构造器或 Builder 注入。

## SkillHub 目录与按需访问

`SkillHubCatalogProvider` 位于 `com.openjiuwen.service.spec.ext.skillhub.spi`，通过唯一的 Spring Bean
接入目录同步。使用 `agent-service-spec-ext` 编译实现，配置 `skillhub.type` 为自有类型。
默认 OpenJiuwen 目录适配器在缺少该接口 Bean 时装配；仅声明 `SkillHubProvider` Bean 不会替换同步源。

| 方法 | 实现义务 |
| --- | --- |
| `start(SkillHubAdapterContext)` / `stop()` | 初始化及释放适配器资源；停止需幂等，凭证由适配器管理 |
| `verifyAccess()` | 保持目录所需的认证身份；不能在认证失败后把匿名目录当作完整目录 |
| `fetchCatalog()` | 返回完整且已校验的 `CatalogSnapshot`，不能以部分结果表示成功 |
| `containsSkill(id)` / `containsSkills(ids)` | 删除前复核；网络或权限错误不能转换成「不存在」；空集合不访问 Hub |
| `fetchPackageMetadata(id, requestedVersion)` | 仅 `null` 表示最新；非空版本是精确且不作解析的固定版本；技能确实不在目录时返回 `null` |
| `download(candidate, stagingDir)` | 下载已解析的同一候选到调用方专属暂存目录，返回路径与摘要 |
| `releaseCandidate(candidate)` | 幂等释放候选资源；未发生下载的候选也会被释放 |
| `verify(SkillDownloadResult)` | 校验摘要及目录布局，失败不得发布 |
| `capabilities()` / `subscribe(signal)` | 准确声明目录能力；可选订阅返回可关闭句柄，变更信号触发同步 |

`SkillHubRuntimeProvider` 扩展 `SkillHubProvider`，提供 `search(String)` 与 `download(String)`：
空关键词表示列出全部，无结果返回空列表，不返回 `null`；单技能下载返回待校验目录，不负责注册进 Agent。
搜索、下载和校验允许在后台线程执行；向 Core SkillManager 注册由请求执行侧负责。
默认按需访问组件在独立模式中自行创建 Provider，不能仅用该接口 Bean 替换它；自行装配时应明确组件所有权并关闭资源。

`SkillInvocationReadiness.requireSkillsReady()` 是 handler 可实现的就绪契约；技能不可用时抛出可重试的
`SKILLS_NOT_READY` 执行异常。它不负责触发同步或改变任务状态。

ext handler 还支持注入 `SkillInvocationResource` Bean 列表，接口位于
`com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation`。
`acquire(actualAgent, conversationId)` 返回请求结束时释放的 `AutoCloseable`，用于技能执行所需的宿主资源。
实现应保持获取失败可观察、关闭幂等，并避免跨请求复用请求专属资源。

完整配置、同步状态与按需访问边界见 [SkillHub 指南](../how-to/skillhub.md)。

## Harness Provider

- `HarnessConfigRegistry.ConfigPathProvider` 实现 `id()`、`getConfigPath()`，可覆写名称、版本和包名；
  Registry 经 `ServiceLoader` 发现后生成 `HarnessConfigInfo`。Provider 本身不直接返回该描述对象。
- `HarnessConfigBuilder.HarnessRailProvider` 实现 `name()`、`create()`，可覆写
  `create(Path, HarnessConfig.RailResourceSchema)` 处理工作区及配置，返回 `DeepAgentRail`。
  通过 `registerRailProvider(...)` 显式注册，或通过 `ServiceLoader` 发现。
- 当前没有 `HarnessToolProvider` 公共接口，`resolveTools(...)` 返回空列表。
  需要 Tool 时使用程序化 DeepAgent 配置，不能把 YAML 中的 Tool 声明视为已经装配。

Provider 名称必须稳定且唯一，配置路径必须归一化并限制在受信任目录。Rail Provider 只能返回当前
Harness 契约支持的对象，不能借配置加载任意类或泄漏宿主凭据。单应用可直接按路径加载配置并显式注册 Rail Provider；使用
`ServiceLoader` 时同时测试服务描述文件、重复名称、类加载隔离和缺失实现。完整装配见
[HarnessConfig 指南](../how-to/harness-config.md)。

`HarnessRailProvider` 只负责根据声明创建 Rail，不等于 Rail 本身。创建出的对象仍需由 Harness 装配到执行链。

## Agent Rail 与底层回调

- `AgentRail` 是 BaseAgent/ReActAgent 的注册式执行扩展。继承后覆盖所需的 `void` hook，通过 `registerRail(...)` 装配；普通 Rail 经 DeepAgent 配置进入内部 ReActAgent。
- `BaseInterruptRail` 用于把工具调用转成可恢复的批准、拒绝或中断决策，具体用法继续见 [Rail 与工具中断](../how-to/rails.md)。
- `DeepAgentRail` 继承 `AgentRail`，通过 `DeepAgentConfig.rails(...)` 或 `DeepAgent.registerRail(DeepAgentRail)` 注册。外层 invoke/任务迭代使用 `CallbackContext`，模型和工具事件桥接内部执行链；保留 `priority()` 与 `getPriority()` 兼容桥接。
- `AgentCallback` 是底层异步回调契约：`handle(AgentCallbackContext)` 返回 `CompletionStage<Void>`。应用可通过 `BaseAgent.registerCallback(event, callback, priority)` 按事件注册；`AgentRail` 会把高层 `void` hook 适配成这类回调。

优先使用 Rail 表达一组有状态的横切行为；只需要监听单个事件或动态组合时再直接注册 `AgentCallback`。

实现者还须保持以下契约：

- `InvokeInputs`、`ToolCallInputs` 用无参构造和 setter；对 `Object` 输入先判断类型，
  `ModelCallInputs.tools` 按 `List<Object>` 处理；不得把恢复输入强制转成文本。
- 会话依赖 `AgentSessionApi`；DeepAgent 回调可能使用 `DeepAgentSession`，环境快照不能作为回写入口。
- 接收 `AgentCallbackContext` 的 Rail hook 返回 `void`；异步工作通过 `AgentCallback` 返回真实完成的
  `CompletionStage`，失败需可观察，不能提交后台任务后立即返回成功。
- DeepAgent 外层与内部事件分别验证；任务循环的轮后钩子为 `afterTaskIteration(CallbackContext)`。
  同名 hook 的参数类型、触发层次和次数要明确，不能仅凭基类存在某方法就推断它会执行。
- 中断 Rail 定制读取使用 `getUserInput(AgentCallbackContext, ToolCall)`；保持待决 Rail 身份、
  两层中断 ID 和已完成决策。多个同类实例使用不同且稳定的 `railId()`；恢复不能重复执行副作用。

通用 callback framework 的实现契约是 `DecoratorFramework`，默认实现为 `AsyncCallbackFramework`；`CallbackUtils.setCallbackFramework(...)` / `setFrameworkSupplier(...)` 和 `Model`、`Tool`、`Workflow` 等类型的设置入口用于进程级装配。自定义实现必须保持同步注册、事件触发、transform 返回值、回调快照和优先级语义。这是低层扩展 API，不是 `ServiceLoader`，也不应由单次请求反复替换。

## react-rails 策略接口

solution 的 react-rails 还公开三类构造/Builder 注入策略：

| 接口 | 作用 | 注入方式 |
| --- | --- | --- |
| `CriteriaVerifier` | 根据成功标准、最终输出和决策历史返回未满足项 | 注入 criteria verification/replan rail |
| `ConvergenceEvaluator` | 对 LoopForest 分支进行确定性评分和择优 | 注入 LoopForest 配置或 Builder |
| `SubAgentExecutor` | 执行一个 LoopForest 子目标并返回分支结果 | 注入 LoopForest 配置、Builder 或 Fork Tool |

它们不是 `ServiceLoader` SPI，也不会由 Spring 自动发现。`ConvergenceEvaluator` 应保持确定性；`SubAgentExecutor` 需要限制超时、递归深度和共享资源；`CriteriaVerifier` 应返回结构化 violation，而不是在 verifier 内直接修改 Agent 状态。

## 注册与测试

SkillHub 目录 Provider 通过 Spring Bean 注入；Harness 配置 Provider 经
`ServiceLoader` 发现，Rail Provider 另支持显式注册。除[通用契约矩阵](contract-testing.md)外，SkillHub 验证重复下载、版本变更、
损坏包、校验失败、并发安装、超时、重启缓存复用和清理；Harness 验证未知名称、重复注册、配置路径越界、
并发发现、缓存、启用/禁用和资源释放；`invalidateCache()` 只清理发现缓存，不会热更新运行中的 Agent。
`Registry.load(...)` 的当前装配限制及完整创建路径见 [HarnessConfig 指南](../how-to/harness-config.md)。
Rail/Callback 还要验证执行顺序、异步完成、异常隔离、重试/强制结束和中断恢复；策略接口要验证空输入、超时、确定性和并发调用。

## API 锚点

- `com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider`
- `com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider`
- `com.openjiuwen.service.spec.ext.skill.SkillInvocationReadiness`
- `com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig`
- `com.openjiuwen.harness.harness_config.HarnessConfigRegistry.ConfigPathProvider`
- `com.openjiuwen.harness.harness_config.HarnessConfigRegistry`
- `com.openjiuwen.harness.harness_config.HarnessConfigBuilder.HarnessRailProvider`
- `com.openjiuwen.core.singleagent.rail.AgentRail`
- `com.openjiuwen.core.singleagent.rail.AgentCallback`
- `com.openjiuwen.core.singleagent.BaseAgent.registerCallback`
- `com.openjiuwen.core.runner.callback.DecoratorFramework`
- `com.openjiuwen.core.runner.callback.AsyncCallbackFramework`
- `com.openjiuwen.core.runner.callback.CallbackUtils`
- `com.openjiuwen.harness.rails.DeepAgentRail`
- `com.openjiuwen.harness.rails.CallbackContext`
- `com.openjiuwen.harness.rails.interrupt.BaseInterruptRail`
- `com.openjiuwen.agents.reactrails.verification.CriteriaVerifier`
- `com.openjiuwen.agents.reactrails.loopforest.verification.ConvergenceEvaluator`
- `com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor`

## See also

- [SkillHub 技能注入](../how-to/skillhub.md)
- [runtime-ext API](../api/runtime-ext.md)
- [HarnessConfig](../how-to/harness-config.md)
- [基础设施与状态 SPI](infrastructure.md)
- [日志、Trace 与轨迹扩展](observability.md)
- [契约测试](contract-testing.md)
