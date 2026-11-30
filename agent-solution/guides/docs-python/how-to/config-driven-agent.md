---
title: 配置驱动装配：运行资源登记与配置消费链
description: runtime 与 Agent 类型无关的托管逻辑——代码构造并登记 Agent 或工作流，配置决定卡片、生命周期与状态后端；含配置来源、优先级与「配置是否真的生效」的检查方法
audience: ai-coding
status: verified
snippets: ../snippets/config-env.sh
---

# 配置驱动装配：运行资源登记与配置消费链

## 两层开发模型：core 语义层 + runtime 服务层

托管逻辑与 Agent 类型无关，分工固定为两层：

```text
core 语义层（agent-core）      代码构造 Agent 或工作流，声明能力
        ↓  运行资源登记
runtime 服务层（本 SDK）        按标识托管，配置决定卡片、生命周期与状态后端
```

**配置不构造 `openjiuwen` agent-core Agent，只选择与暴露**：`openjiuwen` agent-core Agent 由代码构造并登记，配置负责挑出已登记的标识、装配基础 Handler、发布服务。这条边界决定了下面所有配置项的作用范围。

[`config-env.sh`](../snippets/config-env.sh) 是部署启动脚本的**合并片段**，用于显式装载环境变量；不要把它当作 runtime 自动读取 `.env` 的能力。

## 适用场景 / 不适用场景

**适用**：要把一个已经构造好的 Agent 或工作流托管成服务，并用配置决定卡片元数据、生命周期参数与状态后端。

**不适用**：

- 想仅靠 Runtime 的 `application.yml` 构造 Agent —— 本页的服务配置不做这件事。Core 的 Manifest 有独立构造入口，需要宿主显式加载，不能与 Runtime 配置混为一套。
- 业务前缀配置 —— runtime 只绑 `openjiuwen.service` 配置树，未声明的键会被忽略并告警，业务旋钮由宿主自己读。

## 最小装配契约

两层开发模型：**代码构造语义、配置决定暴露**。

```python
from openjiuwen.core.runner import Runner
from openjiuwen.core.runner.resources_manager.base import Error
from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.bootstrap.a2a_app import create_a2a_app
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig

# agent 由语义层构造，card 与 agent_id 使用同一 Agent 的元数据。

# 1. 代码构造并登记运行资源（类型相关）
result = Runner.resource_mgr.add_agent(card, lambda: agent)
if isinstance(result, Error):
    raise RuntimeError(f"Agent registration failed: {result}")

# 2. 装配 Handler（类型无关：标识 + 执行器）
handler = AgentCoreHandler(agent_id, Runner)

# 3. 用配置暴露服务（类型无关）
config = ConfigLoader().load(RuntimeConfig,
                             sources=(ConfigSource(SourceKind.FILE, "resources/application.yml"),))
app = create_a2a_app(handler, name=agent_id, config=config)
```

工作流的注册放进异步 `init_hooks`，不要把上述 Agent 注册语句直接换成模块顶层的 `add_workflow`。完整接线见 [Workflow 指南](workflow-agent.md)。

`AgentCoreHandler` 不区分 Agent 形态：执行期问运行资源「这个标识是不是工作流」，是就走工作流入口，否则走通用智能体入口。装配方不必先分类。

## 能力点逐个展开

### 配置来源与优先级

加载顺序：**配置文件 -> secret 目录 -> 环境变量**，后者覆盖前者。环境变量用双下划线表达层级：

```bash
OPENJIUWEN__SERVICE__LIFECYCLE__SHUTDOWN_TIMEOUT_S=30
```

### 配置树的形态

```yaml
openjiuwen:
  service:
    lifecycle:
      init_fail_fast: true
      shutdown_timeout_s: 30
    credential:
      decryptor: ""
    extensions:
      response_metadata_provider:
        impl: acme_metadata
    a2a_access:
      public_url: https://agent.example.com/a2a/
      json_rpc_path: /a2a
      description: mobile-bank
      version: 1.0.0
      capabilities:
        streaming: true
      skills: []
      default_input_modes: [text]
      default_output_modes: [text]
    a2a:
      push_notifications: false
      max_message_bytes: 104857600
      remote_invocation:
        discovery: static
        endpoints: []
        max_concurrency: 3
        max_queue_size: 0
        max_call_depth: 3
        cancel_on_failure: true
    otel:
      enabled: false
    trajectory:
      link:
        enabled: false
    concurrency:
      max_concurrent_tasks: -1
```

### 凭据

secret 目录里一个文件对应一个值，路径必须最终对应已声明的配置字段。密钥不写进 YAML、不写进代码。runtime **不读 `.env` 文件**：由启动方装进进程（`set -a; . deploy/.env; set +a`，或容器的 `--env-file`）。

### 宿主命名空间与 runtime 配置树分域

`application.yml` 里的 `runtime:` 段是宿主自己的命名空间，由宿主代码读取（示范工程的 `HostConfig` 读它，环境变量再覆盖）；`openjiuwen.service:` 才是 runtime 配置根，由 `ConfigLoader` 绑定。两者不能混写。

**YAML 里不写 `${VAR}` 占位符**：`ConfigLoader` 不做插值，写了只会得到字面量字符串。密钥与端点一律走环境变量或 secret 目录。

## 配置项参考

- **`lifecycle.init_fail_fast`**：启动钩子失败时是否立即失败。
- **`lifecycle.shutdown_timeout_s`**：停机排水上限，默认 30。
- **`credential.decryptor`**：凭据解密器标识，留空即不解密。
- **`extensions.<name>.impl`**：已安装包在对应 entry point 分组中声明的实现名称，例如 `acme_metadata`。注册方法见 [基础设施 SPI](../spi/infrastructure.md)。
- **`a2a_access.*`**：卡片元数据、技能项与能力位，逐项说明见 [A2A](a2a.md)。
- **`a2a.remote_invocation.*`**：远端静态端点、寻址来源、并发、队列、深度与失败取消。当前只实现 `discovery: static`；`dynamic` 会在装配期拒绝。
- **`a2a.max_message_bytes`**：A2A 请求体 `Content-Length` 预检上限；负值关闭预检，完整语义见 [A2A](a2a.md)。
- **`runtime_db.*`**：Task 快照的数据库档，默认关闭。
- **`otel.*`**：OTLP 协议、端点、采样和服务标识；`enabled` 默认 `false`。
- **`trajectory.link.*`**：执行树和审计存储；默认关闭，启用时需要 Redis。
- **`concurrency.max_concurrent_tasks`**：任务级准入上限。整段不写表示不激活；显式 `-1` 表示激活跟踪但不限流。
- **`security.tls.*`**：出站全局 TLS 材料；宿主构造 `OutboundSecurity` 后交给远端 wiring，只有配置对象不会自动建立安全客户端，见 [A2A 指南](a2a.md)。
- **`guardrail.*`**：单实例应用的工具白名单、allow/ask/deny 策略、命令与文件规则，见 [Rail 指南](rails.md)。
- **`agentcore.request_context.enabled`**：将请求身份与快照送入 Core 会话，默认关闭。
- **`a2a.agents.<注册ID>`**：多实例托管的 Card 与远端配置覆盖项；须配合 `create_hosted_a2a_app` 的代码声明使用。

## 坑位与排错

**注意：配置里有，不等于运行时生效。** `ConfigLoader` 只负责读取与绑定，消费方是各自的工厂与装配代码：

| 配置段 | 当前消费方 | 说明 |
|---|---|---|
| `lifecycle.*` | 生命周期装配 | 宿主必须把加载后的配置传进应用工厂 |
| `a2a_access.*` | `create_a2a_app` | 用于卡片、公开地址、技能与能力位；显式关键字参数优先 |
| `a2a.max_message_bytes` | `create_a2a_app` 的消息大小预检 | 只作用于 A2A POST 入口；缺失、非法或超限的 `Content-Length` 返回 413 |
| `a2a.remote_invocation.*` | `remote_wiring` | 只支持静态端点；返回的异步初始化钩子必须挂入组合根 |
| `otel.*` / `trajectory.link.*` | `create_a2a_app` / `create_rest_app` 内的 trajectory 装配 | 两入口共存时应共享装配件；审计管理路由默认不暴露 |
| `concurrency.*` | `concurrency_wiring.build_task_concurrency` | 需要 Redis；产出的 admission 和 tracker 要注入实际入口 |
| REST 业务配置 | 宿主与 `RestChannel` | `create_rest_app` 不会自行读 `application.yml` |
| Redis / secret | 宿主的 wiring | 读到配置不等于已经建好客户端或 Store |

验证方法：沿着 `ConfigLoader -> 宿主 -> 工厂 / wiring` 检查消费链，任一环断开该配置就是死的。

**注意：状态缓存的启用判据是“配置里有没有 middleware 这一段”**，不是某个布尔开关。见 [中间件与状态缓存](middleware.md)。`middleware` 由专门 wiring 读取，不属于 `RuntimeConfig` 的十二个字段。

**注意：配置模型存在不代表所有枚举分支都已实现。** 当前远端寻址的 `dynamic` 分支会明确失败，不能把它当成可部署能力；`static` 端点的 `agent_id`/`url` 必须成对、超时必须为正、标识不得重复。

**注意：登记返回值必须检查。** 运行资源对重复标识返回 `Error` 且保留先登记的实例，不抛异常。

## 端到端校验

```bash
# 1. 配置能否绑定
python -c "
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
print(ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, 'resources/application.yml'),)))
"
# 2. 配置有没有到达对外行为：看卡片
curl -fsS "$BASE_URL/.well-known/agent-card.json"
```

卡片里出现配置声明的技能与描述，才算这段配置真的生效。示范工程用 `test_a2a_app_assembles_with_card_skills` 把这条判据固定下来。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.bootstrap.config.loader.ConfigLoader` / `ConfigSource` / `SourceKind`
- `agent_runtime.bootstrap.config.runtime_config.RuntimeConfig`（十二个字段，见本页“配置项参考”）
- `agent_runtime.bootstrap.remote_wiring` / `concurrency_wiring` / `trajectory`
- `agent_runtime.adapters.outbound.agentcore.handler.AgentCoreHandler`
- `openjiuwen.core.runner.Runner.resource_mgr`

## See also

- [安装、检查与启动](setup-and-run.md)
- [A2A 跨智能体调用机制](a2a.md)
- [中间件与状态缓存](middleware.md)
- [Runtime 公开接口](../api/agent-runtime-python.md)
