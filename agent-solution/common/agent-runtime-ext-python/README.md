# agent-runtime · Python 交付分支

嵌入宿主的 Agent 托管运行时 SDK。本分支是**完整交付件**：详细设计、代码、单元测试、打包与运行脚本。

## 三行跑起来

```bash
python3 -m venv .venv && .venv/bin/pip install -e ".[test]"   # 建虚拟环境、可编辑安装本包（含测试依赖组）
.venv/bin/python3 -m pytest agent_runtime/tests -q    # 单元测试
```

依赖与可选依赖组都声明在 `pyproject.toml`；静态检查（ruff、mypy）与 pytest 的配置也在该文件里，
按其中的配置直接调用对应工具即可。

本仓只含**单元测试**：被测对象是一个模块或类，协作方全用替身。经组合根装整应用、走真实框架与网络、
拿存量 v0.1.1 真值做差分、部署级端到端这几类验证不随本仓交付，在仓外的自测工程里跑。

单元测试与部署级端到端都过，才算这份交付可用。**单元测试全绿不构成交付证据**——wire 契约缺陷只有容器级往返能抓到，本项目已有多次实证。

## 目录

| 目录 | 内容 |
|---|---|
| `agent_runtime/` | SDK 本体。按洋葱架构分层：领域、契约、编排、装配、适配 |
| `doc/` | **面向使用方的说明**：配置参考、入口与数据契约两份，外加 `features/` 与 `guides/` 两个目录 |
| `deploy/` | 参考宿主：`host_app.py` 把 SDK 装进 FastAPI，`Dockerfile` 给出容器入口 |
| `upgrade/` | 平滑替换补丁与升级说明：`upgrade/UPGRADE-GUIDE.md` 与 `upgrade/legacy_compat_patch/` |
| `CONTEXT.md` | 统一语言表。术语判据从它读禁用词清单 |

> **`tools/`、`internal/`、`docs/` 不随本子树交付。** 它们是交付方工程里的目录——依赖方向守门与
> 存量导出脚本、问题台账、运维与验收文档。仓内注释与说明里对它们的引用是**可追溯的出处标注，
> 不是本子树内可解析的路径**；需要查阅时向交付方索取。本节的目录表只列本子树实际交付的内容。

## 设计文档在哪

**详细设计不随本子树交付**，权威位置是文档仓 `Technical-AF/docs` 的
`develop/03-architecture/L2-Low-Level-Design/agent-runtime/`（总体设计、数据架构视图等根设计与
横切件，以及各特性的 Python 版详设 `Feat-Func-*b`），特性定义在同仓 `develop/02-features/`。
本子树内面向使用方的三类说明在 `doc/`：配置参考、入口与数据契约，以及 `features/` 与 `guides/`
两个目录。下表是详设清单，按需到文档仓取：

| 文档 | 作用 |
|---|---|
| `docs/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md` | **设计根基**。六条设计原则（不可违背）、领域模型、分层、公共端口、横切不变量、冲突处置规则 |
| `docs/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-data-architecture-view.md` | **设计根基**。进程内运行态与可外置状态的分界、键面、过期、写序、已知限制 |
| `Feat-Func-000b-python-runtime-framework.md` | 框架基座：扩展点发现与装配、生命周期编排、就绪态、在途流登记、配置 |
| `Feat-Func-001b-standardized-agent-service-entrypoint.md` | 标准 A2A 服务入口 |
| `Feat-Func-002b-heterogeneous-agent-framework-compatibility.md` | 异构框架兼容·总览：统一执行契约、结果流归一、取消传导 |
| `Feat-Func-002b-local-framework-adaptation.md` | 本地框架适配（同进程执行框架） |
| `Feat-Func-002b-versatile-remote-service-proxy.md` | 远端服务代理（非标准协议的远端 Agent） |
| `Feat-Func-004b-task-driven-remote-agent-communication.md` | 任务驱动的远端 Agent 通信 |
| `Feat-Func-003b-agent-task-state-cache.md` | 智能体任务状态缓存 |
| `Feat-Func-005b-agent-middleware-request-proxy.md` | 智能体中间件请求代理（技能中心） |
| `Feat-Func-008b-user-interaction-interrupt-and-response.md` | 用户交互中断与续接 |
| `Feat-Func-009b-runtime-response-client-side-tool-calling.md` | 运行时响应端侧工具调用 |
| `Feat-Func-017b-bus-event-subscription-consumption.md` | 总线事件订阅消费 |
| `Feat-Func-022b-custom-rest-api-agent-service-entrypoint.md` | 自定义 REST API 服务入口 |
| `Feat-Func-027b-standard-streaming-response-data-protocol.md` | 标准流式响应数据协议 |
| `L2-host-obligations.md` | **宿主义务契约**：集成本 SDK 的宿主与部署方各要做什么，附违反后果 |
| `L2-deployment-cutover.md` | 部署与切流 |

## 两条硬约束

**一 · 依赖方向是门禁，不是约定。** 它既是设计原则也是开发原则，任一违规即红：内层导入外层、
内层导入第三方框架、新建的包未在层清单中显式落层。**守门脚本与其基线清单不随本子树交付**，
跑在交付方的门禁工程里；误报的处置是在该基线里逐条写明理由，**不是关掉门**。

**二 · 存量真值不进本仓。** 差分验证拿存量 v0.1.1（提交 04e801492a2f）的代码在运行时算出的结果作期望值，
存量副本**不留在本仓**——副本只要可写就一定会被改，届时「存量真值」就不再是存量。差分判据、黄金基线
（我方对存量对外事实的转录）与按锚点临时导出、用后即删的导出器都在仓外的自测工程里；与 v0.1.1 已实测
不一致的点在那边登记为严格预期失败，本版一旦改成一致即转红提醒改登记。

## 存量兼容怎么验

**对外与存量逐字节等价**是本版首要设计原则。它不由单一手段保证，而是分面覆盖——下表说明**哪一面由谁验、期望值从哪来**。

| 兼容面 | 验证物 | 期望值来源 |
|---|---|---|
| 自定义 REST 通道的事件投影与帧序 | 存量差分判据 `test_differential_vs_oracle.py`、`test_differential_event_types.py`、`test_differential_frame_sequence.py`、`test_differential_sse_stream.py`、`test_differential_http_roundtrip.py`（仓外自测） | **存量 v0.1.1 的代码在运行时算出**（`legacy_v011.py`），非手写字面量 |
| 标准协议入口的 wire 契约 | 部署级端到端 `run-a2a-northbound.sh`（四项断言） | 真容器 + 真 socket + 真协议库实测 |
| 远端服务代理的 wire | 部署级端到端 `run-versatile.sh`（六项断言） | 存量出站报文的实测形态 |
| 远端不可达时的失败终态 | 部署级端到端 `run-versatile-down.sh`（六项断言） | 连接被拒的真 socket 往返实测 |
| 端侧工具的 wire 契约 | 部署级端到端 `run-client-tool.sh` | 容器内两请求往返实测 |
| 远端工具往返 | 部署级端到端 `run-remote-tool.sh` | 容器内线级往返实测 |
| 共享的存储键面与值格式 | `agent_runtime/tests/test_shared_session_keys.py`（4 项） | 交叉核对存量的冻结事实清单 |

### 差分验证最值钱的地方

它的期望值**不是任何人写的**——把同一批输入同时喂给存量与新实现，断言输出逐字节一致（含字段顺序），期望值由存量代码运行时算出。

其余判据多数是手写字面量，那锁的是「我以为存量会输出什么」；差分验证锁的是「存量实际输出了什么」。判定用序列化后的字符串相等，因为**存量客户端正是按该序列化按位取值，字段顺序漂移即破兼容**。

### 它不覆盖什么

差分验证只覆盖自定义 REST 通道那一面。标准协议面、远端出站、键面、错误信封各由上表其余各行承担。**把差分验证当成「存量兼容已验」的全部，是这张表存在的理由。**

### 单元测试全绿不构成交付证据

本项目已有多次实证：wire 契约缺陷只在容器级往返暴露，而单元测试全绿。典型三例——终答被完成信号吞掉、首帧即中断时对外报错码错误、端侧工具投影丢空串。**单元测试与部署级端到端都过，才算这份交付可用。**

## 当前实现状态

**这一节必须读。** 仓内有部分代码尚无装配点，测试绿灯只证明代码自洽，不证明它在生产路径上生效。

| 状态 | 范围 |
|---|---|
| 已接线且经容器验证 | 自定义 REST 入口、本地框架适配（三形态）、远端服务代理、端侧工具、远端工具往返、取消链路、生命周期启停与排水 |
| 已实现但生产零装配点 | 任务状态缓存的部分构件、中断协调器、远端批次协调器 |
| 详设已定、实现待补 | 对外协议入口的六条端点可达性与回调接收、远端出站的端口形态。逐条登记在各详设的「限制与待补」章，标注为「处置已定」 |

各详设的「限制与待补」章区分**刻意取舍**、**能力上限**与**真缺口**三类——只在真缺口上投入。
