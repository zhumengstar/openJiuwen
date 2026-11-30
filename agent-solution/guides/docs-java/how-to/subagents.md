---
title: 为 DeepAgent 配置 SubAgent
description: 使用 DeepAgentConfig 和 SubAgentConfig 声明受限的进程内子 Agent，并保持工作区与权限边界
audience: both
status: verified
---

# 为 DeepAgent 配置 SubAgent

SubAgent 是 `DeepAgent` 任务循环中的可选委派执行单元；它不是一个独立的 `agent-core-java` 服务，也不是可以脱离 `HarnessFactory` 随意 `new` 出来的通用 Agent。

## 适用场景 / 不适用场景

适合将研究、规划、代码检查或验证等相对独立的子任务交给受限执行单元。不适合用 SubAgent 代替 Workflow 的确定性分支，也不适合把不受信任的任意工具集合直接继承给所有子 Agent。

## 最小完整示例

可复制的配置片段见 [DeepAgent SubAgent 片段](../snippets/deepagent-subagents.java)。核心接线是：

```java
import java.util.List;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;

DeepAgentConfig config = DeepAgentConfig.builder()
        .subagents(List.of(SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id("reviewer").name("reviewer")
                        .description("审校交付物").build())
                .systemPrompt("审校交付物文本，不直接操作文件。")
                .role("review")
                .executionMode("ephemeral")
                .build()))
        .build();
DeepAgent agent = HarnessFactory.createDeepAgent(config);
```

示例通过 `SubAgentConfig` 声明子 Agent；名称是业务角色标识，不是需要框架发现的工厂名。

## 能力点逐个展开

### 声明 SubAgent

`com.openjiuwen.harness.subagents.SubAgentConfig` 负责描述 `AgentCard`、提示词、迭代限制、Tool、Rail、MCP、工作区和 `executionMode`。`DeepAgentConfig.subagents` 接收子配置清单。

### 使用内置工厂

当前 core 提供 `com.openjiuwen.harness.subagents` 下的多类工厂；普通声明路径使用
`SubAgentConfig` 并由 `DeepAgentConfig.subagents` 交给 Harness 装配。
当前没有 `SubAgentRegistry` 公共类型，不能据此生成注册调用；使用具体工厂时按其真实公开签名接入。

### 权限与工作区

子 Agent 默认继承受限的工作区边界；使用 `workspacePath`、`restrictToWorkDir`、Tool 和 Rail 时要明确允许的目录和动作。`DeepAgentConfig` 的权限、租户隔离和临时目录 TTL 应由宿主统一配置。

### 会话传递与中断恢复

回调依赖 `AgentSessionApi`，不把父子会话统一强转为 `AgentSession`。经框架委派路径执行时，
验证子 Agent 能读取应传递的环境和租户；`getEnvs()` 只复制顶层 Map，不能据此推断嵌套对象已经隔离。
共享请求级对象应遵守其并发约束，应用无需为框架已处理的环境传递另写搬运逻辑。

子 Agent 中断可能在同一外层工具调用下包含多个请求，`toolCallId` 与内层 `interruptId` 可以不同。
恢复应定位对应待决请求并保留父子调用关系；不要只取第一个请求或把同一答案广播为所有确认。
具体两层状态结构与回复输入见 [Rail 与工具中断](rails.md)。

## 配置项参考

- **`DeepAgentConfig.subagents`**：子 Agent 配置列表。
- **`SubAgentConfig.executionMode`**：子任务执行模式；默认值为 `ephemeral`。
- **`DeepAgentConfig.enableAsyncSubagent`**：是否启用异步子 Agent 调度。
- **`DeepAgentConfig.addGeneralPurposeAgent`**：是否显式加入通用用途子 Agent；默认关闭。
- **`workspacePath` / `restrictToWorkDir`**：工作区路径与目录限制，不使用本机绝对路径作为公共示例。

## 坑位与排错

> ⚠️ 直接 `new DeepAgent` 可能跳过默认工作区、Rail、权限和子 Agent 装配。先通过 `HarnessFactory` 构造，再将已构造实例交给 runtime Handler。

正确：一个子任务一个明确角色、工具和目录边界。

错误：把主 Agent 的所有 Tool、凭证和工作区无条件复制给每个 SubAgent。

## 端到端校验

1. 验证没有配置 SubAgent 时基础 DeepAgent 仍能运行。
2. 配置一个受限 SubAgent，确认委派、结果回传和失败语义。
3. 验证异步模式下并发上限、取消和服务停止行为。
4. 尝试访问工作区之外的文件，确认权限边界生效。
5. 并发运行不同租户/会话，确认父子环境正确传递且状态、工作区和回复不串用。
6. 触发多层中断，以正确、错误及重复 ID 提交回复，验证待决项定位、状态保存、流结束和副作用幂等。

## API 锚点

- `com.openjiuwen.harness.deep_agent.DeepAgent`
- `com.openjiuwen.harness.factory.HarnessFactory`
- `com.openjiuwen.harness.schema.config.DeepAgentConfig`
- `com.openjiuwen.harness.subagents.SubAgentConfig`

## See also

- [DeepAgent 指南](deepagent.md)
- [工程目录结构](../conventions/project-structure.md)
- [Sandbox 沙箱](sandbox.md)
- [Memory 与会话状态](memory.md)
