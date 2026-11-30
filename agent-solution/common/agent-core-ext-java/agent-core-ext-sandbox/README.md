# agent-core-ext-sandbox

外部沙箱通用接入框架：让 agent-core-java 的沙箱模式（`SysOperation` + `OperationMode.SANDBOX`）连接**已经启动好的**外部沙箱。
接入一种新沙箱只需实现一个连接器接口，其余工作由框架完成。

AIO 和 jiuwenbox 由 agent-core-java 内置，不在本模块范围内。

## 能做什么

| 能力 | 说明 |
| --- | --- |
| 连接器 SPI | `SandboxConnectorFactory` + `SandboxConnector`。只有 `exec`（执行命令）必须实现，文件、代码等能力按需声明 |
| 通用 Provider | `ConnectorShellProvider` / `ConnectorFsProvider` / `ConnectorCodeProvider` 实现 core 的 shell / fs / code 全部方法，所有沙箱类型共用 |
| shell 补齐 | 连接器没有声明的能力，自动用命令补齐：base64 读写文件（48KB 分块）、`find` 列目录和搜索、写临时文件执行代码 |
| 连接型 Launcher | `launcher_type=connect`：只连接、不创建、不销毁；拒绝 SESSION 隔离 |
| 注册 | `ExternalSandboxes.registerAll()` 通过 ServiceLoader 自动发现连接器，或 `register(factory)` 手动注册 |

业务侧调用方式与 core 内置沙箱完全一致：`sysOperation.shell()/fs()/code()`，以及挂到 Agent 上的 SysOperation 工具。

与直接基于 core 对接相比：

| 工作项 | 直接基于 core | 基于本框架 |
| --- | --- | --- |
| 需要实现的内容 | 3 个 Provider，约 15 个方法 | 1 个连接器，必选方法只有 `exec` |
| 方法名和参数名 | 必须与 core 的反射分派完全一致，写错到运行时才失败 | 连接器是普通接口，写错编译期报错 |
| 文件操作和代码执行 | 沙箱没有原生 API 时需要自己用命令拼 | 由 shell 补齐自动完成 |
| 结果、错误码和流式输出 | 自己封装 | 由框架统一封装 |
| Launcher | 往往需要自己写 | 直接复用 `connect` |

## 接入一种新沙箱

1. 引入依赖：

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-sandbox</artifactId>
    <version>${revision}</version>
</dependency>
```

2. 实现连接器，只有 `exec` 是必须的：

```java
public final class MyConnectorFactory implements SandboxConnectorFactory {
    @Override
    public String sandboxType() {
        return "my-sandbox";               // 只允许 [a-z0-9-]
    }

    @Override
    public void validate(ConnectSpec spec) {
        spec.requireString("endpoint");    // 首次连接前校验 extra_params，不访问网络
    }

    @Override
    public SandboxConnector create(ConnectSpec spec) {
        return new MyConnector(spec.sandboxId(), spec.requireString("endpoint"));
    }
}

final class MyConnector implements SandboxConnector {
    @Override
    public Set<Capability> capabilities() {
        return Set.of();                   // 不声明可选能力，文件和代码全部走 shell 补齐
    }

    @Override
    public CompletableFuture<CommandOutput> exec(CommandSpec spec) {
        // 调用沙箱 API 执行 spec.command()（cwd、env、timeoutSeconds 见 spec），返回退出码和输出
    }
}
```

3. 在 `META-INF/services/com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory` 中声明工厂类。

4. 应用启动时调用一次 `ExternalSandboxes.registerAll()`，然后像使用内置沙箱一样配置卡片：

```yaml
gateway_config:
  isolation:
    container_scope: system          # 只支持 system 或 custom
  timeout_seconds: 30
  launcher_config:
    launcher_type: connect
    sandbox_type: my-sandbox
    extra_params:
      sandbox_id: <已启动沙箱的 ID>
      endpoint: <连接器自己的参数>
```

```java
SysOperation sysOperation = new SysOperation(SysOperationCard.builder()
        .id("my_sandbox_op")
        .mode(OperationMode.SANDBOX)
        .gatewayConfig(gatewayConfig)
        .build());
ExecuteCmdResult result = sysOperation.shell().executeCmd("echo hello", null, 30, null, null);
```

### 连接器约定

- 连接器被同一沙箱的 shell、fs、code 三个 Provider 共享，必须线程安全。
- 失败统一抛出（或以 future 失败返回）`SandboxConnectorException(kind, message)`，`kind` 取 `BAD_REQUEST`、`UNAUTHORIZED`、`SANDBOX_NOT_RUNNING`、`TIMEOUT`、`UNAVAILABLE`、`UNSUPPORTED`。命令退出码非 0 不算失败，通过 `CommandOutput.exitCode` 表达；命令超时设置 `CommandOutput.timedOut`。
- `capabilities()` 必须如实声明。声明了的能力调用失败时直接报错，不会降级到 shell 补齐。
- 流式接口（`execStream`、`runCode`）以 `COMPLETE` 或 `ERROR` 分块结束；`ERROR` 带退出码表示业务失败，不带退出码表示无法执行。下游取消订阅时应停止读取并释放连接。
- `ConnectSpec` 是连接器能看到的唯一配置视图：`sandboxId()`、`extraParams()`（`launcher_config.extra_params`）、`authHeaders()`（`auth_headers`）、`timeoutSeconds()`。

### shell 补齐对沙箱镜像的要求

需要 `sh`、`base64`、`mkdir`、`dirname` 和 GNU `find`（列目录用到 `-printf`）；代码执行默认使用 `python3`、`node`、`bash`，
可通过 `extra_params.interpreters`（如 `{python: python3.11}`）覆盖。缺少命令时返回 `UNSUPPORTED`，提示声明对应的原生能力。

## 结果与错误

| 情况 | 结果 |
| --- | --- |
| 命令退出码非 0 | `code=0`（成功），`exitCode` 为真实退出码 |
| 命令超时 | shell 结果 `code=199004`，`exitCode=124` |
| 框架错误（连接、鉴权、沙箱未运行等） | 按类别返回 `199003`（fs）/ `199004`（shell）/ `199005`（code），message 中带错误类型，如 `SANDBOX_NOT_RUNNING: ...` |
| 配置了 SESSION 隔离 | 首次调用时 core 抛出网关错误（199007），提示改用 system 或 custom |

## 限制

- **只连接，不管理生命周期**：不创建、暂停、恢复或删除沙箱。core 的 `release` 对连接模式是空操作，沙箱由沙箱平台或用户自行管理。
- **不支持 SESSION 隔离**：core 当前 SESSION 隔离实际不生效，且连接模式需要显式给出 `sandbox_id`。
- **不要配置 `idle_ttl_seconds`**：避开 core 空闲回收的已知问题。
- **两个 SYSTEM 卡片连接同类型的不同沙箱时**，需要用 `prefix` 区分，或改用 CUSTOM（core 不允许重复的隔离键模板）。
- 命令统一按 POSIX `sh` 执行，`shellType` 参数被忽略；不支持 Windows 沙箱。
- 后台命令的 `grace` 参数不生效；沙箱返回的任务标识不是数字时 `pid` 为空。

## 测试

```bash
mvn -pl agent-core-ext-sandbox test
```

`FakeConnectorEndToEndTest` 用一个只实现 `exec` 的本地连接器（`testing/LocalShellConnectorFactory`），通过 core `SysOperation`
跑通 shell、fs、code 的全部方法；接入新沙箱时可以参照它为自己的连接器写全链路测试。
