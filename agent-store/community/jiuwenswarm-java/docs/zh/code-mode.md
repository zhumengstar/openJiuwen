# Code 工作模式

[中文](code-mode.md) · [English](../en/code-mode.md)

[返回文档目录](README.md) · [单 Agent 模式](single-agent-mode.md) · [集群模式](swarm-mode.md)

## 一、定位

Code 模式是在选定项目中阅读、修改、运行和检查代码的工作环境。
它与单 Agent/集群是两个维度，可组合为：

| Web 会话参数 | 内部解析结果 | 使用方式 |
| --- | --- | --- |
| `mode=agent`、`work_mode=code` | `code.normal` | 单 Agent 编码 |
| `mode=team`、`work_mode=code` | `code.team` | Leader 与成员协作编码 |

内部模式名不应替代 Web 会话的组合字段。
最新 Python develop 的三段式命名也不能直接照搬，详见 [模式总览](README.md)。

Code 模式不等于已获得 Git 托管平台权限，也不意味着每轮都会自动建分支、提交或推送。
对普通目录可先进行文件编辑和测试；Git 操作需要该目录确实是仓库。

## 二、项目选择与配置

### 项目目录是执行边界

WebUI 可以浏览服务端目录、创建文件夹或选择已有目录。
相关入口为 `path.list_directories`、`path.create_directory`、`path.select_directory`。
远程使用时选择的是服务器目录，不是运行浏览器的电脑目录；原生目录对话框还取决于后端桌面环境。

选择项目后，会话的 `project_dir` 参与运行时创建和缓存区分。
文件工具、命令工具与成员执行必须使用该绑定，而不是统一回退到应用默认工作区。
`session.rebind_project` 是受控的会话变更入口，不应直接修改历史文件中的路径。

目录选择成功不代表允许访问整台主机。
文件工具仍校验规范化路径和符号链接；命令权限由后端策略控制。
全访问模式也不会解除提权和系统级安装禁令。

### 推荐开始方式

1. 按 [启动说明](../webui-development.md) 启动三项服务，并保存可用模型。
2. 使用临时项目或专门的开发目录，避免首次测试直接修改重要仓库。
3. 选择 Code 工作环境，再选择单 Agent 或集群。
4. 默认保持审批，提出一个小修改及明确的验证命令。
5. 检查工具调用、真实文件、测试退出码和 diff，再决定是否提交。

示例：

> 阅读当前项目，为加法函数增加一个边界条件测试，修复后运行项目已有测试。
> 不安装系统软件，不提交、不推送，最后说明修改了哪些文件。

## 三、Code Runtime 如何装配

Server 按模式、项目、工作区、模型和配置 revision 获取独立的 Code 运行时条目。
Code 装配不是在普通聊天中加一句“你是程序员”：它使用专门系统提示词、rails、工具和子 Agent。

`CodeAgentComponents` 组装的能力包括：

- Code 模式、任务规划、上下文处理和计划/模式切换相关交互 rails。
- 项目记忆与编码记忆，受 profile 中的记忆开关控制。
- 文件、命令、团队工具，以及按 profile 启用的 Worktree、Web 和 Todo 工具。
- Explore、Plan 子 Agent；Code 子 Agent 另受 `react.subagents.code_agent` 配置控制。

存在 LSP rail 不等于已经安装并启动所有语言服务器；
存在计划审批相关 rail，也不能推导所有 Core 交互类型都已被 WebUI 完整支持。
工具是否可用应核对最终模型请求 Schema、绑定服务和真实执行结果。

单 Agent 的子 Agent 是委派执行能力，不等于一个持久化 Team。
需要共享成员名册、邮箱和任务板时，应使用集群 Code 组合。

## 四、命令、审批与 Worktree

### 运行与调试

`bash` 使用受控命令运行时，工作目录在创建时绑定项目；
后台服务通过 `process_status`、`process_stop` 管理，不能只返回一个无人管理的 PID。
运行时负责输出上限、敏感内容过滤、超时、取消及进程清理。
安装依赖、联网和运行脚本是否执行，取决于后端审批策略及本机运行条件。

默认审批中，一次允许只对应当前调用，不能用后续普通聊天文字代替审批结果。
集群成员的审批也应回到原始成员调用，不能误批准其他成员。
Linux 命令隔离依赖本机支持条件；相关诊断失败时不应通过关闭安全限制强行继续。

### Worktree 生命周期及当前注意点

启用相应 profile 后，`enter_worktree` 和 `exit_worktree` 通过 Core Worktree 能力管理隔离目录。
进入时创建/选择项目内 `.worktrees` 下的工作树并绑定目录上下文；
退出默认保留，删除及丢弃改动必须明确指定。关闭运行时不应擅自删除工作成果。

当前文件工具可读取活动 `CwdContext`，但 `ManagedCommandRuntime` 的进程目录在构造时固定。
因此不能承诺一次 `enter_worktree` 后所有已创建的命令工具都自动切换目录。
在依赖这一组合前，必须核对实际命令工作目录、文件位置和 diff 所属路径。
不要把 Worktree 工具存在写成“所有执行路径均已统一切换”。

同样，多成员并发写一个文件不由任务队列自动解决冲突。
建议明确成员文件范围，或者在验证过的独立工作树中分工，再显式进行整合。

## 五、Git、diff 与撤销恢复

页面 Git 功能通过 Gateway，而不是 Vite 直接读取本机文件。

| 通道 | 接口 | 职责 |
| --- | --- | --- |
| `/ws` | `project.git.status`、`probe`、`init` | 查询仓库状态、探测与显式初始化 |
| `/ws` | `project.git.switch_branch`、`create_branch` | 切换或创建分支 |
| `/ws` | `project.git.commit`、`push` | 显式提交与推送 |
| `/ws` | `project.git.diff_status`、`turn_diff_list`、`turn_diff` | 当前变更和轮次变更查询 |
| `/ws/git` | `project.git.diff_watch`、`diff_files_watch`、`diff_detail_watch` | 订阅概览、文件列表及详情 |
| `/ws/git` | `project.git.diff_unwatch` | 取消订阅 |
| `/ws/git` | `project.git.discard_turn_changes`、`redo_turn_changes` | 撤销或恢复指定轮次变更 |

表中同一行的简写方法名均保留 `project.git.` 前缀。
订阅属于对应 WebSocket，连接关闭后清理；变更通知需要去重和防抖。
轮次 diff 由 `ProjectDiffService` 管理，与当前工作区相对 Git 的 diff 不是同一概念。
撤销前应检查当前文件与所选轮次的关系，不能将其当作无条件覆盖用户后续编辑的命令。

普通目录尚未初始化 Git 时，文件编辑可以继续，但 Git 操作应明确报告 `GIT_NOT_INITIALIZED`。
系统不会为了执行一次 Git 命令自动初始化用户项目或向上搜索另一个仓库。
推送还需要服务器上的 Git 认证、远端权限与网络；支持 RPC 不代表这些条件自动满足。

## 六、集群 Code 与恢复

集群 Code 使用 [Swarm 执行链](swarm-mode.md)：Leader 创建成员和任务，
成员处理邮箱与任务，回报后触发验收和汇总。
与普通集群不同的是成员使用 Code 工作环境，并需要明确产物所属项目或工作树。

一次可靠的协作交付应满足：

1. Leader 与成员记录一致的项目归属，或清楚记录各自工作树路径。
2. 成员实际写入文件并运行检查，回报工具结果，不只返回计划。
3. Leader 能读取成员产物，在正确目录验收。
4. 页面 diff 对应真正修改的目录，团队侧栏对应真实成员与任务。
5. 文件交付通过附件工具，不能把服务器绝对路径当成浏览器可下载链接。

刷新和切换会话恢复元数据、历史、团队快照及持久化变更信息，不代表恢复仍在运行的子进程。
失败任务的恢复规则见 [Team 恢复说明](../team-resume-recovery.md)。
停止生成、撤销文件变更、终止后台服务是不同操作，不能互相替代。

## 七、排障与验证

| 现象 | 检查点 |
| --- | --- |
| 文件写入默认目录 | 会话项目绑定、运行时缓存键、工具实际工作区 |
| Bash 拒绝或中断 | 权限卡片、真实错误码、超时、进程隔离条件；不先归因于成员抢写权限 |
| 文件已改但 diff 为空 | 是否 Git 仓库、是否查看正确项目/工作树、订阅是否建立 |
| 只有 Leader，没有成员执行 | 是否调用创建/通信工具、邮箱是否触发执行、任务依赖是否满足 |
| 模型说完成但任务阻塞 | 成员失败、依赖未解锁、验收未执行；应看任务状态和工具结果 |
| Worktree 文件与命令结果不一致 | 文件上下文与受控命令工作目录是否一致 |

验证建议在临时 Git 仓库中完成“选择项目 → 聊天改代码 → 执行测试 → 查看 diff → 切换会话恢复”。
集群场景再增加两名成员分工、依赖验收、失败恢复与连续审批。
不以模型文字声称成功替代磁盘、退出码和协议断言。

源码与测试入口：

- [Code 装配](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/agent/CodeAgentComponents.java)。
- [Worktree 工具](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/WorktreeToolProvider.java)
  与 [命令运行时](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/ManagedCommandRuntime.java)。
- [项目与 Git RPC](../../jiuwenswarm-gateway/src/main/java/com/openjiuwen/swarm/gateway/channel_manager/web/WebHandlers.java)
  和 [Git 订阅](../../jiuwenswarm-gateway/src/main/java/com/openjiuwen/swarm/gateway/channel_manager/web/GitWebSocketService.java)。
- [轮次变更服务](../../jiuwenswarm-common/src/main/java/com/openjiuwen/swarm/common/project/ProjectDiffService.java)。
- [命令项目生命周期测试](../../tests/src/test/java/com/openjiuwen/swarm/tests/CommandProjectLifecycleIT.java)
  和 [集群 Code 审批测试](../../tests/src/test/java/com/openjiuwen/swarm/tests/TeamCodePermissionIT.java)。
- [浏览器验收目录](../../tests/webui)，执行方式见 [WebUI 开发说明](../webui-development.md)。
