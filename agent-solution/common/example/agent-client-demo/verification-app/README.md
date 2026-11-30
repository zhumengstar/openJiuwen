# Java Agent-Client 双模式验证

原 `verification-app` 和 `verification-app-to-runtime` 已合并为本项目，只有一个 Java 产物和一个网页。保留 Gateway 13 个、Runtime 20 个场景，以及 Runtime 原有的 6 项自动化测试；Java SDK 本体没有改动。

## 构建和启动

需要 JDK 17+、Maven。首次构建前，从仓库根目录 `agent-solution_dxn-1030` 安装本项目依赖的 Java SDK 及其父 POM：

```powershell
mvn -N install '-Drevision=0.1.2'
mvn -f common/agent-client/agent-client-sdk-for-jvm/pom.xml install '-Drevision=0.1.2' -DskipTests
```

示例固定依赖 SDK `0.1.2`，因此这里显式指定版本。随后进入示例目录，构建验证应用和两个 mock：

```powershell
cd common/example/agent-client-demo
mvn -pl verification-app -am package
```

在两个独立终端中，以 `agent-client-demo` 为工作目录，分别启动 mock；已启动的 mock 可以复用：

```powershell
java -cp "mock-runtime\target\mock-runtime.jar;mock-runtime\target\lib\*" com.openjiuwen.mockruntime.MockRuntimeServer 19090
java -cp "mock-gateway\target\mock-gateway.jar;mock-gateway\target\lib\*" com.openjiuwen.mockgateway.MockGatewayServer 8080
```

在第三个终端中，同样从 `agent-client-demo` 目录启动验证应用：

```powershell
$cp = 'verification-app\target\verification-app.jar;verification-app\target\lib\*'
java -cp $cp com.openjiuwen.client.verify.VerificationApp
```

打开 <http://127.0.0.1:9090/>。应用仅监听本机，不需要 Node 或前端构建。默认连接 `http://127.0.0.1:19090` 的 Runtime 和 `http://127.0.0.1:8080` 的 Gateway；分别通过 `AGENT_RUNTIME_URL`、`AGENT_GATEWAY_URL` 覆盖，页面端口通过 `UI_PORT` 覆盖。

- **一键测试全部**：串行执行两套用例，分别汇总结果；一端失败不跳过另一端。
- **仅测试 RUNTIME / GATEWAY**：只运行一种模式，不要求另一端启动。
- **运行选中**：支持跨模式选择。点击场景名称筛选结果；Runtime 运行记录包含快照、调用树、事件和诊断。
- **Runtime 详细调试**：展开页面底部区域，继续使用原有的 URL、STREAMING/BLOCKING/ASYNC、自定义输入及续接输入；保留调用树、事件、报文、历史 revision 和诊断视图。
- 批次与手动调试互斥，避免共享 mock 报文造成误判；手动调试仍可通过多页面并发发起独立调用。刷新或 SSE 重连恢复当前批次结果；进程退出后清空。

统一批次按本目录 mock 的固定场景验收，不是任意生产端点的健康检查；Runtime 详细调试仍支持不提供 mock 控制接口的普通 A2A 端点。Gateway 原测试凭证和 agentId 约定保持不变。

## 命令行与兼容入口

```powershell
java -cp $cp com.openjiuwen.client.verify.VerificationApp --cli
java -cp $cp com.openjiuwen.client.verify.VerificationApp --cli --mode=runtime
java -cp $cp com.openjiuwen.client.verify.VerificationApp --cli --mode=gateway
```

退出码：0 全部通过；1 环境不可用或验证失败；2 参数错误。CLI 和网页执行相同场景、相同判定。异常场景按 Java 的现有契约判断，例如 Runtime 创建未获得 taskId 时预期 `FAILED / CREATE_FAILED_NO_TASK_ID`；这不表示后端业务成功，也不采用 TS 的错误投影方式。

`CloudClientVerification` 无参数入口仍只测 Gateway，要求显式配置 `AGENT_GATEWAY_URL`；带 `--ui` 时打开统一网页。旧 Runtime 独立 Maven 模块及旧 main 入口已移除。

测试使用 test-scope mock，不会把 mock 打入运行时依赖。`mvn -pl verification-app -am test` 包括原 Runtime 6 项测试和新增 3 项合并回归，覆盖全部 33 个场景、端点失败隔离、选择校验、批次与调试互斥、SSE 结果恢复。
