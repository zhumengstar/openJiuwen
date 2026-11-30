---
title: Intent Suite API
description: 使用 IntentSuite 构建、更新和执行意图目录，并理解配置、目录和决策模型
audience: both
---

# Intent Suite API

Intent Suite 是 `agent-core-ext-intent-suite` 提供的意图解析组件。它把 Agent Card 和应用自定义意图整理成一个不可变目录快照，再通过可替换的匹配器选出意图并执行该意图绑定的结果函数。它不是 `WorkflowAgent` 多 workflow 模式的别名，也不会自动扫描 Spring Bean 或服务描述文件。

## 核心入口

| 类型 | 作用 |
| --- | --- |
| `IntentSuite` | 构建意图套件、原子替换完整目录、解析一次请求和读取当前快照 |
| `IntentSuiteConfig` | 设置匹配阈值、歧义间隔、最大候选数、歧义处理策略和扩展选项 |
| `IntentCatalogInput` | 一次目录替换的完整输入，包含 Agent Card、自定义意图和可选兜底意图 |
| `CustomIntentRegistration` | 绑定自定义意图 ID、描述和 `IntentResultFunction` |
| `IntentDefinition` | 初始化后的意图及其结果函数和参数 |
| `IntentDecision` | 一次解析的状态、命中意图、动作、消息和歧义候选 |
| `IntentCatalogSnapshot` | 当前目录版本及初始化结果的不可变快照 |

## 创建与更新

`IntentSuite.builder(IntentSuiteConfig)` 要求显式设置 `IntentInitializer` 和 `IntentMatcher` 后再调用 `build()`。构建时会创建版本号为 0 的空目录；目录内容通过 `replaceCatalog(IntentCatalogInput)` 整体替换，不提供逐条就地修改。

```java
IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
        .initializer(new DefaultIntentInitializer())
        .matcher(new RerankerIntentMatcher(reranker))
        .build();

long version = suite.replaceCatalog(catalogInput);
IntentCatalogSnapshot snapshot = suite.snapshot();
```

`replaceCatalog(...)` 会先完成初始化和校验，再一次性发布新快照。意图 ID 必须唯一；参与匹配的意图必须有非空描述；所有意图都必须绑定结果函数和结果参数。更新失败时，调用方仍能读取上一个完整快照。

## 执行与隔离

`resolve(Map<String, Object> inputs, Map<String, Object> kwargs)` 使用调用开始时可见的目录快照完成匹配和结果生成，返回 `IntentDecision`。`inputs` 必须包含非空字符串 `semantic`；`SESSION_ID_KWARG` 是在 `kwargs` 中传递会话标识的标准键。

`fork()` 复用原套件的配置、初始化器和匹配器，但创建独立的空目录。后续在两个套件上调用 `replaceCatalog(...)` 不会互相影响；有状态的自定义初始化器或匹配器是否能够安全共享，仍由实现者负责。

## 配置边界

- `matchThreshold` 和 `ambiguityMargin` 必须在 `[0, 1]` 范围内。
- `maxCandidates` 至少为 2。
- `DisambiguationStrategy.USER` 把歧义选择留给用户；`MODEL` 允许当前 Agent Loop 选择，无法选择时再向用户确认。
- `extensionOptions` 只用于向自定义 SPI 传递不可变扩展参数，不应装入凭据或可变运行状态。

## API 锚点

- `com.openjiuwen.agents.intent.api.IntentSuite`
- `com.openjiuwen.agents.intent.api.IntentExecutionContext`
- `com.openjiuwen.agents.intent.model.IntentSuiteConfig`
- `com.openjiuwen.agents.intent.model.IntentCatalogInput`
- `com.openjiuwen.agents.intent.model.IntentCatalogSnapshot`
- `com.openjiuwen.agents.intent.model.CustomIntentRegistration`
- `com.openjiuwen.agents.intent.model.IntentDefinition`
- `com.openjiuwen.agents.intent.model.IntentDecision`
- `com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer`
- `com.openjiuwen.agents.intent.matcher.RerankerIntentMatcher`

## See also

- [Intent Suite SPI](../spi/intent-suite.md)
- [Java API 总览](overview.md)
- [Rail 与工具中断](../how-to/rails.md)
