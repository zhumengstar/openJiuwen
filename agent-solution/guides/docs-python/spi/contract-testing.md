---
title: Python SPI 契约测试
description: AgentHandler、RestChannel、SkillHub 和高级端口共用的正常、异常、并发、取消、重启与资源释放测试矩阵。
audience: both
status: verified
---

# Python SPI 契约测试

契约测试证明“实现满足端口义务”，不是只证明某个 happy path 能运行。每个自定义 Adapter、Provider 或高级端口都应复用本页矩阵，并在专页追加领域特有断言。

## 通用矩阵

| 维度 | 最低覆盖 | 通过判据 |
| --- | --- | --- |
| 正常 | 单次调用、空值、边界值、流正常结束 | 返回公开领域类型，顺序和终态正确 |
| 异常 | 第三方异常、非法输入、部分结果后失败 | 错误分类稳定、消息脱敏、不泄漏私有异常对象 |
| 并发 | 同会话和不同会话并发、共享客户端复用 | 无跨租户串扰，线程/协程安全假设明确 |
| 超时 | 连接、首帧、整流或存储超时 | 超时预算可配置，资源被释放，错误可诊断 |
| 取消 | 消费停止、任务取消、宿主关停 | 上游停止或按契约继续；不遗留连接和后台任务 |
| 续接 | 中断后补充输入、重复续接、过期会话 | 恢复到同一会话，不重复副作用 |
| 重启 | stop 后重新 start、后端短暂不可用 | 生命周期幂等，ready 与实际实例一致 |
| 幂等 | 重复投递、重复注册、重复 stop | 不重复写入、执行或释放；冲突有稳定结果 |
| 资源释放 | 正常、异常、取消三条收尾路径 | 客户端、文件、锁、线程和任务均无泄漏 |
| 敏感信息 | 凭据、认证头、内部 URL、第三方异常 | 日志、异常、wire 和遥测中均不出现明文 |

## Python 特有检查

`@runtime_checkable` 只判断成员是否存在，不检查参数和返回类型。至少同时执行：

1. mypy 或等价静态检查，验证实现与 `Protocol` 签名一致；
2. runtime 的装配期 `require(...)` 检查；
3. 直接调用实现的行为契约测试；
4. 注入公开组合根后的真实 wire 测试。

异步流要分别覆盖：正常耗尽、消费者提前停止、`aclose()`、迭代中异常和宿主关停。成功结束是流正常结束，不得制造额外 completed chunk。

## 分 SPI 追加项

| SPI/端口 | 追加检查 |
| --- | --- |
| `AgentHandler` | 会话隔离、QueryChunk 顺序、Tool call id、续接、`clear_session`、start/ready/drain/stop |
| `RestChannel` | 请求解析、上下文、同步信封、SSE framing、4xx/5xx 错误投影、Content-Type |
| SkillHub | 下载完整性、错误分类、路径逃逸、Installer 目标、凭据脱敏、重复 stop |
| Store/Cache | 主键、租户、TTL、CAS/并发覆盖、序列化、重启恢复和真实后端故障注入 |
| Remote/Bus/Callback | 重试、顺序、重复投递、确认/拒绝、取消传播、部分失败和下游超时 |
| Admission/Trajectory | 配置未启用的零行为、Redis 故障、租户隔离、队列背压和日志/轨迹脱敏 |

Core 扩展还需验证：

| 扩展 | 追加检查 |
| --- | --- |
| Model / Rail / Callback | 流结束、取消、触发路径、优先级、异常传播和强制收尾 |
| ContextProcessor / Memory / Retrieval | 触发条件、工具消息配对、保存恢复、用户隔离、索引更新删除 |
| Logger / Sandbox | 注册后实际消费、上下文恢复、隔离键、能力声明、超时和关闭 |
| Harness Provider | 命令与 turn ID 对应、单消费者、交互取消、capability 与实际实现一致 |
| Tool/Rail/SubAgent Provider | 配置确实生成可执行实例，未知名称行为、共享状态和退出清理 |
| Metric / Updater | 确定性指标、绑定数量、并发评估、数据隔离以及实际支持的优化状态恢复 |

Core 扩展测试与 Runtime 服务测试分别使用 [兼容性说明](../compatibility.md) 中的依赖组合。

## Wire 与升级证据

Contract Test 通过后，再记录：

- 实际 A2A 或 REST 请求及原始响应；
- Task 状态、Artifact、SSE 帧和错误信封；
- Python、agent-core、runtime commit、协议 SDK 和后端版本；
- 跳过项、缺失环境和未覆盖组合；
- 升级后重新执行的测试集合。

[`verification-evidence.yml`](../snippets/verification-evidence.yml) **仅作为契约验收记录模板**，不合并到应用配置。

## See also

- [SPI 二开总览](overview.md)
- [验证指南](../how-to/verification.md)
- [AgentHandler](agent-handler.md)
- [RestChannel](rest-channel.md)
