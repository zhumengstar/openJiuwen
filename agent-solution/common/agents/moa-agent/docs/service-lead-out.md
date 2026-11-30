# 服务带出：原生元数据与业务扩展

服务带出在主业务办结后推荐少量后续服务，不自动执行业务。支持原生响应元数据、独立只读 Skill、规则回退；行业策略、资源与话术由业务维护。

## 配套依赖与启动

MOA 当前使用 Runtime `0.1.2` 与 Solution agentcore-ext `0.1.1` 工作分支中新增的原生响应元数据 API。
版本号未假定为已发布新版：必须先构建包含本次元数据改动的配套源码，再构建 MOA；同版本的旧制品不具备这些 API。
MOA 的版本属性为 `agent-runtime.version`、`agent-runtime-ext.version`。正式发布时应由配套项目统一分配并更新版本，避免覆盖远端已发布制品。

在四个仓库同级的目录执行：

```bash
mvn -f agent-runtime-java/pom.xml -pl :agent-service-app,:agent-service-adapters-agentcore -am install -DskipTests
mvn -f agent-solution/common/agent-runtime-ext-java/pom.xml -pl :agent-service-adapters-agentcore-ext -am install -DskipTests
mvn -f moa_agent/pom.xml verify
```

发送端和接收端都开启 Runtime 通道（MOA 自带 application.yml 已开启，独立业务宿主需自行配置）：

```yaml
openjiuwen:
  service:
    agentcore:
      response-metadata:
        enabled: true
```

不新增 Handler，也不把 request metadata 复用为 response metadata。业务应答仍为原始文本/JSON。

## 原生数据链路

1. 下游服务在本次成功执行的 Session 上调用 `ResponseMetadataAccessor.put(session, "leadOut", payload)`。
2. Runtime 在 QueryResponse/流式完成回调中导出；A2A 使用独立元数据 artifact，不混入业务 artifact 或可见流。
3. 调用方 Runtime 通过内部 `remoteResponseMetadata` 按 toolCallId 恢复，Solution 暴露 `RemoteResponseMetadataAccessor.forToolCall`。
4. MOA 匹配当前挂起调用，在业务成功后只提取已约定的 leadOut 字段，保存到对应 Todo 的 JSON 状态；失败不采纳。
5. 本地 Skill 将外部父/子调用 ID 精确映射回子调用，只在结果脚本校验成功后保存；本地 Step 单独回传 metadata，不修改业务 result。
6. 整个主计划成功时统一解析、过滤、展示；非终态不抢先展示下游服务的建议。

原生 metadata 不自动注入主模型、结果脚本、前端事件或请求 metadata；任意其他下游 metadata 不进入带出状态。
本地 Skill 不共享父 Session 的响应收集器，其他子调用及其他执行实例的数据不会借用。
失败、取消、意图切换不会发布带出；新请求清理上一轮建议。仅有条件跳过，不推断为业务成功。

### 元数据契约

```json
{
  "leadOut": {
    "schema": "moa.service_lead_out.v1",
    "source": "L2",
    "items": [
      {"capabilityId": "cap.workspace.capacity.query", "hint": "可查看办理后的工作区容量。", "interaction": "BUTTON"}
    ]
  }
}
```

`put` 的 value 是上面 `leadOut` 内部的对象。capabilityId 必填；title、risk 不信任远端值，统一以本地候选目录为准。
`source: L2` 是现有协议保留的下游来源标记，不表示发送端必须部署在固定第二层。
每次导入最多 16 项、能力 ID 最多 256 字符、提示最多 512 字符，过滤后最多展示两项。
不再递归扫描业务正文中的 `metadata.leadOut` 或 `lead_out`；下游服务应迁移到原生 API。
本地 SCRIPT 操作可在已通过 schema 校验的 `data.leadOut` 声明建议，宿主将其投影到独立状态；这不等于支持远端 answer 内夹带协议。

### 展示与响应元数据职责

```yaml
moa:
  service-lead-out:
    delivery: FRONTEND  # 主控默认值
```

作为下游服务部署同一 MOA 基座时配置 `delivery: RESPONSE_METADATA`。下游服务生成并过滤建议后只写入原生响应通道，不发送服务带出前端事件；当前智能体再统一展示，避免重复。
该模式未开启 Runtime response-metadata 时启动失败，避免静默丢失建议。目录仍需包含希望推荐的能力。
FRONTEND 模式不会自动向上导出建议；两种职责显式配置，不猜测当前网络拓扑。
业务 SPI 的 `ServiceLeadOutContext.agentRole()` 暂沿用兼容值：FRONTEND 对应 `L1`，
RESPONSE_METADATA 对应 `L2`。这些值只标识发布职责，不限定智能体的实际组网层级。

## 默认策略与业务 Resolver

默认 Bean 是 `CompositeServiceLeadOutResolver`，顺序为：原生显式建议 → 可选只读 Skill → 可选规则。
每一级都先校验，无有效候选或生成失败才进入下一级。

业务注册 `ServiceLeadOutResolver` Bean 可完全替换这一策略。业务 starter 使用：

```java
@AutoConfiguration(before = ServiceLeadOutConfiguration.class)
public class BusinessLeadOutConfiguration {
    @Bean
    @ConditionalOnMissingBean(ServiceLeadOutResolver.class)
    ServiceLeadOutResolver businessLeadOutResolver() {
        return new BusinessLeadOutResolver();
    }
}
```

将配置类登记在业务 JAR 的 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`。
不需要同名 Bean、@Primary、扫描基座包或手工 Import 基座配置。最终应用 Bean 优先于业务 starter，业务 starter 优先于默认实现。

`DefaultServiceLeadOutResolver` 是可继承的原生元数据解析器，业务可 if/else 处理特定场景再 `super.resolve(context)`。
注意它不等于整条 Composite：注册业务 Resolver 后默认 Skill/规则流水线不再创建；如需保留全部默认链，仅配置资源、ContextContributor 与 TextProvider，不替换 Resolver。

## 框架默认配置与业务覆盖

服务带出属于 MOA 基座能力。`src/main/resources/application.yml` 显式列出
`moa.service-lead-out` 的交付模式、开关、身份、资源入口、预算、上下文字段白名单及规则资源配置。
默认 `skill-enabled=false`、资产路径为空、规则和字段白名单为空，不依赖特定业务资产。
该开关仅控制只读 Skill，原生响应元数据解析与已配置规则不受影响。

业务加载外部 YAML 提供 root/entry、metadata-keys/result-fields、rules-resource 或内联 rules，
并通过 `MOA_SERVICE_LEAD_OUT_SKILL_ENABLED=true`（或直接覆盖 skill-enabled）启用只读 Skill。
框架通用环境变量均为 `MOA_SERVICE_LEAD_OUT_*`，完整名称和默认值以基座 YAML 为准；
只需覆盖实际不同的值，不必复制超时、并发等默认预算。业务 starter 的 SPI 定制保持不变。

操作办理默认使用平铺的 `moa.skill-agent`，多资源包可用 `moa.skill-agent.definitions.<id>`；服务带出仍用独立的 `moa.service-lead-out`，
不在操作 definitions 中重复注册。两者都是本地执行实例，并不是两个服务或端口。

## Skill 资源目录

```yaml
moa:
  service-lead-out:
    skill-enabled: true
    root: ./assets/service-lead-out/skills
    entry: entry
    metadata-keys: [body.custom_data.inputs.userAgent]
    result-fields: [data.status]
```

使用原生 entry/SKILL.md；引用的其他 Markdown 通过 read_file 渐进读取。独立 DeepAgent、Session 和工作目录，不监听端口、不池化、结束释放 checkpoint。
仅允许 read_file 与 submit_lead_out；无 A2A、MCP、脚本、操作或用户中断。submit_lead_out 只接受最多两个 capabilityId/hint；无建议提交空 items。
内部 thinking、工具、controller 输出不透传。超时/满并发时回退，不接受迟到建议。

## 规则资源

```yaml
moa:
  service-lead-out:
    rules-resource: file:./assets/service-lead-out/rules.yml
```

也支持 `classpath:service-lead-out/rules.yml`，适合 starter 携带规则。不支持 HTTP 资源；错误路径/格式启动失败，资源在启动时加载，不承诺热更新。
文件格式：

```yaml
rules:
  - completed-capability-id: cap.skill.venue.reserve
    items:
      - capability-id: cap.workspace.capacity.query
        hint: 可查看办理后的工作区容量。
        interaction: BUTTON
```

仍支持内联 `moa.service-lead-out.rules`；外置规则在前，内联规则追加。它们属于 Skill 无建议时的回退，不并行运行另一套业务流程。
只依据已成功完成的能力匹配；复杂策略使用 Resolver SPI，不在通用基座内置行业规则。

## 上下文 Provider

`ServiceLeadOutContextContributor` 是业务上下文 Provider 入口。默认返回空 Map；业务返回脱敏后的历史摘要、偏好或领域事实，作为只读 Skill 输入的 businessContext。
上下文本身含本轮目标、全部成功任务及其结果、计划能力、可选目录、请求 metadata；没有 Session，不鼓励从可变会话重新读取数据。
requestMetadata 是完成本次请求时的请求级数据，不保证为最初发起多轮业务时的 metadata，也不是整段对话历史。

模型只收到默认公开字段与 metadata-keys/result-fields 的正向投影；默认不灌入完整业务回执、Cookie、token、adapter 或全历史。
Provider 的输出也受 max-input-characters 总预算约束，不能覆盖基座事实、目录或工具权限。业务 Resolver 如需这一 Provider，可自行注入并调用；它不自动改变 Resolver 上下文。

## 展示文案定制

`ServiceLeadOutTextProvider` 默认 content 为空、hint 沿用建议值。业务可仅覆盖 content 或某些能力的 hint，未覆盖部分保持原值。
TextProvider 在完成安全过滤后执行，不能增加能力、修改 capabilityId 或提高风险；异常/超长文案回退原展示值，不使已办业务失败。
它仅作用于 FRONTEND 最终发布；下游服务 RESPONSE_METADATA 模式不生成最终展示话术。

事件生产端只填展示需要的数据，不做 REST 出口裁剪：

```json
{
  "event": "service_lead_out",
  "content": "您还可以按需了解以下服务。",
  "data": {"items": [
    {"capabilityId": "cap.workspace.capacity.query", "title": "查询工作区容量", "hint": "可查看办理后的工作区容量。", "interaction": "BUTTON"}
  ]}
}
```

保留 Runtime 原有 REST 外壳；不暴露内部 schema/source/trigger、执行 ID、脚本、工具或路由信息。
`SERVICE_LEAD_OUT` 仍是等待话术的 narration 入口，默认静默。业务可另外定制其 think_chunk/think_end；它与完成后的 TextProvider 分工不同。

## 安全过滤与状态

最多展示两项，默认移除未知能力、TOOL、HIGH 风险、已规划/完成能力和重复项。业务 SPI 仍需经过最终目录策略过滤。

部署可显式声明两个默认空名单：
- `moa.service-lead-out.high-risk-capability-ids`：允许推荐指定 HIGH 能力，但展示风险仍由目录决定，后续执行确认不变。
- `moa.service-lead-out.repeatable-capability-ids`：允许推荐本次已规划/完成的指定能力，例如业务变动后再次查询容量。

这些配置在模型可见候选、默认 Resolver 和最终发布处使用同一策略；不是自动执行白名单。未知能力、TOOL、重复项仍不放行。调用方与被调用方分别部署时按各自职责配置。
业务接入示例在 `moa_demo` 仓库维护；基座不内置业务判断或话术。
建议只供用户后续选择，再走正常识别/授权，不自动分配工时/预订。
任务/Skill 持久化只保存带出元数据的有限投影；规划与 Skill 状态沿用 JSON checkpoint，业务 result 独立保存。
最终结果保存在 `__moa_service_lead_out__`，空为 `{"items":[]}`；清理只移除自身 leadOut 响应键，不清空其他业务的原生 metadata。

业务 starter 可提供带出 SPI、Skill 资产和规则资源；其配置及打包方式以部署应用文档为准。

## 引导后的多轮承接

服务带出后的输入与普通输入使用同一套 IntentRecognition、路由、规划和执行流程，不另设接受、拒绝、解释状态机。
框架在 **当前智能体向前端发布建议后** 保存一份有界展示上下文；下游服务的 RESPONSE_METADATA 模式不建立第二份等待态。
它不是原生 INTERRUPT，不保持已完成 Skill 的调用栈。真实中断、未完成计划优先处理。

```yaml
moa:
  service-lead-out:
    follow-up:
      enabled: true
      ttl: 5m
```

框架只提供开关和有效期，不配置业务请求映射、身份引用指针或回复词表。客户身份、办理批次、权限及业务幂等仍由现有请求通道和业务模块校验，带出上下文不能充当认证凭据。

### 统一识别契约

```java
record Input(String query, Map<String, Object> leadOut) {}
record IntentRecognitionResult(List<CandidateCard> candidates, boolean useServiceLeadOutContext) {}
```

- query 始终是完整原话；leadOut 可为空，只含公开展示文案、来源和候选摘要。识别无需读取主控完整 history；业务 SPI 仍能使用传入 session 读取自身需要的会话信息。
- candidates 与普通识别结果完全相同，可指向展示的服务，也可指向业务咨询能力或无关的新业务；不得把展示项当成全局识别白名单。
- useServiceLeadOutContext=true 表示执行这些候选需要本次展示上下文，不表示接受、授权或业务成功。框架只据此关联并传播上下文。
- false 表示普通独立请求；例如“不要了，查容量”保留完整原话，返回容量候选且不把旧建议带给下游。
- 没有展示上下文时保持普通识别与任务数分析并发；存在展示上下文时，先识别关联性，再决定任务数分析和仲裁是否使用上下文。
- 显式 intent 仍按既有明确目标契约路由，不由框架把它解释为接受旧建议。

框架不返回业务解释、拒绝或选择话术。业务模块可以注册普通咨询能力，用相同 agent-loop 处理解释、拒绝和澄清；
例如将“不要”“什么意思”等识别为咨询能力，由其 Skill 生成应答。多项建议的模糊肯定也可交给咨询能力，不默认全部执行。

### 上下文与执行

识别输入只投影顶层 sourceAgent、sourceTask、displayedText、reply，建议只含 capabilityId、title、hint；不传 declineResponse、完整请求 metadata 或业务回执。
关联后沿用 IntentHandoff 的 TARGET / SELECT / COMPOSE 契约：下游服务/本地 Skill 的模型调用获得 assistant=展示内容、user=原应答的临时消息，不复制当前智能体完整历史，不写入持久 chatHistory。识别仅负责关联，执行层才消费这组交换。SELECT 本域重新识别若返回 false，不继续投影或委派旧建议。
StagePlan.request 和单任务 Todo.query 保留原话，规划的子任务拆解仍沿用已有机制；不复用已完成远端 taskId。
选择不等于授权：补齐参数和高风险确认仍由原下游服务/Skill 处理，不能从“好的”生成 approved/confirmed。业务事实仍由 OperationCompletionListener 按实际成功节点记录，咨询操作不产生办理事实。

### 业务扩展与生命周期

IntentRecognitionResult 是框架内部协议，不要求外部意图服务增加枚举或采用同一结构。
业务适配器负责把服务响应转换为候选及关联标志；生产识别服务应能理解完整原话与展示上下文。
业务 Bean 按类型替换，无需相同 Bean 名或 @Primary。业务 AutoConfiguration 应排在框架默认配置之前。

待展示上下文存于 __moa_service_lead_out_follow_up__，只含随机快照 token、来源任务、失效时间、公开展示项和展示文案；最多 16 项，展示文案最多 4096 字符。框架不保存原始 metadata、Cookie/token 或完整回执。
识别在锁外执行；关联结果使用原快照原子消费，旧快照被替换、过期或先行消费时不委派。消费先于执行，失败不自动重试旧建议；独立请求也清退旧建议。新的展示会建立新的快照。
解释或澄清若需要继续引导，应由对应业务能力在正常完成后生成新的建议，不依赖框架保留一个业务回复等待状态。
会话条带锁只保证本进程内快照的一次消费，不提供分布式 exactly-once；多实例会话须由 runtime 串行化或业务存储保证幂等，最终操作仍使用业务幂等键。

框架用 `ServiceLeadOutFollowUpCoordinatorTest` 和 `ServiceLeadOutRoutingTest` 验证承接机制；
业务应用须在自己的仓库验证识别适配、Skill 和跨进程链路。
