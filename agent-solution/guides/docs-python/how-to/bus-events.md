---
title: 总线事件订阅
description: 把事件总线接成 runtime 扩展点——投递语义、幂等消费、确认与拒绝、关闭时的背压
audience: ai-coding
status: experimental
snippets: ../snippets/bus_consumer.py
---

# 总线事件订阅

## 适用场景 / 不适用场景

**适用**：Agent 需要消费外部事件触发执行，或把执行过程中的领域事件投递给外部系统。

**不适用**：

- 想让外部客户端直接读事件 —— 对外协议仍由入站适配器负责，不要把总线事件当成对外契约。
- 只是进程内回调 —— 用 [Rail](rails.md) 或直接函数调用，总线的投递语义是额外成本。
- 需要严格顺序的状态机 —— 总线是「至少一次」语义，乱序与重复是常态。

## 最小装配契约

实现 `BusDeliveryPort` 和 `BusResponsePublisher`，通过 `build_bus_consumer` 装配消费循环：

```text
poll → 信封校验与准入 → 受理确认 → 调用标准入口 → 发布任务投影
                     ↘ 确定性拒绝：确认，不重复执行
                     ↘ 暂时无法受理：reject(requeue=True)
```

先用内存实现验证注册、消费与取消，再替换真实总线。

[`bus_consumer.py`](../snippets/bus_consumer.py) 应**新增或合并**为 `service/bus/consumer.py`；它演示框架装配调用，接收宿主已经创建的共享状态。真实 Broker 客户端、认证和生命周期由宿主补齐。不要在外层另写一个全局 set 去跳过消息，这会绕过准入记录与投影恢复。

接线按以下顺序进行：

1. 构造 `BusSettings`；启用时必须设置 `service_id`、`tenant_id`，一个实例对应一个租户。准备准入存储、投影存储、状态投影器与 `StreamReferenceService`，需要重启恢复时使用持久化实现。
2. 用 `build_stream_reference_gate(references=..., admissions=..., tenant_id=...)` 创建包装函数，在 `create_a2a_app` 的 `request_handler_wrapper` 参数中传入；同时通过 `task_observer`、`task_tenant_of` 传入状态观察与任务租户解析。
3. 把 `app.state.request_handler` 和上述同一组共享对象交给片段中的 `create_bus_runtime`。不能另建一个标准入口处理器，否则取消、订阅和在途任务可能指向不同实例。
4. 在宿主启动与关闭阶段分别调用返回对象的 `lifecycle.start()`、`lifecycle.stop()`，两者都需要 `await`。关闭开关时返回 `None`，跳过挂载。

不要在应用建好后重新赋值 `app.state.task_store` 或包装 `app.state.request_handler` 来补接功能；路由已持有原实例。需要包装请求处理器时，在创建应用时传入 `request_handler_wrapper`。

## 能力点逐个展开

### 事件的必备字段

端口接收中立事件映射，使用 `schemaVersion`、`eventType`、`messageId`、`tenantId`、`sourceServiceId`、`targetServiceId`、`correlationId`、`idempotencyKey`、`deadline`、`inlinePayload` 等信封字段，`traceId` 用于跨节点关联。Topic、offset 和消费组由 Broker 适配器管理，不写入端口签名。

### 幂等消费

至少一次投递需要容忍重复。准入记录按租户与幂等键预留，并比较请求摘要；相同请求复用原结果，冲突请求不能覆盖原记录。投影存储另外按租户与事件标识防止重复发布。两种记录职责不同，也不能用尚未创建的 Task 标识代替请求幂等键。

自定义 `AdmissionStore`、`ProjectionStore` 与状态投影器时，需遵守[存储 SPI 契约](../spi/infrastructure.md#总线准入与投影存储)，尤其是原子预留、租户隔离和待发布记录恢复。

### 确认、拒绝与重试

- **acknowledge**：消息已被受理，或已得出确定性拒绝结论；不表示 Agent 已执行完成。
- **reject(requeue=True)**：尚未确认，当前无法处理，请投递侧重投。
- **任务失败与投影补发**：受理确认之后不再退回同一消息；执行结果通过 Task 与投影表达，投影发布失败由中继重试和修复扫描处理。

确定性拒绝走确认，不能无限重投。投递侧仍需设置重投上限与退避，框架的投影中继重试参数不等于 Broker 的重投策略。

### 关闭与背压

`max_in_flight` 限制每轮拉取数量，不承诺按该数量并行执行。当前生命周期关闭会取消消费循环和修复扫描，并关闭投影中继；宿主还需安排业务排水及 Broker 连接关闭，验证未确认消息的重投行为。不能把调用 `stop()` 当成所有在途任务都已完成。

## 配置项参考

- **`openjiuwen.service.extensions.<name>.impl`**：对应 entry point 的实现名称。只有实际调用扩展解析的 wiring 才会消费该配置；总线端口通过其公开构造参数注入，不能仅添加一个任意名称的配置段就期待自动装配。
- **topic 与订阅关系**：由宿主装配决定，不在 runtime 配置树内。
- **重试上限与退避**：由具体投递实现承载。

## 坑位与排错

**订阅建立之前的事件是否补发，由 Broker、订阅类型和保留策略决定。** 启动顺序应保证订阅先于对外宣告就绪，并对所选 Broker 验证历史消息与断线重投行为。

**排错：同一事件被处理多次且产生了多次副作用** —— 去重键选错或没做去重。

**排错：消费停滞** —— 一条消息反复 retry 占住消费槽，缺重试上限。

**排错：关闭时丢事件** —— 未确认消息没有放回，或关闭前没等在途处理完成。

## 端到端校验

先用内存实现覆盖：重复请求只创建一个 Task、幂等键冲突、受理前异常会重投、受理后不重复退回、投影失败可补发，以及关闭与背压。再用真实 Broker 验证订阅前事件保留、断线重投及持久化记录在重启后的作用。

上线前需在目标 Broker 上完成端到端验证。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.ports.bus.BusDeliveryPort`
- `agent_runtime.adapters.inbound.bus`
- `agent_runtime.adapters.outbound.bus`
- `agent_runtime.bootstrap.bus_wiring`

## See also

- [配置驱动装配](config-driven-agent.md)
- [runtime 生命周期、协议与扩展架构](../architecture/02-agent-runtime-python技术架构.md)
