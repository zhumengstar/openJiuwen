---
title: SkillHub 技能同步与按需访问
description: 配置 SkillHub 目录同步、技能版本、请求就绪检查和按需访问，并接入自定义技能目录源
audience: ai-coding
status: verified
snippets:
  - snippets/skillhub-agent-configuration.java
  - snippets/skillhub-middleware.yml
---

# SkillHub 技能同步与按需访问

SkillHub 中间件同步远端技能目录，下载并校验技能包，再发布可供 Agent 使用的本地快照。
`JiuwenCoreAgentExtHandler` 在执行请求前检查技能是否可用，并按已发布快照刷新 Agent 的技能注册。
技能包采用含 `SKILL.md` 的目录格式；技能选择与执行仍由 Agent 完成。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | 从统一技能中心获取技能，控制可见范围、跟随最新版本或固定版本 |
| ✅ 适用 | 通过轮询、变更通知或管理接口同步技能，而不重启 Agent 服务 |
| ✅ 适用 | 实现 `SkillHubCatalogProvider`，接入企业自建技能源 |
| ❌ 不适用 | 仅使用随应用打包的固定技能；可直接调用 `BaseAgent.registerSkill(path)` |
| ❌ 不适用 | 仅配置基础 handler 就期望自动获得 SkillHub 技能注入；需装配 ext handler |

## 最小完整示例

在任一 Agent 服务工程上叠加以下片段：

| 工件 | 操作 | 目标位置 |
| --- | --- | --- |
| [skillhub-agent-configuration.java](../snippets/skillhub-agent-configuration.java) | 替换或新增 | `service/AgentConfiguration.java`；声明 Agent 与 ext handler Bean |
| [skillhub-middleware.yml](../snippets/skillhub-middleware.yml) | 合并 | `src/main/resources/application.yml`；设置 endpoint、凭证和本地目录 |

handler 接收已构造的 Agent 实例：

```java
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;
import org.springframework.context.annotation.Bean;

@Bean
AgentHandler assistantHandler(ReActAgent assistantAgent) {
    return new JiuwenCoreAgentExtHandler(assistantAgent);
}
```

```yaml
openjiuwen:
  service:
    middleware:
      skillhub:
        enabled: true
        type: openjiuwen
        endpoint: ${SKILLHUB_ENDPOINT:https://swarmskills.openjiuwen.com}
        auth-type: bearer
        encrypted-token: ${SKILLHUB_ENCRYPTED_TOKEN:}
        local-dir: ${SKILLHUB_LOCAL_DIR:./target/skillhub-skills}
        sync:
          poll-enabled: true
          poll-interval: 5m
```

依赖 `com.openjiuwen:agent-service-adapters-agentcore-ext`；自定义目录 Provider 另直接依赖
`com.openjiuwen:agent-service-spec-ext`。版本见[兼容性与依赖坐标](../compatibility.md)。

## 能力点逐个展开

### 1. 同步、发布与请求就绪

Spring 装配时初始化目录和 Provider，并异步发起首次同步。同步解析目录与版本，下载到暂存目录，
校验成功后发布快照；发布与正在执行的技能调用协调，避免请求读到半更新目录。
停止服务时统一关闭同步调度、订阅、Provider 和目录资源。

ext handler 支持 `BaseAgent` 及 `DeepAgent` 内部的 BaseAgent。每次 `query` / `streamQuery`
都先检查技能可用性，再刷新所用 Agent。首次目标尚未满足且没有可用已发布技能时，请求会收到
可重试的 `SKILLS_NOT_READY`，应用启动成功不代表技能已就绪。
同步失败时保留可用的已发布快照；首次目标未满足时，即使关闭周期轮询也会安排恢复重试。
恢复间隔受退避和抖动控制，下限为 30 秒。

### 2. 技能读取与执行通道

`sysOperationId` 指向已在 `Runner.resourceMgr()` 注册的系统操作通道，不能只填写任意 Agent ID。
未设置宿主通道时，`sync.sysop-fallback.enabled=true` 会提供本地通道；禁用该兜底时必须自行提供通道。
DeepAgent 配置的宿主 `SysOperation` 优先保留。使用沙箱执行时，技能元数据通过本地通道读取，
实际执行仍走宿主通道；本地兜底不提供沙箱隔离。

### 3. 可见范围、版本与同步触发

`visible-skills` 指定可见技能 ID；`sync.version-rules` 按 `skill-id` 选择 `LATEST` 或 `PIN`，
`PIN` 需提供精确 `version`。对应的 `visible-skills-file`、`sync.version-rules-file` 支持从文件加载规则。
配置文件路径后以文件内容为准，读取或校验失败不会静默使用内联规则；可见技能文件不能为空。

周期轮询由 `sync.poll-enabled` 控制；Provider 可通过变更订阅触发同步。
设置 `sync.encrypted-admin-token` 并提供能够解密的 `CredentialDecryptor` Bean 后，还可调用：

| 接口 | 作用与结果 |
| --- | --- |
| `POST /manage/skillhub/sync` | 异步受理返回 202；已有同步返回 409；退避中返回 429 和 `Retry-After`；未就绪或投递失败返回 503 |
| `GET /manage/skillhub/report` | 读取运行中及最近完成的同步报告，不访问 Hub、不触发同步；无记录返回 404 |

两者都要求 `X-SkillHub-Admin-Token`；缺失或不匹配返回 401。管理令牌与 Hub 访问令牌分别配置。

### 4. 按需访问

`runtime-access.enabled=true` 独立启用技能检索与单技能获取。
同时开启目录同步时，按需访问读取已发布缓存，不另建 Provider；关闭目录同步且 `type=openjiuwen` 时，
按需访问使用独立 Provider 与缓存。关闭同步时，自定义 `type` 不支持默认按需访问装配。
这项开关不会自动向任意 Agent 注入搜索工具；调用接口见 [runtime-ext API](../api/runtime-ext.md)。

### 5. 自定义技能源

提供唯一的 `SkillHubCatalogProvider` Bean，并将 `type` 设置为自有类型标识。
连接、认证和凭证解密由自定义适配器负责；框架负责同步与发布生命周期。
仅声明 `SkillHubProvider` Bean 不会替换目录同步源。完整实现义务见[能力 Provider SPI](../spi/capabilities.md#skillhub-目录与按需访问)。

## 配置项参考

前缀 `openjiuwen.service.middleware.skillhub`：

- **enabled**：目录同步开关，默认 `false`。
- **type**：目录源类型，默认 `openjiuwen`；自有类型需提供目录 Provider。
- **endpoint**：默认 OpenJiuwen 适配器的服务地址；启用该适配器时必填。
- **auth-type**：默认 `bearer`，也支持 `system-token`。
- **encrypted-token**：Hub 访问令牌密文；留空表示匿名访问，Hub 是否允许匿名由服务端决定。
- **local-dir**：受框架管理的本地技能目录，启用同步时必填；不要手动修改已发布目录。
- **visible-skills / visible-skills-file**：内联技能 ID 列表或外部列表文件。
- **identity-check-url**：默认适配器验证凭证身份的地址，可按 Hub 部署配置。
- **runtime-access.enabled**：按需访问开关，默认 `false`。
- **sync.version-rules / sync.version-rules-file**：内联版本规则或外部规则文件。
- **sync.encrypted-admin-token**：管理接口令牌密文，默认空；缺少该配置或解密器时不装配管理接口。
- **sync.poll-enabled**：周期轮询，默认 `false`。
- **sync.poll-interval / sync.poll-initial-delay**：轮询间隔与首次轮询延迟，默认 `5m` / `30s`。
- **sync.poll-jitter**：调度抖动比例，默认 `0.2`，范围为 `[0, 1)`。
- **sync.metadata-concurrency**：元数据并发数，默认 `2`，必须为正数。
- **sync.publication-drain-timeout**：发布等待在途调用退出的期限，默认 `60s`。
- **sync.max-removals-per-sync**：单次同步的删除数量上限，默认 `10`。
- **sync.sysop-fallback.enabled / sync.sysop-fallback.work-dir**：本地通道兜底，默认 `true`；工作目录默认使用进程目录。

> ⚠️ 以上为技能接入配置。不要依赖暂存文件布局、清理扫描等内部实现细节。

## 坑位与排错

> ⚠️ `SKILLS_NOT_READY`：检查同步报告、Hub 连接、凭证、规则文件及技能包校验结果；不能把应用端口已监听当作技能就绪。

> ⚠️ 配置了 `sysOperationId` 却未注册对应通道：会在准备技能子系统时失败。使用有效宿主通道，或省略该 ID 并启用本地兜底。

> ⚠️ 自定义技能源只实现 `SkillHubProvider`：目录同步不会使用它。实现并注册 `SkillHubCatalogProvider`。

> ⚠️ `encrypted-token` 和管理令牌必须匹配所配置的解密器；解密失败不得降级为匿名访问。凭证不能写入日志、技能内容或 Agent prompt。

## 端到端校验

1. 配置 Hub 地址、所需凭证、可写的 `local-dir` 并启动应用。
2. 等待首次同步完成；启用管理接口时读取同步报告，检查发布结果与技能数量。
3. 发起普通查询和流式查询，确认技能可用且没有 `SKILLS_NOT_READY`。
4. 更新一个技能并触发同步，确认后续请求使用已发布版本；固定版本的技能保持指定版本。
5. 模拟网络失败、损坏包、并发调用和服务重启，确认已发布快照、恢复重试与资源释放符合预期。

## API 锚点

- `com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler`
- `com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider`
- `com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider`
- `com.openjiuwen.service.spec.ext.skill.SkillInvocationReadiness`
- `com.openjiuwen.core.singleagent.BaseAgent`（`registerSkill`）
- `com.openjiuwen.core.singleagent.agents.ReActAgentConfig`（`sysOperationId`）

## See also

- [配置驱动 Agent](config-driven-agent.md)
- [中间件配置](middleware.md)
- [runtime-ext API](../api/runtime-ext.md)
- [能力 Provider 与执行扩展 SPI](../spi/capabilities.md)
- [版本兼容与依赖坐标](../compatibility.md)
