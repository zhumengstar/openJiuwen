# Structured Context Compression

`StructuredCompactProcessor` 为 openJiuwen Agent 提供结构化历史压缩。上下文超过配置的 token 阈值时，它将较早的对话替换为摘要，保留系统提示词、最近消息及选中的标识符。模型摘要不可用时使用本地原文摘录；只有 token 数严格下降才更新会话。

## 安装

要求 Java 17+、agent-core-java 0.1.17。

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-context-compression</artifactId>
    <version>0.1.3</version>
</dependency>
```

模块为独立普通 JAR，版本与发布插件由 Solution 父工程统一管理。复用 core 的 `SimpleTokenCounter`、Jackson、OpenTelemetry API 和 SLF4J API；应用提供日志实现，无需新增 tokenizer 或工具预算组件。

## 快速接入

使用与 core `FullCompactProcessor` 相同的 Config、`ProcessorSpec` 和标准模型配置方式：

```java
import com.openjiuwen.agents.contextcompression.StructuredCompactProcessor;
import com.openjiuwen.agents.contextcompression.StructuredCompactProcessorConfig;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import java.util.List;

// 扩展类型在应用启动时注册；注册本身不启用压缩或调用模型。
ContextEngine.registerProcessor("StructuredCompactProcessor", StructuredCompactProcessor.class);
StructuredCompactProcessorConfig compact = new StructuredCompactProcessorConfig();
compact.setTriggerTotalTokens(180000);
compact.setMessagesToKeep(10);
compact.setModel(summaryRequestConfig);       // core ModelRequestConfig
compact.setModelClient(summaryClientConfig); // core ModelClientConfig
List<ContextEngine.ProcessorSpec> specs = List.of(
    new ContextEngine.ProcessorSpec("StructuredCompactProcessor", compact));
ContextEngineConfig engineConfig = ContextEngineConfig.builder().build();
ContextEngine engine = new ContextEngine(engineConfig);
// 将 specs 传给 engine.createContext，按正常 Agent 流程添加消息、获取窗口、保存上下文。
```

普通 Agent 不需要提供模型窗口、输出预留或全部注册工具清单。`model/modelClient` 分别使用 core 的 `ModelRequestConfig`、`ModelClientConfig`，也可由 `ContextProcessorRail` 从 Agent 配置补齐。两项都省略时使用确定性摘录，只有一项缺失时构建报错。摘要客户端在内部配置副本上关闭 provider 重试，由算法统一限制尝试次数，不修改宿主配置。

在 DeepAgent 中，可通过 `ContextProcessorRail(preset=false, sessionMemory=null)` 显式装配处理器。完整模型配置和可运行的 A2A 场景见 [DeepAgent 选购示例](../../example/agentcore-ext-structured-compact-demo/README.md)。本模块不依赖 AutoHarness。

配置采用 core JavaBean 风格，使用默认构造与 setter。处理器创建时校验并复制配置，之后修改原配置或返回的配置副本不影响已创建实例。直接使用时可调用 `new StructuredCompactProcessor(compact)`；通过 ContextEngine 装配时，core 为每个上下文创建独立实例。

## 配置

通常只需设置触发阈值及最近消息保留数，其余采用默认值。

| Java 属性 | 默认值 | 含义 |
|---|---:|---|
| `triggerTotalTokens` | 180000 | 系统提示词与历史的估算 token **严格大于**此值时触发 |
| `messagesToKeep` | 10 | 原样保留的最近消息数量目标，非负；完整 API 分组及未完成尾部可能使实际数量更多 |
| `compressionCallMaxTokens` | 200000 | 可选高级项：一次摘要请求的估算**输入**上限，包含摘要提示词，不含输出 |
| `model` / `modelClient` | 未设置 | core 标准摘要模型/客户端配置；可由 rail 补齐 |
| `identifierLimit` | 300 | 标识符保护集合总数上限，必须为正 |
| `minMiddleRetentionRatio` | 0.10 | 模型摘要及保护块相对原中间段的最低 token 保留率，有限且在 (0,1) |

两个 token 配置与 Full 的默认值、含义一致：`triggerTotalTokens` 决定何时压缩，`compressionCallMaxTokens` 限制摘要输入，两者均不是压缩后的目标。摘要输出由标准 `model.maxTokens` 控制。未设置时，先计算最低摘要长度 `R = ceil(原中间段 token × minMiddleRetentionRatio)`，再取 `max(2000, ceil(R × 1.25))`，为长度检查预留 25% 余量。显式配置的上限始终优先；若低于 R，直接本地摘录并记录 `SUMMARY_BUDGET_CONFLICT`，不调用模型。应按所用模型容量设置输入及输出限额；自动推导不代表模型物理容量。

token 使用 core `SimpleTokenCounter` 估算。触发计数包含系统提示词和历史，不包含工具定义，不自动扣除输出预留。它不是模型服务的精确计费计数，也不保证压缩后一定适配物理窗口。

`messagesToKeep` 从尾部按消息数量选取，再向前扩展至完整 API 分组边界。工具调用与结果不可拆开，未完成的用户/工具后缀始终保留；设为 0 也不压缩未完成后缀。系统提示词独立保护，不占该数量。尾部不按 token 比例计算。

中间段保留率 = `count(最终摘要消息) / count(原始中间段)`。摘要消息包括历史提示前缀与标识符保护块，不含系统与保留尾部。中间段 10000 token、摘要 800 token 时为 8%，低于默认 10% 门槛。

此比例只检查长度，不代表准确率或事实保留率。连续两个模型摘要不足时转为本地摘录；本地摘录不受该下限限制，仍须使全局 token 严格下降。它可能更短，不代表信息质量更高。请结合实际任务验证两种路径是否保留关键事实。

## 运行行为与接入约束

- 仅在获取上下文窗口时触发；添加消息不调用摘要模型。
- 系统提示词与保留尾部不进入摘要输入，只有中间段被替换。
- 模型摘要须满足 11 个有序、非空章节。一次动作最多三次尝试，输入预检也计次；输入/输出超限时丢弃最老完整组后重试。
- 模型错误、超时或连续低保留率转为本地摘录；未配置模型也使用本地摘录。摘录从原中间段提取有限的请求、工具和结果片段，不推断事实。
- 标识符按卸载占位符、路径、文档/页面 ID、UUID/URL 的优先级选取，同级字典序。只保证最多 `identifierLimit` 个选中项被保留，记录超限数量；丢组重试不改变原保护集合。
- 写回前检查快照、标识符与 token；不能缩小则原样返回。

将 `ContextEngineConfig.maxContextMessageNum`、`defaultWindowMessageNum`、`defaultWindowRoundNum` 保持 `null`，提供完整历史。避免同时装配其他改写会话全文的压缩器。工具结果瘦身处理器可以前置，各自按条件执行。

宿主须串行化同一上下文的 add/get/set/restore，包括等待摘要期间。配置仅在实例创建时生效，改变模型配置需重建或迁移上下文。本处理器支持文本历史；过滤窗口、多模态内容、异常工具配对、并发修改会保留原文。取消后迟到摘要不能覆盖历史。

## 日志与追踪

`com.openjiuwen.agents.contextcompression.StructuredCompactProcessor` 输出 INFO 阶段日志及 WARN 降级/异常日志，包括 operation ID、压缩前后 token、触发阈值、分区数、摘要输出预算、尝试次数、保留率、标识符统计及耗时。`above_trigger_tokens = max(0, after_tokens − triggerTotalTokens)` 表示仍高于触发线的数量，不代表超出物理窗口。

模块不记录对话、摘要、工具参数/结果、路径、模型配置或原始异常。既有 `context.compression_state` 事件的 `compression_usage.details` 中，`kind=structured_compact` 包含相同执行事实。

`CompressionTraceBridge` 随本 JAR 提供，由用户选择安装，默认不启用。处理器不调用此适配器；适配器订阅 core 已有的 `context.compression_state` 事件，并将统计附加到宿主当前 OTel span。当前所依赖的 core 尚未自动将该事件映射到 OTel，因此本模块提供这一可选接入能力。

未安装时，压缩算法、业务日志和 core 压缩事件正常工作，但本模块不会向 OTel span 附加压缩事件。需要轨迹观测时，在 core 实际使用的回调框架上安装适配器，并启用宿主 tracing：

```java
import com.openjiuwen.agents.contextcompression.telemetry.CompressionTraceBridge;

CompressionTraceBridge.Handle handle = CompressionTraceBridge.install(actualCallbackFramework);
// 应用关闭时 handle.close();
```

适配器复用宿主已有 exporter，不创建额外 span；宿主负责 OTel 初始化、采样和 context 传播，当前 span 未记录时跳过转发。若宿主已有其他压缩事件到 OTel 的映射，请避免重复安装。适配器只转发数值、固定结果码和会话/操作 ID；core 原始事件可能携带摘要，须按应用内容采集策略管理。请求/响应诊断文件仅由 example 提供，制品不写文件。

## 排障

| 结果或原因 | 检查项 |
|---|---|
| 没有压缩 | 是否获取完整窗口，以及估算 token 是否严格超过触发线 |
| `LLM_COMPACTED` | 模型摘要通过结构、保留率与 token 下降检查 |
| `DETERMINISTIC_COMPACTED` | 已写入本地摘录，查看 `reason` 和 `attempt_reasons` |
| `MODEL_NOT_CONFIGURED` | 摘要模型未配置；需要 LLM 摘要时提供标准配置或由 rail 补齐 |
| `SUMMARY_BUDGET_CONFLICT` | 显式 `model.maxTokens` 低于中间段最低摘要长度；按模型容量协调输入与输出限额 |
| `WINDOW_FILTERED` | 关闭消息/轮数裁剪 |
| `SNAPSHOT_CHANGED` / `BUSY` | 检查同一上下文的并发访问 |
| `NO_COMPRESSIBLE_MIDDLE` / `NO_DECREASE` | 保留消息过多、最近一组过大，或摘要开销抵消节省量 |
| `above_trigger_tokens > 0` | 压缩后仍高于触发线；检查尾部大小及实际模型容量 |

## 从源码构建

在 Solution 仓库根目录执行：

```bash
mvn -Pmechanism -pl :agent-core-ext-context-compression -am clean install
```

Maven 需能解析 Solution 父 POM 及基础框架依赖管理 POM。示例独立构建，运行方式见其 README。

## 许可证

[Apache License 2.0](../../../LICENSE)。
