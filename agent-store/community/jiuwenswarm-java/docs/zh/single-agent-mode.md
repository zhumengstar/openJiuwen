# 单 Agent 模式

[中文](single-agent-mode.md) · [English](../en/single-agent-mode.md)

[返回文档目录](README.md) · [集群模式](swarm-mode.md) · [Code 模式](code-mode.md)

## 一、定位与适用场景

单 Agent 模式由一个主 Agent 维护对话上下文，根据需要调用工具并形成回答。
适用于问答、资料整理、文件处理和规模较小的自动化任务。
它不是“只调用一次模型”：一次用户请求可以包含多次模型推理和工具执行。

本文主要介绍 `mode=agent`、`work_mode=work`。
选择 Code 工作环境后仍可使用单 Agent，但项目工具、提示词和执行约束有所不同，见 [Code 模式](code-mode.md)。

## 二、从页面开始一次任务

1. 按 [启动说明](../webui-development.md) 启动 Server、Gateway 和 Vite，打开 WebUI。
2. 在模型设置中手动填写或导入配置，点击保存，再设置默认模型。
   测试按钮只验证连通性；刷新后仍能看到配置，才说明保存链路正常。
3. 新建任务，选择单 Agent 模式；需要处理已有文件时，先选择后端主机上的项目目录。
4. 默认使用需审批的权限策略。先发起读文件或创建测试文件等可核验任务。
5. 观察增量回答、思考面板和工具结果；遇到审批卡片时明确同意或拒绝。
6. 刷新或切换会话，确认历史、工具结果和会话模型选择能恢复。

可使用以下无外网示例：

> 在当前项目创建 notes/hello.txt，写入“hello”，然后读取并核对内容。
> 不安装依赖，不访问工作区外的文件。

验收应同时检查工具事件和磁盘文件，不能只看回答中的“已完成”。

### 模型与数据配置

Server 和 Gateway 应使用相同的启动数据目录。WebUI 保存的模型配置位于其中的
`config/config.yaml`；保存的默认选择优先于环境回退。
未保存配置时，可使用 `LLM_API_KEY`、`LLM_API_BASE`、`LLM_MODEL_NAME`、`LLM_PROVIDER` 引导。
具体配置入口见 [根 README](../../README.md)。

模型选择会影响下一次运行时获取，模型配置 revision 参与缓存区分；不要通过重启覆盖用户保存的选择。
浏览器获得的是脱敏密钥，密钥不应进入会话记录或 Vite 构建变量。
提供商没有指定采样参数时沿用默认值；同一模型在不同提示词、历史和工具集合下，输出不会完全相同。

## 三、请求与工具执行链

```text
chat.send → Gateway ACK → AgentServer 校验会话并选择运行时
  → 注入本轮上下文 → Core 发起模型请求
  → 模型选择工具 → 参数与权限校验 → 执行工具
  → 携带匹配 ToolMessage 再次请求模型
  → 增量回答 → 终态与历史落盘
```

`chat.send` 的 ACK 表示接收请求，不表示模型成功或任务完成。
会话创建、查询和历史读取不应因模型尚未配置而失效；真正聊天才检查模型和执行运行时。
同一会话的活动生成受到并发限制；用户停止通过 `chat.interrupt` 进入取消链。

### 提示词与运行时

生产装配由 `SwarmAgentConfiguration` 和 `SwarmAgentFactory` 完成，
通过 Agent Runtime 进入 Core，而不是 Gateway 直接请求模型。
稳定提示词说明身份、工作方式和输出规则；每轮动态上下文补充模型、模式、语言、渠道、
当前日期时间、运行环境和工作区。

生产 rails 包括运行时提示、回答规则、流式事件、系统操作、技能、安全、权限及配置的用户 Hook。
这些 rails 在模型与工具调用前后参与处理，不是仅展示在配置文件中的说明。
当前 Work 装配关闭 Core 的 `enableTaskPlanning`，也不默认传入 Code 的 Explore/Plan 子 Agent；
不能据此宣称 Python 最新单 Agent 的全部自主规划行为已经迁移。

运行时池按租户、模式、项目、工作区、模型及配置/技能版本等信息区分条目。
会话上下文使用独立 conversation ID；共享运行时不等于共享会话历史。
工具内部资源 ID 带实例代次，模型可见工具名保持稳定，销毁一个实例不应注销另一个实例的工具。

### 可用工具及安全边界

工具由 Provider/Registry 注册，只有实际绑定的能力才应进入模型请求的 Schema。
基础能力包括工作区文件读写、受控命令、搜索/抓取及文件交付；
浏览器、Cron、MCP、外部技能等还取决于相应服务、依赖和配置，不能仅凭 Provider 存在认定可用。

- 文件参数使用工作区相对路径；拒绝路径穿越和符号链接逃逸。
- 命令由受控进程运行，限制时长和输出，并负责取消、后台进程状态和关闭。
- 安装依赖、联网、运行脚本等由后端策略决定是否需要审批。
- “完全访问”不是 root 权限，不取消 `sudo`、系统级安装等硬性禁止项。
- 搜索失败必须返回错误，不能把失败文字包装为成功；公网反爬或配额仍可能造成外部失败。
- HTML 等产物应通过 `send_file_to_user` 交付，见 [文件交付协议](../web-file-delivery.md)。

## 四、流式事件、历史与恢复

| 事件 | 用途 | 核验重点 |
| --- | --- | --- |
| `chat.delta` / `chat.final` | 增量正文与终态 | 首块早于完整完成；终态不重复 |
| `chat.reasoning` | 推理内容 | 与正文分离，进入思考面板和历史 |
| `chat.tool_call` / `chat.tool_result` | 工具参数及执行结果 | 调用 ID 一致，结果包含真实失败状态 |
| `context.usage` | 当前上下文使用量 | 无厂商 usage 时可估算；未知容量不伪造 |
| `chat.ask_user` | 需要用户处理的交互 | 审批只作用于对应的待执行调用 |

`QueryChunkEventMapper` 将 Core/rail 输出转换成页面事件，
兼容 `tool_calls/tool_output` 与 rail 工具事件，合并同一调用的重复信息。
流式输出、历史记录和下一次模型请求中的 ToolMessage 必须保持相同的调用关系。

会话文件位于启动数据目录下的 `agent/sessions/<session-id>/`，主要包括
`metadata.json` 与 `history.jsonl`。元数据原子替换，历史访问使用文件锁。
创建请求的 `create_token` 用于幂等，持久化其摘要而非原始 token。
服务重启后的首次聊天从持久化历史重建上下文，不能同时重复注入已驻留内存的历史。

恢复历史不等于恢复已经中断的模型 HTTP 流，也不等于自动重放有副作用的命令。
待审批状态的冷重启恢复没有完整保证；需重新确认，不应自动批准。
审批后的兼容续接使用 Core invoke 边界，工具事件仍转发，
但不能承诺该续接路径与普通请求相同的逐 Token 模型流式行为。

## 五、常见问题

| 现象 | 优先检查 |
| --- | --- |
| 页面一直加载配置 | Gateway `/ws`、Vite 代理、服务就绪状态，而非先修改模型参数 |
| 测试可通，刷新后模型消失 | 是否保存成功、Server/Gateway 是否使用同一数据目录 |
| 回答称已写文件但找不到 | 会话 `project_dir`、真实工具结果和文件归属，不看模型文字作结论 |
| 工具显示成功但没有结果事件 | 运行包版本、rail 到 mapper 的链路、审批续接事件 |
| 上下文显示未知 | 模型容量配置与 usage 事件；本地估算不能推导厂商窗口上限 |
| Bash 权限拒绝 | 审批卡片及命令策略；不要通过关闭路径校验解决 |

## 六、源码与测试导航

- [生产装配](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/config/SwarmAgentConfiguration.java)
  与 [Agent 工厂](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/agent/SwarmAgentFactory.java)。
- [请求分发](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/e2a/E2ARequestDispatcher.java)
  与 [事件转换](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/e2a/QueryChunkEventMapper.java)。
- [工具注册](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/SwarmToolRegistry.java)
  与 [会话存储](../../jiuwenswarm-common/src/main/java/com/openjiuwen/swarm/common/session/FileSessionStore.java)。
- [真实 Core 工具循环测试](../../jiuwenswarm-server/src/test/java/com/openjiuwen/swarm/server/agent/SwarmToolCallRoundTripTest.java)
  验证 Schema、执行次数、后续 ToolMessage 与隔离。
- [提示词请求测试](../../jiuwenswarm-server/src/test/java/com/openjiuwen/swarm/server/agent/prompt/RuntimePromptRequestTest.java)
  和 [Web 聊天集成测试](../../tests/src/test/java/com/openjiuwen/swarm/tests/WebUiTextChatIT.java)。

按 [回归门禁](../webui-development.md) 执行 Java integration 和浏览器测试。
默认本机假模型测试不证明真实提供商可用；在线验收另检查模型权限、额度和网络。
