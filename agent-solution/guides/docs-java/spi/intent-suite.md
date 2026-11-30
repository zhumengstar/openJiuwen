---
title: Intent Suite SPI
description: 替换意图目录初始化、候选匹配、结果动作和任务数量识别策略
audience: both
---

# Intent Suite SPI

Intent Suite 提供四个由应用实现的策略接口。它们通过 Builder、目录注册项或上层能力显式传入，不使用 Java `ServiceLoader`，也不会仅因声明成 Spring Bean 就被 `IntentSuite` 自动发现。

## 扩展点

| 接口 | 核心方法 | 装配位置 | 实现责任 |
| --- | --- | --- | --- |
| `IntentInitializer` | `initialize(config, catalog)` | `IntentSuite.Builder.initializer(...)` | 把一个完整目录版本转换成 `InitializedIntents` |
| `IntentMatcher` | `match(context)` | `IntentSuite.Builder.matcher(...)` | 按优先顺序返回当前快照中的原始 `IntentDefinition` |
| `IntentResultFunction` | `apply(context)` | `CustomIntentRegistration` 或初始化后的定义 | 为已选意图同步生成 `IntentAction` |
| `TaskCountRecognizer` | `recognize(context)` | 使用任务数量判断的上层能力显式注入 | 返回 `SINGLE`、`MULTIPLE` 或 `UNKNOWN` |

## 契约要点

### IntentInitializer

初始化器接收静态配置和一次完整的 `IntentCatalogInput`，必须返回完整、非空的 `InitializedIntents`。同一目录中 ID 不能重复，匹配意图需要描述，结果绑定必须完整。不要把它实现成后台增量更新器；目录发布的原子性由 `IntentSuite.replaceCatalog(...)` 管理。

### IntentMatcher

匹配器只能返回当前 `IntentExecutionContext` 目录快照中已有的 `IntentDefinition`，并按候选优先级排序；无匹配返回空列表。实现需要遵守 `matchThreshold`、`maxCandidates` 等配置约束，并把下游超时或不可用转换成明确的 `IntentMatchException`，不要悄悄选择一个不相关意图。

### IntentResultFunction

结果函数在意图被选定后同步执行，并返回模块定义的 `IntentAction`。它可以返回本地结果、远端委派或交互动作，但不能返回 `null` 伪装成功。需要网络 I/O 时，应由实现自行设置有限超时，并以 `IntentResultException` 报告失败。

### TaskCountRecognizer

任务数量识别只判断一条业务输入包含一个、多个还是无法确定的任务，不返回意图候选。`TaskCountContext` 只包含受限的业务消息投影、会话标识和白名单属性；实现者负责 I/O 超时、敏感信息控制和稳定降级。

## 默认实现与替换边界

- `DefaultIntentInitializer` 支持 Agent Card、自定义意图和兜底意图，并过滤不支持文本输入的远端 Skill。
- `RerankerIntentMatcher` 使用 core `Reranker` 完成匹配，支持阈值、歧义间隔和候选上限。
- `A2ADelegateIntentResultFunction` 把 Agent Card 意图转换成远端委派动作。

默认实现满足需求时直接装配，不必再包一层。需要替换时，优先只替换一个策略，并用同一目录输入对默认实现和自定义实现做契约对照。

## 契约测试

至少覆盖空目录、重复 ID、无匹配、单一命中、阈值边界、歧义候选、兜底、下游超时、异常映射、目录替换并发和 `fork()` 后目录隔离。自定义匹配器还应验证它不会返回快照外对象或超过候选上限。

## API 锚点

- `com.openjiuwen.agents.intent.spi.IntentInitializer`
- `com.openjiuwen.agents.intent.spi.IntentMatcher`
- `com.openjiuwen.agents.intent.spi.IntentResultFunction`
- `com.openjiuwen.agents.intent.spi.TaskCountRecognizer`
- `com.openjiuwen.agents.intent.model.InitializedIntents`
- `com.openjiuwen.agents.intent.model.TaskCountContext`
- `com.openjiuwen.agents.intent.model.TaskCountDecision`

## See also

- [Intent Suite API](../api/intent-suite.md)
- [通用契约测试](contract-testing.md)
