# 测试组织

按功能维护测试；修复 bug 时将回归用例放入对应文件，保留 issue 编号或原场景名称，不再新增按评审批次命名的测试文件。

- `invocation.test.ts`：调用入口、接受与完成、用户输入续接、宿主查询、单槽与关闭，包括 issue505。
- `recovery.test.ts`：流式调用、创建重发、重订阅与查询回退、重试策略，包括 issue501、issue503、issue504。
- `tools.test.ts`：串行工具执行、批量结果提交、审批取消、失败结果、注册与暴露策略、参数隔离，包括 issue502。
- `tool-ledger.test.ts`：结果大小与累计预算、记录上限、去重、历史淘汰和账本生命周期。
- `tool-round-limit.test.ts`：各调用模式的工具轮数限制，以及续接、重试和查询时的计数规则。
- `confirmation.test.ts`：确认提交、串行队列、独立计时、轮次失效、关闭与迟到结果。
- `output.test.ts`：输出预算、权威快照、输出归约，以及输出监听器的顺序和生命周期。
- `protocol.test.ts`：状态映射、待办解析和协议帧解析。
- `transport.test.ts`：HTTP 错误映射、SSE 解码与有效前缀、超时、取消、鉴权和资源限制。
- `contract.test.ts`：官方 A2A 编解码契约。
- `call-tree-reducer.test.ts`：调用树、多跳输出及父子节点关联。
- `ag-ui.test.ts`：AG-UI 展示事件及适配器行为。

## 公共准备代码

`helpers/fake-server.ts` 提供脚本化后端、请求记录和协议帧构造。`helpers/client-fixtures.ts` 提供 Runtime/Gateway 客户端、事件收集器和通用用户输入待办：

```ts
const server = new FakeServer().reply(json(task('t', 'TASK_STATE_COMPLETED')));
const agent = runtimeClient(server, { limits: { maxOutputBytesPerInvocation: 16 } });
```

`runtimeClient` 默认直连 `http://runtime.local`，`gatewayClient` 默认连接 `http://gw.local/`；两者使用 `conv-1` 和传入假后端的 fetch，传入选项最后覆盖默认值。测试中应显式选择端点，保留场景特有的重试、限额、治理和鉴权配置。它们不预置工具、不自动响应后续请求，也不自动关闭客户端；关闭时机仍由测试控制。

`setup.ts` 由 Vitest 统一加载，在每个用例结束后恢复真实时钟；使用伪时钟的场景仍自行开启和推进时钟。AG-UI、调用树、特殊网络分块等功能专属辅助函数保留在对应测试文件中。

## 验证

在 SDK 根目录执行 `npm run verify`，覆盖类型检查、全部测试、构建和构建产物冒烟验证。单独调试某个功能可执行 `npx vitest run test/confirmation.test.ts`。

归并保留了原有 226 个展开后的用例；新增工具输出增量预算及完整视图回退回归后，共 228 个用例。原有测试名称、参数化输入和断言均未删减。
