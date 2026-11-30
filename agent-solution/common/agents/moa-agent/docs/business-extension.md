# MOA 自动配置与业务 SPI 扩展

## 交付边界

`mvn clean package` 同时生成普通库 `target/moa-agent-0.1.3.jar` 和可执行应用 `target/moa-agent-0.1.3-exec.jar`，版本继承根 POM 的 `revision`。
`java -jar target/moa-agent-0.1.3-exec.jar` 使用包内及外部 Spring Boot 配置。已有 sources/javadoc 发布附件与签名 profile 保留。

业务 starter 直接依赖 `com.moaagent:moa-agent:0.1.3`，不指定 classifier，最终业务应用依赖 starter；无需另行维护内部库构建或坐标。
普通库包含编译类、框架资源、META-INF/spring 下的自动配置清单，并沿用完整依赖 POM。`exec` classifier 的可执行包供独立部署，不作为业务编译依赖。
两种产物均保留现有 `application.yml` 默认值；业务最终应用维护并覆盖模型、服务地址、端口、领域映射和资产部署配置。

## 框架自动发现

MOA 在自己的 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 注册五个功能配置。
各功能配置均以 @AutoConfiguration 声明，不是兼容转发入口：

| 自动配置 | 职责与排序 |
| --- | --- |
| IntentCandidateConfiguration | 候选目录、默认候选解析器 |
| ScriptEnvironmentConfiguration | 默认脚本环境配置提供器 |
| NativeSkillConfiguration | 本地 Skill 委派、沙箱执行；在脚本环境配置之后 |
| MoaRuntimeAutoConfiguration | 路由、规划、执行和主 Handler；在候选/Skill 配置之后、runtime 通用 Handler 之前 |
| MoaCustomRestConfiguration | MOA 前端协议；在 runtime CustomRestAutoConfiguration 之前 |

启用 Spring Boot 自动配置的应用会自动发现这些配置，无需扫描 com.moaagent、逐项 Import 或添加 @EnableMoa。
官方 MoaApplication 只开启标准自动配置，不扫描业务包。
业务不应再通过普通 @Import 提前注册框架配置，否则会绕开预期的自动配置排序路径。

MOA 不提供全局启停属性。依赖普通库并开启 Boot 自动配置意味着接入 MOA 主流程，需提供对应模型和运行时配置。
同一 classpath 上的非 MOA 宿主（例如测试用下游服务 stub）须通过 spring.autoconfigure.exclude 明确排除不需要的 MOA 自动配置。
排除单个配置时需考虑其余配置的依赖关系；这不是无需配置即可运行的任意组件组合契约。

Skill 保持 `moa.skill-agent.enabled=true` 才启用，默认不开启，也不会强制未使用 Skill 的应用配置资产或沙箱。
协议适配保持 query-path 条件；业务未提供对应 Bean 时才注册默认实现。
主流程 AgentCard.id 与 runtime 的 `openjiuwen.service.agent-id` 使用同一个稳定标识；未配置或空白时启动失败。
官方应用通过 `MOA_AGENT_ID` 覆盖该属性，默认仍为 `moa-agent`。调用方与被调用方共用 Redis 时须分别设置不同 ID，
例如 `document-agent` / `schedule-agent`；同一逻辑智能体的副本和重启保持 ID 一致，不按进程随机生成。
Core 的 Agent 状态键包含 conversation/session ID 和 AgentCard.id，仅修改服务展示名称、端口或 Redis 连接无效。
主 AgentCard.name 使用 `spring.application.name`，可通过标准环境变量 `SPRING_APPLICATION_NAME` 覆盖，
未配置或空白时回退到 Agent ID；名称不参与上述检查点键的计算，不另设 MOA 专用名称或版本配置。
本地 Skill 的实例 ID 同时带上宿主 agent-id、Skill 定义 ID 和执行标识；子会话 ID 也按此身份隔离，
避免调用方与被调用方相同会话下的 Skill 检查点冲突，以及一层结束 Skill 时清除另一层的子会话状态。
本进程仍只托管 runtime 的主 Handler，Skill DeepAgent 按执行创建，不新增 Handler、端口或自定义检查点实现。
升级前请完成或结束在途会话；修复后自定义主 ID 和本地 Skill 使用新检查点键，不自动迁移旧键，勿清空共享 Redis。

### 命名与配置迁移

框架对象采用 MOA 名称，不将具体编排层级固化到 Java 类型名：

| 原类型 | 当前类型 |
| --- | --- |
| L1RuntimeConfiguration | MoaRuntimeAutoConfiguration |
| L1Properties | MoaOrchestrationProperties |
| MoaL1Handler / MoaAgentHandler | 删除，直接使用 runtime 的 JiuwenCoreAgentExtHandler |

MoaProperties 已承担 moa 前缀下的模型扩展配置，故编排属性使用 MoaOrchestrationProperties，仍绑定 moa.orchestration。
运行时及候选配置中的 l1 前缀 Bean 工厂同步改为 moa 前缀，Handler Bean 为 moaAgentHandler。
按类型注入的 SPI 方式不变；业务若引用旧类、Bean 名、自动配置 before/after 或 exclude 全限定名，需要更新引用并重新编译。
不增加旧名称转发类或 Bean 别名；已同步业务示例及自动配置清单。
框架默认资源为 `candidates/empty.yaml`，不含业务候选。业务目录通过既有
`moa.orchestration.candidate-pack` / `MOA_CANDIDATE_PACK` 或 `CandidatePack` Bean 提供。
组网层级由部署应用决定，框架只描述当前智能体、调用方及下游服务的职责。

MoaRuntimeAutoConfiguration 装配固定主入口和可由业务替换的 SPI 组件，并由 Boot 自动发现、排序，因此保持 @AutoConfiguration。
它本身属于配置类，但通过 AutoConfiguration.imports 进入自动配置处理路径，不应改成普通扫描/Import 的 @Configuration。
普通 @Configuration 适合应用自定义 Bean 或自动配置内部的辅助分组，不能仅改类名就获得自动配置发现与排序。
AutoConfiguration 后缀用于准确表达本类职责，不再额外维护 MoaRuntimeConfiguration 包装层。

## 业务 starter 只声明业务扩展

例如定制意图候选解析：

```java
@AutoConfiguration(before = IntentCandidateConfiguration.class)
public class BusinessIntentAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(IntentCandidateResolver.class)
    BusinessIntentCandidateResolver businessIntentCandidateResolver() {
        return new BusinessIntentCandidateResolver();
    }
}
```

BusinessIntentCandidateResolver 由业务实现。把此自动配置的完整类名注册到业务 starter 自己的 AutoConfiguration.imports。
无需再定义一个只用来导入 MOA 配置的 BusinessMoaAutoConfiguration，也不必在业务清单中重复列出框架自动配置。

默认退让按接口类型而非名字判断，不需要同名 Configuration、同名 Bean、@Primary 或允许 Bean 覆盖。
自动发现的是清单中的配置类；实现接口但没有注册成 Bean，不会自动成为 SPI 实现。

| 业务提供的 Bean | before 排序锚点 |
| --- | --- |
| CandidatePack、IntentCandidateResolver | IntentCandidateConfiguration |
| ScriptEnvironmentProvider | ScriptEnvironmentConfiguration |
| SkillScriptRunner、LocalSkillDelegate | NativeSkillConfiguration |
| IntentRecognition、TaskCardinalityAnalysis、IntentArbitration、RequestRoutingPolicy、CapabilityDiscovery | MoaRuntimeAutoConfiguration |
| ConditionEvaluator | MoaRuntimeAutoConfiguration |
| OperationCompletionListener（多个监听器） | MoaRuntimeAutoConfiguration、NativeSkillConfiguration |
| MoaAgentRailProvider（多个 Rail 工厂） | MoaRuntimeAutoConfiguration、NativeSkillConfiguration |
| CustomRestProtocolAdapter | MoaCustomRestConfiguration |

若一个业务配置提供多个类别的扩展，before 数组列出相应锚点。
默认框架 Bean 由 ConditionalOnMissingBean 退让；可复用业务 starter 也应为自己的默认实现保留此条件，
使最终应用普通配置中的 Bean 优先于业务 starter，业务 starter 优先于框架默认实现。
自动配置之间须明确 before/after；不能靠清单行顺序、JAR 顺序或 Bean 名称实现优先级。
排序控制 Bean 定义注册顺序，不控制实例创建顺序，后者由依赖注入决定。

单实现 SPI 应只有一个业务 Bean，多策略由业务组合。默认解析器允许子类先处理业务分支，再 super.resolve 兜底。
首次意图识别 IntentRecognition 与慢路径整请求能力召回 CapabilityDiscovery 是独立 SPI，业务可以分别接入不同服务；
接管其中一个不会自动改变另一个。模型负责显式填写每项 todo 的 candidate_ids；框架仅校验并绑定，不再通过筛选 SPI 补全。
[请求路由与分析扩展](request-routing.md) 描述五个 SPI 的职责、策略介入点及请求级缓存；
[规划候选显式关联](task-candidate-selection.md) 描述契约与边界。
主 Agent 和本地 skill-agent 的额外 Rail 通过 `MoaAgentRailProvider.createRails(role)` 注册，
按 MAIN / SKILL 角色创建实例；接入、优先级和实例生命周期见 [Rail 扩展](rail-extension.md)。
moaAgentHandler 是框架主入口，不是可替换 SPI，不因业务 AgentHandler Bean 退让。
不额外枚举 Bean、检查具体 Handler 类型或防护 @Primary；同名冲突与多实现歧义由 Spring 常规装配规则处理。
直接实例化 runtime 提供的 JiuwenCoreAgentExtHandler，不在 MOA 中维护 Handler 子类或代理。
开启 openjiuwen.service.agentcore.request-context.enabled=true，由 runtime 创建请求级 Session 环境。
LocalDelegationRail 在 beforeInvoke 中仅解码本地 Skill 恢复凭据，不中转用户原文；
在 afterInvoke 中转换输出中断的父子调用标识，保持内部 checkpoint 的父调用 ID 不变，同步与流式路径共用。
RequestContextAccessor 统一按需读取请求原文和 metadata，解析字符串 body、排除 runtime.* 顶层字段；
SkillActionRail 在 metadata-binding 边界只将声明字段传给脚本，不暴露整份请求快照。
操作结束时 MOA 调用 `OperationCompletionListener`，覆盖本地 SCRIPT、Skill 内 A2A 和直接 A2A。
不可变事件提供处理后的 output、receipt、metadata、调用身份及状态；独立 context 提供当前 session 和 query。
支持多个有序 Bean 同时记录业务事实、问答历史或审计，不规定历史结构、持久化方式和模型上下文格式。
它表示一次操作结束，不表示整个 Skill 或会话完成。监听器异常被隔离，不改变执行结果。
同步上下文不能异步持有或用于改写框架状态，详见[操作完成通知](operation-completion.md)。
主模型 llm_output/llm_reasoning 的隐藏由 Custom REST 出口承担，不影响显式 think/todo 事件及普通下游服务透传。
原生 A2A 仍返回运行时标准事件，不承诺对非 Custom REST 客户端做同样的前端展示裁剪。
`ConversationInteractionListener` 由主 Agent 业务入口和语义输出处发布，记录用户输入、逐项结果、
确认问题、最终回答及服务带出及其元数据；Custom REST、原生 Query/A2A 共用该记录链路。
Demo 使用有界会话列表查找上一输入轮次的服务带出，不增加索引；原生 Handler 保持不变。
记录不包含协议报文或客户端收妥确认。边界见 [输出格式定制](output-formatting.md)。
业务最终应用必须在自己的部署配置中显式启用 request-context。
moaExecution 同样是固定核心组件，不是业务 SPI；无条件创建 ExecutionEngine，路由和阶段规划共享此实例。
不为执行引擎增加唯一性校验或 @Primary 防护；不提供业务替换契约，不等于额外实现 Spring Bean 防覆盖机制。
业务应通过候选资源、召回/仲裁等明确支持的 SPI 及 Skill 业务资产定制，不接管主执行引擎。
规划状态机、核心 Rail 顺序和内部会话结构不是稳定的覆盖 API。
注册 Rail Bean 不等于安装到 Agent；本轮不引入任意 Rail Bean 自动收集，额外 Rail 的作用域与排序需另行设计。

## 业务示例

业务应用通过 starter 注册自己的候选及识别 SPI，自动配置排在对应框架默认配置之前。
应用入口、部署 profile 和业务资产在 `moa_demo` 仓库维护，具体模块及启动命令以该仓 README 为准。
框架自动配置独立发现，无需业务配置类手动 Import；业务 SPI 可以按需保留默认实现作为兜底。

使用方通过 Maven 引用官方普通库，并在最终应用中配置候选目录、远端服务和外置 Skill 资产。
SkillAssets 当前读取真实文件系统目录，资产不直接从嵌套 JAR 加载。

## 验证边界

基线：Java 17、Boot 4.0.6、agent-core 0.1.15、agent-runtime 0.1.2、扩展 adapter 0.1.1、Protobuf 4.33.2。
业务不会继承库的 parent/plugin/dependencyManagement，须检查实际依赖树和最终包。
测试覆盖清单发现、无框架 Import 启动、业务 SPI 退让、应用 Bean 优先、Skill 开关、唯一主 Handler、
真实库/starter JAR 依赖加载和 Skill 中断续接。启动和零模型测试不等于真实业务验收。

本机 Windows 的 NIO 临时目录问题以测试 JVM 参数处理，不固化到生产配置：

```shell
mvn "-DargLine=-Dfile.encoding=UTF-8 -Djdk.net.unixdomain.tmpdir=<项目绝对路径>/target" test
```

业务资产测试应验证 metadata 绑定与脚本入参一致，不向后续 query_payload 暴露身份凭据。

### 2026-09-21 验证结果

- MOA clean package：452 项，0 失败、0 错误，3 项因本机 Windows 无符号链接权限跳过。
- 业务 starter clean install：3 项通过；最终业务应用 clean verify：2 项通过。
- 官方 JAR、业务默认配置、业务 demo + 外置 Skill 配置均启动至 agent_loaded=true，未调用真实业务服务。
- 验证实际 JAR：框架携带五项自动配置清单，业务 starter 仅注册业务 SPI；没有旧统一入口或复制框架源码。
- 内部普通库仅作为本机业务依赖验证产物，保留完整 POM，不增加官方库构建入口。

### 2026-09-22 MOA 命名调整验证

- 重命名与装配定向测试 18 项通过；业务 starter 的 3 项及最终应用的 2 项测试通过。
- 全量执行 453 项，0 断言失败、3 项因 Windows 符号链接权限跳过；1 项 StageFlowIT 在启动临时服务时遇到本机 NIO loopback BindException。
- 未改业务代码规避环境问题；随后完整重跑 StageFlowIT 的 30 项全部通过，并成功生成可执行 JAR。未声称次次全量运行无错误。
- 官方 JAR 与业务 demo + 外置 Skill 配置启动正常，均达到 agent_loaded=true；未发起真实业务请求。
- 验证框架及业务依赖 JAR 中的新类和自动配置清单，没有旧层级前缀类型残留；当时未调整候选资源。当前候选资源边界见 [候选目录与部署边界](candidate-catalog.md)。

### 2026-09-22 固定主入口验证

以下为此前实现的历史验证；其中唯一性和具体类型校验已在后续调整中撤销。

- 移除 moaAgentHandler 的 ConditionalOnMissingBean，明确返回 MoaAgentHandler，并在启动完成前校验主 Handler 的唯一性。
- 装配、启动及运行时定向测试 17 项通过，包含外部额外 Handler、@Primary Handler、同名覆盖的拒绝场景。
- NativeSkillHttpIT 的 8 项通过，可执行 JAR 打包成功；覆盖 Skill 执行、交互中断及续接链路。
- 本次未重跑全量回归或更新业务示例依赖的本地普通库，业务验证用库需在下一次业务构建前同步。

### 2026-09-22 固定执行引擎验证

以下为此前实现的历史验证；其中针对 @Primary 的校验已撤销，不再作为当前契约。

- 移除 moaExecution 的 ConditionalOnMissingBean，将执行引擎纳入核心组件唯一性校验；业务不得额外注册或替换 ExecutionEngine。
- 装配与启动定向测试 21 项通过，覆盖额外引擎、@Primary 引擎、同名覆盖的拒绝场景，以及路由和规划共享同一核心引擎。
- StageFlowIT 30 项、NativeSkillHttpIT 8 项全部通过，可执行 JAR 打包成功；未调用真实业务服务。
- 本次未重跑全量回归，未刷新业务示例依赖的本地普通库。

### 2026-09-22 撤销额外 Bean 防护

- 删除 moaCoreComponentsValidation，不再枚举 Handler/ExecutionEngine 或按 Bean 名、具体类型强制校验唯一性。
- 保留核心 Bean 的正常声明，不增加 ConditionalOnMissingBean，不承诺阻止 @Primary 接管。
- 移除依赖该防护的测试；保留正常装配、路由与规划共享引擎、Spring 默认同名冲突等测试，定向测试共 16 项通过。
- 当时尚未迁移既有 Handler 子类；后续职责迁移及验证见下一节。

### 2026-09-22 Handler 职责迁移

- 删除 MoaAgentHandler 与 FrontendOutputStream，直接使用 runtime Handler；不新增 Handler 子类、包装器或 Bean 防接管机制。
- 请求快照由 runtime 原生开关提供；恢复输入及输出中断转换移入 `agent.execution.local.LocalDelegationRail`，metadata 规范化移入脚本输入绑定边界。
- 前端模型增量过滤迁至 Custom REST 的 MoaFrontendEventVisibilityPolicy；该策略仅控制展示内容，不负责 Skill 调度、中断恢复或 A2A 任务结束判定。测试用 NativeSkillHandler 也已删除。
- moa_demo 的 Handler 类型断言和 request-context 部署开关同步更新；本次业务依赖的本地普通库尚未刷新。
- 最终全量 package：462 项，0 失败、0 错误，3 项因本机 Windows 符号链接权限跳过；可执行 JAR 打包成功。
- 覆盖快/慢路径 Skill、取消、多次远端调用、同步中断及凭据恢复、metadata 白名单与字符串 body、前端模型增量过滤。
- 检查产物不含 MoaAgentHandler、MoaL1Handler 或 FrontendOutputStream。未修改 runtime/core 依赖源码，未调用真实业务服务。
- 次轮全量中的新增 metadata 测试将输入阶段拒绝误断言为业务执行失败，修正测试后完整重跑通过；无生产逻辑绕过。
- 未重跑业务 starter/最终业务应用构建；同步的业务测试需要先使用更新后的内部普通库。
## 服务带出扩展

业务可注册 `ServiceLeadOutResolver` 完全接管建议来源，或仅注册 `ServiceLeadOutContextContributor`
为只读 Skill 增补已脱敏历史及领域事实；展示文案由 ServiceLeadOutTextProvider 按需覆盖。
默认解析链为原生响应元数据、独立 Skill、外置/内联规则；
目录、风险、重复和计划排除仍由基座统一执行，不建议替换协调器。

业务 starter 的自动配置应使用
`@AutoConfiguration(before = com.moaagent.runtime.leadout.ServiceLeadOutConfiguration.class)`，
按类型替代默认 SPI，无需同名 Bean 或 `@Primary`。
原生通道配套版本、Skill 根目录、rules-resource、调用方与被调用方发布模式见 `service-lead-out.md`。
