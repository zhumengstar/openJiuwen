# Agent-Client TypeScript 双模式验证

一个 Node 项目、一个页面，验证 Agent-Client 直连 Runtime 和直连 Gateway 的行为。合并原 `verification-node-runtime` 的 17 个场景和 `verification-node-gateway` 的 13 个场景，保留各自的断言。

SDK 在 Node 进程内运行；浏览器页面用于启动测试和查看结果。这些场景依赖本目录相邻的 Java mock 的固定协议与测试数据，不是任意生产服务的健康检查。

## 启动

需要 Node.js 18+，以及用于构建和运行两个 Java mock 的 JDK 17+、Maven。看板本身无第三方依赖，无需在本目录执行 `npm install`；TS SDK 需先安装构建依赖并构建。

从本目录构建 SDK：

```powershell
Push-Location ..\..\..\agent-client\agent-client-sdk-for-typescript
npm install
npm run build
Pop-Location
```

从本目录构建两个 Java mock（无需安装 Java SDK）：

```powershell
Push-Location ..
mvn -pl 'mock-runtime,mock-gateway' -am package
Pop-Location
```

在两个独立终端中，以父目录 `agent-client-demo` 为工作目录，分别启动 mock；已启动的 mock 可以复用：

```powershell
java -cp "mock-runtime\target\mock-runtime.jar;mock-runtime\target\lib\*" com.openjiuwen.mockruntime.MockRuntimeServer 19090
java -cp "mock-gateway\target\mock-gateway.jar;mock-gateway\target\lib\*" com.openjiuwen.mockgateway.MockGatewayServer 8080
```

从本目录启动统一看板：

```powershell
npm start
```

打开 <http://127.0.0.1:19093/>：

- **一键测试全部**：依次执行 Runtime 17 个、Gateway 13 个场景，分别显示结果。
- **仅测试 RUNTIME / GATEWAY**：只执行对应模式的全部场景。
- **运行选中**：勾选任意场景，可跨模式选择；点击场景名称筛选右侧断言。
- 一个端点不可用时，将该端点场景标为“环境不可用”，继续测试另一端点。
- 同一看板进程同时只执行一个批次；刷新页面或 SSE 重连可恢复当前批次。结果保留至下次运行或进程退出。

Runtime 套件运行前会重置 mock-runtime 测试状态，请避免多个测试进程同时操作同一 mock。看板中的两个套件串行运行；此调度不改变 SDK 自身的会话和网络准入语义。

## 命令行和配置

```powershell
npm run check                       # 两种模式全部场景
npm run check -- --mode=runtime      # 仅 Runtime
npm run check -- --mode=gateway      # 仅 Gateway
npm test                            # 看板 API、执行隔离及结果恢复测试，无需启动 mock
```

退出码：`0` 全部通过，`1` 断言失败或 mock 环境不可用，`2` 启动或参数错误。

启动前可通过环境变量设置地址：

```powershell
$env:MOCK_RUNTIME_URL = 'http://127.0.0.1:19090'
$env:AGENT_GATEWAY_URL = 'http://127.0.0.1:8080'
$env:UI_PORT = '19093'
npm start
```

上述值也是默认值。看板仅监听 `127.0.0.1`；页面顶部显示实际配置的两个端点。Gateway 场景继续使用 mock 约定的测试凭证与 agentId，不需要输入真实凭证。

场景实现分别位于 `suites/runtime.mjs` 和 `suites/gateway.mjs`；`harness.mjs` 共用断言记录和执行逻辑，`board.mjs` 与 `web/` 共用服务和页面。新增用例时只修改对应套件。
