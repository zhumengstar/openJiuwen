---
title: 验证 Java SPI 契约
description: 为 Java Adapter、Provider 和 Port 建立通用契约矩阵，并区分单元、装配、真实后端、wire 和升级验证
audience: both
---

# 验证 Java SPI 契约

Contract Test 证明某个外部实现遵守 OpenJiuwen 契约。它位于单元测试与真实 wire 之间：测试替身验证确定性语义，真实后端验证 SDK/数据库行为，wire 验证协议和自动装配。

## 测试层级

| 层级 | 证明什么 | 不能证明什么 |
| --- | --- | --- |
| Unit | 类型转换、分支、错误映射和纯函数行为 | Spring 注入、真实 SDK 和网络 |
| Assembly | Bean、Factory 注册、配置绑定和启动顺序 | 外部后端真实行为 |
| Contract | 接口语义、并发、取消、幂等和资源释放 | HTTP/A2A framing 或生产网络 |
| Wire | 原始 REST/A2A/SSE、鉴权、错误和断连 | 多副本、重启和长期运行 |
| Deploy | 健康、就绪、停止、重启、多副本和观测 | 下一版本仍兼容 |
| Upgrade | 升级依赖后重跑全部契约 | 未纳入矩阵的隐含行为 |

## 通用矩阵

每个 SPI 至少给出以下用例和可观察断言：

1. 正常输入、边界输入、空值和非法输入；
2. 下游业务拒绝、超时、连接失败和不可恢复异常；
3. 同 key/会话并发、不同 key/会话并发及线程安全；
4. 调用方取消、断连和服务关闭时的协作取消；
5. 重复提交、重试和幂等；
6. 进程重启后的恢复、过期数据和版本不兼容；
7. 初始化失败、部分初始化和关闭资源释放；
8. 租户隔离、授权拒绝、凭据轮换和日志脱敏。

## 执行与状态契约矩阵

| 能力 | 输入与操作 | 需要证明 |
| --- | --- | --- |
| 会话 | AgentSession/DeepAgentSession、未绑定和错误类型的线程上下文 | 接口读取正确；环境浅拷贝、父子环境和租户隔离符合约定 |
| Rail 输入 | 无参构造 + setter；文本、InteractiveInput、不同工具表示 | Object 字段按类型处理，模型工具列表不被强制转为单一类型 |
| Rail 层次 | 普通 AgentRail、DeepAgentRail、异步 AgentCallback | 外层/内层钩子的次数、顺序、优先级和失败传播正确 |
| 中断请求 | 扩展字段、两层 ID、直接 Core JSON 和 Runtime 对外响应 | 字段名称与投影正确，所有待决请求均可定位 |
| 恢复归属 | 两个工具、多 Rail、子 Agent；错误 ID、缺失/重复回复 | 回复只作用于对应待决项，已完成决策和业务副作用不重复 |
| 模型客户端 | invoke(options) 的 stub、失败、空闲超时、取消与流关闭 | 异步完成可观察，超时单位正确，资源按约定释放 |
| 挂起状态恢复 | 保存 checkpoint、重启并提交回复 | 所有待决请求均可定位；恢复失败可诊断，重复回复不重复执行业务动作 |
| DeepAgent | invoke/stream、父子委派、中断后续接、连续两轮 | 环境与状态保留，中断及时返回，流正常结束且下一轮可执行 |
| SESSION 沙箱 | 不同会话及线程池复用、首次调用后切换会话 | 操作实例未跨会话复用绑定 client，实际线程的日志会话 ID 得到恢复 |

测试中的预期结果应来自所用公开调用入口。Framework 已处理的 DeepAgent 环境和流收尾使用原入口验收，
不在测试替身中额外搬运环境或注入补丁，以免掩盖真实集成问题。

## 测试夹具规则

- 同一契约测试套件应能对内存替身和真实实现运行；
- 使用时钟、故障注入或可控后端复现超时和重试，不用不稳定的固定 sleep；
- 对并发测试记录最终计数、资源占用和释放，而不只断言“没有抛异常”；
- wire 测试直接发送原始 HTTP/A2A/SSE，并检查 body、headers、终态与断连；
- 升级证据记录 OpenJiuwen artifact 与第三方 SDK/后端版本。

## 证据模板

```text
Extension: <adapter/provider>
OpenJiuwen versions: <core/runtime/solution>
Backend/SDK version: <version>
Unit: <command + result>
Assembly: <command + result>
Contract matrix: <passed/failed/skipped>
Wire: <request + observable result>
Deploy/restart: <result or explicit not-tested boundary>
Upgrade range: <versions rerun>
```

## See also

- [SPI 二开总览](overview.md)
- [生产就绪](../how-to/production-readiness.md)
- [Quick Start 完成证据](../quick-start/overview.md#完成证据)
