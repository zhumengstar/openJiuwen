---
title: 用 HarnessConfig 声明式构造 DeepAgent
description: 使用 agent-core-java 的 HarnessConfig YAML 加载并构造 DeepAgent，并区分它与 runtime application.yml 的职责
audience: both
status: verified
---

# 用 HarnessConfig 声明式构造 DeepAgent

`HarnessConfig` 是 agent-core-java 的 DeepAgent 声明格式。`HarnessConfigLoader` 解析 YAML，
`HarnessConfigBuilder` 生成配置，宿主再创建并配置 Agent。当前 Builder 接通 identity Prompt、
语言、Rail 和权限等字段；Schema 中声明了字段不代表已经完整装配。它与 runtime 的
`application.yml` 分工不同，后者选择并托管已经构造或注册的 Agent。

## 适用场景 / 不适用场景

适合需要将 DeepAgent 的 Prompt、工作区和内置资源清单版本化，或由宿主显式选择某个 Harness 配置并构造 Agent。不适合 ReActAgent、WorkflowAgent 或任意通用 Agent 的零代码生成；也不应把 Harness YAML 当作 Spring Boot 自动装配文件。

## 最小装配契约

在应用自己的受控资源目录保存 `harness-agent.yml`：

```yaml
schema_version: harness_config.v0.1
id: research-agent
name: Research Agent
description: 在受限工作区整理研究材料
prompts:
  sections:
    - name: identity
      content:
        cn: 只在工作区内读取和维护研究材料
resources:
  rails:
    - type: builtin
      name: task_planning
language: cn
max_iterations: 12
```

由 Java 组合根显式加载，并继续通过 runtime Handler 托管：

```java
import java.nio.file.Path;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.harness_config.HarnessConfigBuilder;
import com.openjiuwen.harness.harness_config.HarnessConfigLoader;
import com.openjiuwen.harness.harness_config.ResolvedHarnessConfig;
import com.openjiuwen.harness.schema.DeepAgentConfig;
import com.openjiuwen.harness.schema.config.DeepAgentConfigConverter;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

DeepAgent createHarnessAgent(Model model, Path workspaceRoot) {
    Path root = workspaceRoot.toAbsolutePath().normalize();
    ResolvedHarnessConfig resolved = HarnessConfigLoader.load(
            Path.of("config/harness-agent.yml"), null, root);
    DeepAgentConfig config = HarnessConfigBuilder.build(resolved, model, root);
    if (resolved.getConfig().getMaxIterations() != null) {
        config.setMaxIterations(resolved.getConfig().getMaxIterations());
    }
    AgentCard card = new AgentCard(resolved.getConfig().getId(),
            resolved.getConfig().getName(), resolved.getConfig().getDescription());
    return HarnessFactory.createDeepAgent(card,
            DeepAgentConfigConverter.toRuntime(config), null);
}

AgentHandler createHandler(DeepAgent agent) {
    return new JiuwenCoreAgentHandler(agent);
}
```

示例中的 `Model` 和工作区由组合根提供；不要把 API key 写入 Harness YAML。
Builder 返回 `com.openjiuwen.harness.schema.DeepAgentConfig`，先通过公开的
`DeepAgentConfigConverter.toRuntime(...)` 转为工厂接收的
`com.openjiuwen.harness.schema.config.DeepAgentConfig`，再由 `HarnessFactory` 创建 Agent。
这样模型、Prompt 和迭代限制在内部 ReActAgent 构造时生效，默认工具、Rail 与权限也走完整初始化。
宿主结束使用后调用 `agent.close()`；Spring Bean 可声明 `destroyMethod = "close"`。
需要补充 TaskLoop、Skill 或 MCP 时，在转换后的配置上按 [DeepAgent 指南](deepagent.md)
程序化装配，不要把两套配置类型直接互换。

## 能力点逐个展开

### 加载与构造

`HarnessConfigLoader.load(Path, params, workspaceRoot)` 解析 YAML 和 Prompt 模板，返回
`ResolvedHarnessConfig`；后两个参数可通过重载省略。`HarnessConfigBuilder.build(resolved, model, workspaceRoot)`
返回配置对象，不直接返回 `DeepAgent`，也不会注册 Runner 或创建 Spring `AgentHandler`。
示例转换配置后交给工厂创建，而不是先用默认配置创建 Agent 再修改配置。
工作区使用宿主显式传入的 `Path`；示例另外映射 `max_iterations`，因为当前 Builder 不自动复制该字段。

### Prompt、工作区与资源

`prompts.sections` 中名为 `identity` 的段经语言选择和模板渲染成为 system prompt。
Loader 将其他文本段和文件段保存在 `ResolvedHarnessConfig.extraSections/fileSections`，
当前 Builder 不自动把它们写入工作区。`workspace_root` 模板变量来自显式参数，未提供时使用
YAML 所在目录；这不等于 `workspace.root_path` 已被应用为 Agent 工作区。

当前 `resolveTools(...)` 返回空列表，Builder 也未完整映射 Skill/MCP、文件段、迭代与完成时限。
需要这些能力时通过对应的程序化公开配置明确装配并校验，不把加载成功视为资源已经可用。

### 内置资源与扩展资源

Rail 内置名称包含 `task_planning`；其他名称可由
`HarnessConfigBuilder.HarnessRailProvider` 提供，通过 `registerRailProvider(...)` 显式注册或
Java `ServiceLoader` 发现。`package` Rail 仅允许受信任的 `com.openjiuwen.*` 类型，
且必须继承 `DeepAgentRail` 并提供无参构造。业务自定义 Rail 优先显式 Provider 注册。
当前没有 `HarnessToolProvider` 公共接口，Tool 声明不能照搬 Rail 的发现机制。

### 配置发现

实现 `HarnessConfigRegistry.ConfigPathProvider` 的 `id()` 和 `getConfigPath()`，通过
`ServiceLoader` 供 Registry 发现；名称、版本和包名有默认方法可覆写。
Registry 生成 `HarnessConfigInfo`，可按 ID 加载、启用或禁用配置。
应用只有需要插件发现时才使用这组 SPI；单个服务可直接以明确 `Path` 加载。

当前 `Registry.load(...)` 内部仍使用先创建默认 Agent 再 configure 的路径，存在下文所述
内部配置与初始化限制。需要完整装配时，用 `Registry.get(id).getConfigPath()` 取得已启用配置的
路径（先检查 `get(id)` 是否为空），再按本页 Loader → Builder → 配置转换 → 工厂的流程创建。
`invalidateCache()` 只清理发现缓存，不会重建已经运行的 Agent。

## 配置项参考

- **`schema_version`**：Harness 格式标识；当前稳定格式为 `harness_config.v0.1`。
- **`id` / `name` / `description`**：生成 `AgentCard` 的身份与描述；服务路由 ID 仍要与 runtime 装配保持一致。
- **工作区**：由宿主将受控 `Path` 显式传入 Loader/Builder；不依赖 `workspace.root_path` 自动生效。
- **`prompts.sections[]`**：`identity` 是 system prompt；其他段和 `file` 段只解析保留，不自动写文件。
- **`resources.rails[]`**：Rail 资源，`type` 支持 `builtin`、`entry_point` 或受限 `package`。
- **`language`**：Prompt 语言和配置语言，默认 `cn`。
- **`max_iterations`**：Schema 接收，当前示例由宿主显式复制到 Agent 配置。
- **`permissions`**：受限工具权限策略；上线前按工作区、命令和敏感操作做拒绝测试。

> ⚠️ `resources.tools/skills/mcps`、`completion_timeout` 等 Schema 字段不能仅因可解析就视为
> 当前 Builder 已接线；完整资源和任务循环按程序化配置装配。`openjiuwen.service.*` 不属于 HarnessConfig。

## 坑位与排错

> ⚠️ Loader 返回解析结果，Builder 返回配置；转换配置并交给工厂创建 Agent 后，再注册或交给 Handler 托管。
> 不要把 `new DeepAgent(card)` 后调用 `configure(legacyConfig)` 等同于重新构造内部 ReActAgent；
> 当前该路径不会重新应用内部 Prompt、迭代限制，也不会执行完整的初始化流程。

正确：Harness YAML 负责一个 DeepAgent 的语义构造，runtime `application.yml` 负责服务端口、Handler、A2A 和中间件。

错误：只把 `harness-agent.yml` 放进 resources 就期待 Spring 自动发布服务，或在其中写 `openjiuwen.service.*`。

> ⚠️ `package`/`entry_point` 会创建可执行 Java 对象。配置来源必须可信，并在升级后重新运行构造与权限测试。

## 端到端校验

1. 在单测中加载 YAML，断言 identity Prompt、模板参数和资源声明符合预期。
2. 调用 Builder、转换配置并通过工厂创建 Agent，验证 Prompt、Rail、显式迭代限制和模型已生效；未知 Rail 名明确失败。
3. 用临时工作区验证显式路径及文件段仅被解析；未接线的 Tool/Skill/MCP 不得写成已装配。
4. 将构造结果交给 `JiuwenCoreAgentHandler`，再运行 `/v1/query` 与 A2A wire 测试。
5. 配置升级或 Provider 版本变化后，重跑构造、权限、并发和资源释放测试。

## API 锚点

- `com.openjiuwen.harness.harness_config.HarnessConfig`
- `com.openjiuwen.harness.harness_config.HarnessConfigLoader`
- `com.openjiuwen.harness.harness_config.ResolvedHarnessConfig`
- `com.openjiuwen.harness.harness_config.HarnessConfigBuilder`
- `com.openjiuwen.harness.harness_config.HarnessConfigRegistry.ConfigPathProvider`
- `com.openjiuwen.harness.harness_config.HarnessConfigBuilder.HarnessRailProvider`
- `com.openjiuwen.harness.schema.DeepAgentConfig`
- `com.openjiuwen.harness.schema.config.DeepAgentConfigConverter`
- `com.openjiuwen.harness.schema.config.DeepAgentConfig`
- `com.openjiuwen.harness.factory.HarnessFactory`
- `com.openjiuwen.harness.harness_config.HarnessConfigRegistry`
- `com.openjiuwen.harness.harness_config.HarnessConfigInfo`
- `com.openjiuwen.harness.deep_agent.DeepAgent`

## See also

- [配置驱动 Agent 服务](config-driven-agent.md)
- [DeepAgent 指南](deepagent.md)
- [Tool 指南](tools.md)
- [Rail 指南](rails.md)
- [能力 Provider SPI](../spi/capabilities.md)
