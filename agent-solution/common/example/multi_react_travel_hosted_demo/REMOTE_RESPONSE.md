# 远端响应处理

本 Demo 在一个 Runtime 进程内托管两个 ReActAgent。应用导入
`a2a.response.RemoteResponseConfiguration` 与 `RemoteCallbackConfiguration`，
由 Runtime 将同一组无状态 Hook 应用于两个实例。配置为进程级，两实例共享响应策略；
调用归属与远端目录仍按实例隔离。

## 远端响应配置

Agent 通过 OpenJiuwen 的 `RemoteProjectionHook` 和 `RemoteTaskResultHook` 定制远端响应。
两个 Hook 分别控制面向用户的流式展示，以及交给父 Agent 的工具结果；展示隐藏或改写不改变原始远端 Task。
配置位于 `application.yml` 的 `openjiuwen.demo.remote-response` 下，可通过启动参数覆盖，无需额外 Spring profile。

例如，显示远端业务内容但隐藏委派提示，并把 `hotel-summary` Artifact 提取为模型的工具输入：

```text
--openjiuwen.demo.remote-response.projection-enabled=true
--openjiuwen.demo.remote-response.show-delegation=false
--openjiuwen.demo.remote-response.text-prefix=酒店查询：
--openjiuwen.demo.remote-response.result-enabled=true
--openjiuwen.demo.remote-response.result-source=artifacts
--openjiuwen.demo.remote-response.result-artifact-id=hotel-summary
```

| 配置（前缀 `openjiuwen.demo.remote-response.`） | 默认值 | 说明 |
|---|---|---|
| projection-enabled | false | 注册自定义展示 Hook |
| show-artifacts | true | 展示远端业务 Artifact |
| show-status | true | 展示远端状态消息 |
| show-delegation | true | 展示委派提示，包括链式透传的同类提示 |
| text-prefix | 空 | 为可见内容追加前置 TextPart，例如远端业务的名称 |
| result-enabled | false | 注册自定义工具结果 Hook |
| result-source | artifacts | 从 artifacts、status 或 history 提取结果 |
| result-artifact-id | 空 | artifacts 来源下仅提取指定 Artifact；空值表示全部 |

两个 Hook 可独立启用；未启用时由 Runtime 使用对应的默认策略。
展示 Hook 显式复用 `DefaultRemoteProjection` 的来源和状态标签，在新 Parts 列表中添加前缀。
`show-delegation` 根据 `Artifact.metadata.agentEvent.type=delegation` 识别提示，并优先于 `show-artifacts`。
这些展示配置只在 Runtime 实际产生展示事件时生效，不为非流式 Task 补造历史事件。

结果 Hook 按所选来源的原始列表顺序拼接 TextPart，将 DataPart 序列化为 JSON，忽略 FilePart。
`status` 读取当前状态消息；`history` 读取历史消息，包括用户与 Agent 消息。
它不添加分隔符，不按展示标签过滤，不自动回退到其他来源。
所选来源没有文本或数据时返回空字符串；该空字符串就是提供给父 Agent 的业务结果。
选择 Artifact ID 时，应使用远端原始 Task 中的 ID，而非展示投影后的 ID。

成功判定、并行工具归位、中断恢复和错误传播由 Runtime 负责。
Hook 不修改输入对象、不保存跨调用状态，也不自行重发请求。

## 异步回调

需要异步返回的远端服务可配置回调调用策略：

```text
--openjiuwen.demo.remote-response.callback-enabled=true
--openjiuwen.demo.remote-response.callback-url=http://caller-host:8092/a2a/push-notifications/callback
--openjiuwen.service.a2a.push-notifications=true
```

| 配置（同一前缀） | 默认值 | 说明 |
|---|---|---|
| callback-enabled | false | 为出站调用设置回调信息 |
| callback-url | 无 | 必填，远端可访问的当前调用方回调基础地址 |
| callback-agent | 空 | 仅对指定远端注册名使用回调；空表示所有远端 |
| callback-token | 空 | 可选回调凭据，可用环境变量 `OPENJIUWEN_DEMO_REMOTE_RESPONSE_CALLBACK_TOKEN` 提供 |

需同时配置 Runtime 的公开地址、远端允许回调的主机等已有部署选项。
回调策略使用真实 `A2ARemoteAgentClient`，保留请求内容、流式标志及调用观察者，
并向该 Client 传入同一个结果 Hook。SDK 聚合和回调结算仍由框架处理。

## 构建依赖

使用提供响应 Hook SPI 的 Runtime 0.1.4、Core 0.1.17 和 agentcore-ext 0.1.3。
构建环境中的 `agent-service-app` 制品必须实际包含 `RemoteProjectionHook`、
`RemoteTaskResultHook` 和 `DefaultRemoteProjection`；早期同版本缓存可能尚未包含这些接口。

从 solution 仓根目录运行：

```text
mvn -f common/example/multi_react_travel_hosted_demo/pom.xml -Dmaven.test.skip=true package
```

## Hosted 实例配置

继续通过 `/a2a/agents/<agentId>` 或 Query 请求体的 `agent_id` 选择实例。
每个发起异步回调的实例需声明自己的
`openjiuwen.service.a2a.agents.<agentId>.remote-agents`。
例如：

```yaml
openjiuwen:
  service:
    a2a:
      agents:
        agent-a:
          remote-agents:
            - name: travel-hotel
              url: http://hotel-host:8091
        agent-b:
          remote-agents:
            - name: travel-hotel
              url: http://hotel-host:8091
```

`callback-url` 填不含实例 ID 的基础路径，例如
`http://caller-host:18096/a2a/push-notifications/callback`。
绑定实例远端目录时，回调策略追加 `/<agentId>`，使回调进入对应实例。
仅使用全局目录不能确定回调归属，会拒绝发送回调调用。

原有 `openjiuwen.demo.hosted.remote-caller-mode=legacy-global` 用于展示仅支持全局目录的旧 Caller。
该 Caller 同样接收结果 Hook，但不支持实例目录绑定，也不能与上述异步回调策略同时启用。
