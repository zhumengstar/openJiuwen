# Agent Bus Runtime demos

该目录包含 caller 和 callee 两个独立的 Spring Boot Runtime，分别使用自己的业务 Handler。

| 模块 | 默认端口 | 默认 serviceId | 用途 |
| --- | --- | --- | --- |
| `agent-bus-consumer-caller-demo` | 18080 | `agent-bus-consumer-caller-demo` | 源 Runtime；收到请求后通过 `a2a_delegate` 调用 `target-agent` |
| `agent-bus-consumer-callee-demo` | 18081 | `agent-bus-consumer-callee-demo` | 目标 Runtime；提供普通、流式、INPUT_REQUIRED 和 client-tool 续接场景 |

## 注册中心（RDC 统一 API v2）

caller/callee 通过 bus-consumer 自带的 RDC 统一 API v2 客户端做发现（FEAT-048 v2），
宿主不再依赖任何注册中心 SPI 或实现制品（`agent-registry-*` 已废弃，无需构建参数选择实现）。
[公共 RDC 配置](config/rdc.yml) 供 caller/callee 加载，发现面配置为
`openjiuwen.service.bus.consumer.registry-base-url`（RDC 统一 API v2 地址）与
`openjiuwen.service.bus.consumer.registry-token`（Bearer 凭据，caller 角色开启时必填）。

Nacos 等后端是 RDC 服务端自身的后端选择（如 `--openjiuwen.registry.backend=nacos`），
对 caller/callee 透明；客户端只感知 RDC 统一 API v2 的地址与凭据。

Bus 开关、Broker、Relay 等公共配置沿用各模块的 `application.yml`。
Bus 默认开启，启动前需准备相应服务。

前置条件：JDK 17、Maven，以及已安装或可从制品仓解析的 Runtime 与 Runtime 扩展制品。
下文命令均在本 README 所在目录执行。Runtime 接入与配置项详见
[bus-consumer 接入指南](../../agent-runtime-ext-java/doc/guides/agent-bus-consumer-integration.md)。

构建（同时执行已有 Handler 单元测试）：

```bash
mvn clean package
```

准备 RDC、Broker 和 Relay 后分别启动，`RDC_BASE_URL` 可指定 RDC 地址（默认 `http://127.0.0.1:8092`），
`RDC_REGISTRY_TOKEN` 注入统一 API 的 Bearer 凭据：

```bash
java -jar agent-bus-consumer-callee-demo/target/agent-bus-consumer-callee-demo-0.1.2.jar \
  --spring.config.additional-location=file:./config/rdc.yml

java -jar agent-bus-consumer-caller-demo/target/agent-bus-consumer-caller-demo-0.1.2.jar \
  --spring.config.additional-location=file:./config/rdc.yml
```

上述两个命令分别在两个终端运行。不指定外部配置时，模块内的默认配置也使用 RDC。

用于 Runtime A → Runtime B 验证时，RDC 至少需要以下映射：

```text
caller-agent -> agent-bus-consumer-caller-demo -> http://127.0.0.1:18080
target-agent -> agent-bus-consumer-callee-demo -> http://127.0.0.1:18081
```

不启用 `openjiuwen.service.registry.registration.enabled`：本演示不向 RDC 注册实例，
服务和 Agent 映射仍按 RDC 原有方式（服务端配置/对账）维护。

## Nacos 后端

BUS 演示不再直连 Nacos：原 `agent-registry-nacos` SPI 实现已随注册中心 SPI 一起废弃，
caller/callee 的发现面只走 RDC 统一 API v2。需要 Nacos 后端时，在 RDC 服务端以
`--openjiuwen.registry.backend=nacos` 启动即可，客户端配置与 `config/rdc.yml` 完全一致。

## Demo 业务场景

自研 RDC 模式运行 agent-client S1–S13 时，将 `demo-a2a-agent-a` 和默认 Agent 映射到 callee 即可；caller 进程
用于独立验证 Runtime 间调用，不参与 client → Gateway → Runtime 的目标侧业务模拟。

自研 RDC 模式下，S1–S13 推荐映射：

```text
demo-a2a-agent-a -> agent-bus-consumer-callee-demo -> http://127.0.0.1:18081
travel-hotel     -> agent-bus-consumer-callee-demo -> http://127.0.0.1:18081
```

以上逻辑 ID 映射属于 RDC 服务端配置，客户端目标 ID 与映射保持一致。

`CalleeAgentHandler` 实现目标端业务模拟：普通/流式返回、client tool 多轮、
`user_input` 续传以及 trace/agentId 透传验证。`CallerAgentHandler` 只负责发起
`a2a_delegate` 并在 `runtime.remoteToolResults` 到达后收口。

**已知行为口径（有意设计，非遗漏）**：client tool 多轮中断序列（如 readPage→submitOrder
两段中断）只在**流式路径**（`SendStreamingMessage`）实现；**同步路径**（`SendMessage`）
首轮即直接 `TASK_STATE_COMPLETED`，不产生中断轮次——验证多段 client-tool 序列须走流式。
