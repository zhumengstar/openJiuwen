---
title: 版本兼容与运行基线
description: Python Core 与 Runtime 的依赖范围、安装方式、运行前置和兼容边界。
audience: both
---

# 版本兼容与运行基线

生成 `pyproject.toml`、判断能力可用性时以本页为准。

## 组件与依赖范围

| 使用场景 | 组件与版本 | 使用条件 |
| --- | --- | --- |
| Core 能力参考 | `openjiuwen` `0.1.19` | Python `>=3.11,<3.14`；用于模型、上下文、记忆、Harness、团队协作及评估优化等 Core API/SPI |
| Runtime 服务开发 | `openjiuwen-agent-runtime` `0.1.0` | 依赖 `openjiuwen>=0.1.16,<0.1.18`，Python `>=3.11` |
| 可复制服务示例 | `openjiuwen` `0.1.17` + 上述 Runtime | `examples/` 中的 Agent 构造、服务装配与测试使用这一组合 |

`openjiuwen` `0.1.19` 不在上述 Runtime 的依赖范围内。使用该版本的 Core 能力时单独配置运行环境；
接入 Runtime 的服务工程必须满足其依赖约束，不能将任意 Core 与 Runtime 版本组合使用。

## 源码仓库

| 组件 | 仓库与模块 | 导入包 |
| --- | --- | --- |
| Python Core | `https://gitcode.com/openJiuwen/agent-core.git` | `openjiuwen` |
| Python Runtime | `https://gitcode.com/openJiuwen/agent-solution.git` 中的 `common/agent-runtime-ext-python` | `agent_runtime` |

## Runtime 声明的依赖范围

下表列出 Runtime 的依赖约束。应用用锁文件固定满足这些约束的实际安装版本。

| 组件 | 源码声明 | 作用 |
|---|---:|---|
| Python | >=3.11 | runtime SDK 的 `requires-python` |
| `openjiuwen` | `>=0.1.16,<0.1.18` | Runtime 支持的 Agent / Workflow 执行后端 |
| `filelock` | `>=3.25,<4` | 避免异步文件锁语义与 Core 冲突 |
| `a2a-sdk` | `1.0.0` | 标准 A2A wire 与 Task / EventQueue 类型 |
| `fastapi` | `>=0.115.7` | HTTP 应用与入口装配 |
| `starlette` / `anyio` | `>=0.44.0` / `>=3.4.0` | multipart 解析与断连时的异步清理 |
| `python-multipart` | `>=0.0.9` | REST 表单文件解析 |
| `packaging` / `typing-extensions` | `>=24.0` / `>=4.4,<5` | 协议版本选择与 Python 类型兼容 |
| `uvicorn[standard]` | `>=0.30` | ASGI 运行器 |
| `sse-starlette` | `>=2.1` | 自定义 REST SSE 流 |
| `httpx` | `>=0.27` | 远端 Agent、Card、回调请求 |
| `redis` | `>=5.0` | Task、会话、缓存与总线后端 |
| `PyYAML` | `>=6.0` | 声明式配置 |
| `protobuf` | `>=5.29.5` | A2A / 传递协议类型 |
| `pydantic` | `>=2.11.3` | FastAPI / A2A 传递依赖 |

依赖约束和安装选项由 Runtime 根目录的 `pyproject.toml` 声明。

## 生成工程推荐发布件

生成新的 Agent 服务工程时保持同一版本族：

| 组件 | 推荐版本 | 用途 |
|---|---|---|
| `openjiuwen` | **0.1.17** | Runtime 服务示例的 Agent、工具、Rail、工作流基线 |
| `a2a-sdk` | **1.0.0** | 对外 wire 契约；换版本即换契约，必须精确锁定 |

服务工程使用上表的依赖组合。

**本 runtime 不在这张表里**：它不是你要额外挑选的第三方组件，而是本文档树所讲的那个 runtime 本身，获取方式见下节。

## 安装本 runtime

本文使用源码安装，确保获取与文档一致的 Runtime：

```bash
git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
export RUNTIME_ROOT="$PWD/agent-solution/common/agent-runtime-ext-python"
python -m pip install openjiuwen==0.1.17 -e "$RUNTIME_ROOT"
```

装完 `import agent_runtime` 即可用。要点三条：

- Runtime 的分发名是 `openjiuwen-agent-runtime`。按上述源码路径安装；生产也可从已验收提交构建 wheel，由自己的制品库分发。
- **`agent-solution` 仓里还有别的模块**（`agent-bus`、`agent-client`、几个 Java 构件等），Python Agent 开发只需要 `common/agent-runtime-ext-python` 这一个路径，其余不必关心。
- `PYTHONPATH` 可以用于源码调试，但不会安装依赖或注册包的 entry point。使用扩展发现时，必须安装声明扩展的包。

## 依赖坐标速查（生成 pyproject 用）

> 本表只列**第三方依赖**——能从 PyPI 装到、且需要你在工程里声明的东西。本 runtime 不在其中，它的获取方式见上节「安装本 runtime」。

| 需要的能力 | 依赖项 | 推荐版本 | 说明 |
|---|---|---|---|
| Runtime 使用的 Agent 语义层 | `openjiuwen` | 0.1.17 | ReAct / Workflow / DeepAgent、Tool、Rail、会话 |
| 标准 A2A 协议面 | `a2a-sdk` | 1.0.0 | 卡片、Task、事件类型；由托管 SDK 直接依赖 |
| HTTP 服务面 | `fastapi`、`uvicorn[standard]`、`sse-starlette` | 见源码声明范围 | 应用装配、ASGI 运行器、SSE 流 |
| 出站 HTTP（远端 Agent、卡片、回调） | `httpx` | 见源码声明范围 | 远端调用 |
| 状态外置（仅配了 middleware 段时） | `redis` | 见源码声明范围 | Task 快照、会话与缓存后端 |
| 配置载体 | `PyYAML` | 见源码声明范围 | `application.yml` 解析 |
| 技能注入 / Versatile / 自定义 REST | **无额外依赖** | — | 这些适配器就在 runtime 包内，靠配置段开关，不靠追加依赖 |

依赖片段不在每篇 how-to 中重复维护；能力页只说明需要哪一项，版本统一从本表读取。可复制的完整基线见[独立最小工程](examples/minimal-agent-service/README.md)，其 `pyproject.toml` 与本页同步维护。

可选能力通过 Runtime extras 安装：`[otel]` 提供轨迹导出依赖，`[tls]` 提供 PKCS12 证书库支持，`[agentscope]` 安装配套 AgentScope，`[test]` 提供开发测试依赖。例如 `python -m pip install -e "${RUNTIME_ROOT}[otel,tls]"`。Core 的可选模型、沙箱和 Harness Provider 依赖则由 Core 自身的 extras 管理，不与 Runtime extras 混用。

## 范围外模块（当前文档消费范围外，仅供全景参考）

| 模块 | 语言 | 说明 |
|---|---|---|
| `agent-core-ext-java`（react-rails） | Java | Python 侧无对应包 |
| `agent-bus` | Java | Python runtime 只提供端口与适配位 |
| `agent-client` | Java | Python 侧无对应包 |
| `agent-evolve` | Python | 自演进引擎，当前 runtime 不承载 |

这些模块不属于本文档的 Python runtime 主线；职责边界见 [技术架构总览](architecture/00-OpenJiuwen技术架构总览.md)。

## Agent 开发与 runtime 依赖矩阵

| 开发场景 | Agent 语义层 | Runtime 层 | 依赖说明 |
|---|---|---|---|
| ReAct / Workflow / DeepAgent 业务 Agent | `openjiuwen` agent-core | 当前项目 `agent_runtime` + AgentCore adapter | 首选路径；Agent 定义放 `agent/`，服务装配放 `service/` |
| AgentCore Agent 直接本地调试 | `openjiuwen` | 可暂不启动 runtime | 只验证 AgentCore `invoke`/`stream`，不等于服务已发布 |
| AgentCore Agent 服务化 | `openjiuwen` | `fastapi`、`a2a-sdk`、`uvicorn`、store 等 | 通过 `AgentCoreHandler` 和公开组合根接入 |
| AgentScope 等异构框架 | AgentScope | 当前项目 framework adapter | 兼容路径，不是 OpenJiuwen Agent 的首选语义层 |
| 远端 Agent / Versatile | 远端协议 | 当前项目 remote adapter | 不在本地重复实现 AgentCore |
| Runtime 协议/生命周期验收 | 确定性 fixture | 当前项目 runtime | 可不触发真实模型；报告必须标明是 fixture |

`openjiuwen` 是 Python 包名，AgentCore 能力位于 `openjiuwen.core.*` 及 `openjiuwen.harness.*`。当前 runtime 的发布依赖已经声明该包，因此完整 runtime 环境通常会安装它；这不改变职责边界：业务 Agent 仍应在 `agent/` 使用其原生 API，runtime 不应承载 Agent 推理逻辑。

## 配置来源和优先级

`ConfigLoader` 的合并顺序固定为：文件 → 机密目录 → 环境变量；环境变量最终覆盖前两者。配置文件采用 YAML / JSON 可解析文本，文件根可以是 `openjiuwen.service`；机密目录采用“一个文件一个值”，文件名用点号表达嵌套路径。

环境变量使用 `OPENJIUWEN__SERVICE` 前缀，层级分隔符为双下划线，例如 `openjiuwen.service.lifecycle.shutdown_timeout_s` 对应 `OPENJIUWEN__SERVICE__LIFECYCLE__SHUTDOWN_TIMEOUT_S`。字段校验失败应包含字段路径，便于部署方定位。

## 运行前置

- 契约档可以使用 `deploy/host_app.py` 的确定性 fixture，不依赖模型。
- 贯通档需要安装 `openjiuwen` 执行后端，并按宿主配置注册 agent-core Agent 资源（ReAct Agent 或 DeepAgent）或 Workflow 资源；基于 `openjiuwen` agent-core 开发的 Agent 应用服务化应先完成 agent-core 语义层验证。
- REST 入口虽然不直接暴露 A2A 协议，但当前导入链会经过 `a2a.types.a2a_pb2`；因此 REST 应用也必须安装与 `a2a-sdk` 匹配的协议依赖。
- A2A 应用工厂的完整路径还可能加载协议 SDK 的传递依赖；应从 runtime 根目录安装项目，不要手工只安装 FastAPI。
- Redis 是状态外置、TaskStore、会话快照和部分总线场景的运行前置。
- 容器级 E2E 需要 Docker；真实 LLM 场景还需要 OpenAI 兼容网关凭据。
- `RUNTIME_PORT` 默认 `8090`；它是参考宿主 `deploy/host_app.py` 的监听旋钮，不是 runtime 配置项。A2A 卡片的公开 URL 应配置为调用方可达地址，不能依赖 localhost 默认值。
- 业务宿主的导入路径、启动脚本和模型变量由应用维护。通过公开 Handler 和应用工厂接入 Runtime 后，需单独验证业务行为。

推荐开发安装方式：

```bash
python -m pip install openjiuwen==0.1.17 -e "${RUNTIME_ROOT}[test]"
```

仅安装 `fastapi`、`httpx` 和 `sse-starlette` 不能保证当前 REST 导入链可用。

AgentCore 开发入口见 [`api/agent-core-python.md`](api/agent-core-python.md)；从空环境创建 `.venv` 和安装 runtime 的完整命令见 [`how-to/build-environment.md`](how-to/build-environment.md)。

## 已知兼容边界

1. `QueryChunk` 的成功完成由流正常结束表达，终答内容必须先作为 `final_answer_chunk` 发送；不能增加虚构的 `COMPLETED` chunk。
2. `QueryChunk` 有 `chunk`、`interrupt`、`error`、`remote_agent_output` 四类类型；`remote_agent_output` 是远端业务输出，不等同于委托发起信号。
3. 标准 A2A `TaskStatus.timestamp` 会填充时间戳；客户端应允许响应包含该可选字段。
4. JSON 数组请求体按 `invalid_body` 处理。
5. 断连语义因入口而异：标准 A2A 客户端断连要求任务继续，某些自定义 REST 等待 / 中断路径则按其专门判据处理，不能套用一个全局规则。
6. A2A 入站支持 `text`、`raw`、`url`、`data` 四类 Part；`raw` 到领域层时是已解码 `bytes`，纯文本请求仍保持既有 `ServeRequest` 消息形态，续接轮会保留本轮 Part。
7. `/a2a` 请求体默认按 `Content-Length` 做 100 MiB 预检；缺失、非法或超限时返回 HTTP 413 空体。`a2a.max_message_bytes` 取负值可关闭该预检。
8. Part 卫生限制为：最多 100 个 Part；单个已解码 `raw` 不超过 10 MiB；单个 `text` 或 `data` 不超过 1 MiB；`filename` 最长 255 字符；`metadata` 序列化后不超过 16 KiB；URL 只允许 HTTP/HTTPS。违规映射为 JSON-RPC `-32602`。

## 使用注意

1. **升级 `openjiuwen` 必须重跑装配门禁**：三个语义类型工程的 `tests/` 覆盖构造、登记与卡片形态，签名漂移会在那里暴露；只跑导入检查不够。
2. **协议 SDK 不可放宽为范围约束**：`a2a-sdk` 决定对外 wire 契约，换版本即换契约。其余依赖按范围声明，确切版本由宿主锁文件决定。
3. **解析结果由宿主锁定**：不得把一次环境中的 `protobuf`、`pydantic` 等解析版本写成 runtime 的源码要求；升级锁文件仍须重跑部署级 E2E 与全量单测。
4. **本页是版本事实的唯一来源**：其他页面不重复版本字面量；独立最小工程的 `pyproject.toml` 是唯一例外，升级时必须与本页同步。
