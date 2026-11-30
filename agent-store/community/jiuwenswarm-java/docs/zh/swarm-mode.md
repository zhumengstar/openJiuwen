# 集群（Swarm）模式

[中文](swarm-mode.md) · [English](../en/swarm-mode.md)

[返回文档目录](README.md) · [单 Agent 模式](single-agent-mode.md) · [Code 模式](code-mode.md)

## 一、定位与职责

集群模式让 Leader 组织多个成员分工、通信、执行和汇总，适用于可以拆分的多步骤任务。
简单问答通常不需要集群；增加成员也会增加模型调用、上下文和协调成本。

默认使用 `mode=team`、`work_mode=work`，编码协作则组合 `mode=team`、`work_mode=code`。
这里的“集群”首先指多 Agent 协作，不要求多机部署，也不意味着每个成员都是独立操作系统进程。

| 层次 | 当前职责 |
| --- | --- |
| Agent Core | 通用 TeamBackend、TeamTools、任务和邮箱等能力 |
| Agent Runtime | 成员执行请求、流式调用、取消和服务生命周期 |
| Swarm | 模板、会话绑定、Core 适配、调度、成员运行、恢复及 WebUI 协议 |

不能只创建一个 Core TeamBackend 就认为成员会自动工作。
当前 Swarm 的 `TeamRunCoordinator` 与成员 transport 将任务和消息接入实际 Agent 执行。

## 二、默认模板与建队

### 首轮自动创建

新建集群会话后，可以直接发送任务，不必先手工创建团队。
`TeamControlService` 在首次需要执行时，为尚未绑定团队的会话选择默认模板、创建实体并保存绑定。
已有绑定优先复用，避免每轮重复建队。

默认模板取配置中的首个团队模板；仓库默认配置提供 `modes.team.jiuwen_team`。
其中默认使用 `spawn_mode: inprocess`，`enable_swarmflow: false`。
这些配置不代表所有 Python SwarmFlow 或远端部署功能都已经启用。
模板来源见 [资源配置](../../jiuwenswarm-resources/src/main/resources/config.yaml)。

初始只看到 Leader 可以是正常现象：动态团队需要模型真正调用创建成员工具后才增加成员。
模型回复中的成员名单不是侧栏数据来源。

### `team_mode` 如何推导

`team_mode` 是模板的组队策略，不是会话的 `mode=team`。
当前 [TeamModeResolver](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/harness/team/TeamModeResolver.java)
使用以下规则：

| 模板条件 | 生效策略 |
| --- | --- |
| 显式指定 `default`、`hybrid` 或 `predefined` | 使用该值；其他值报错 |
| 未指定，包含普通预定义 AI 成员 | 推导为 `hybrid` |
| 未指定，没有预定义成员，或只有 human/bridge 席位 | 推导为 `default` |

只有显式 `team_mode: predefined` 才锁定成员名单。
因此不能把当前默认行为描述为“所有团队固定 predefined”；也不能仅按旧讨论中的默认值修改配置。
需要动态创建成员时，应检查是否误用了固定名单模板。

## 三、工具与协作执行

当前 Swarm Team 工具适配向模型提供以下七个操作；实际请求仍受角色、绑定和权限约束。

| 工具 | 职责 |
| --- | --- |
| `build_team` | 确认当前会话团队，不另建一个脱离绑定的团队 |
| `spawn_teammate` | 按团队策略创建成员 |
| `list_members` | 查询成员及状态 |
| `create_task` | 创建任务及依赖关系 |
| `update_task` | 更新任务；不能用强制完成掩盖未完成执行 |
| `view_task` | 查询任务信息 |
| `send_message` | 单播或广播，并接通成员启动与邮箱唤醒 |

Core 包中存在其他 Team 工具，并不意味着它们已经全部作为 Swarm 模型工具公开。
任务领取等操作也可以由协调器内部执行，不应仅凭模型列出的工具名判断缺失或成功。

### 一次团队任务如何推进

1. Leader 接收用户目标，确定成员分工，创建或复用成员。
2. 任务进入任务板；满足依赖的任务可以入队并领取。
3. `send_message` 投递邮箱消息，触发尚未启动成员或唤醒可执行成员。
4. 初始任务、动态任务和邮箱消息共用成员队列；同一成员顺序执行，不同成员可以并行。
5. 成员执行真实模型与工具循环，回报结果，任务完成后解锁后续依赖。
6. 回报唤醒 Leader；Leader 验收并汇总，协调器同时检查任务板和成员执行结果。

消息成功入队不等于成员执行完成，`spawn_teammate` 返回成功也不等于已经交付文件。
存在未完成依赖、失败成员或未结束任务时，Leader 的成功总结不能将团队伪装成完成；
相应路径返回 `TEAM_INCOMPLETE`。

Leader 与成员继承明确的项目目录和权限；成员不能扩大父级权限。
共享项目中的并发写文件仍需任务划分或 Worktree 隔离，队列并不提供跨成员的同文件自动合并。

## 四、页面状态、持久化与恢复

### 查询接口各司其职

| 接口 | 用途 |
| --- | --- |
| `team.templates.list` / `team.bindings.list` | 查询模板和已有绑定 |
| `team.binding.create` / `team.session.bind` | 显式创建绑定、关联会话 |
| `team.snapshot` | 侧栏全成员、任务及团队状态的权威快照 |
| `team.members.get` | 保留 human 席位查询语义，不是全成员侧栏接口 |
| `team.history.get` | 团队事件和历史 |
| `team.mq.publish` / `team.external_event` / `team.human.message` | 消息、外部事件和人工成员入口 |

`team.snapshot` 包含 `members`、`tasks`、`state`、`skill_revision` 等字段。
有活动运行时的成员来源标为 `members_source=live`，持久化恢复标为 `db`。
页面应合并实时事件与快照，不能让迟到的历史覆盖新的成员或任务状态。

绑定、团队实体和按会话保存的运行快照由独立存储组件维护，
不应通过把团队内容塞入普通聊天正文代替持久化。
技能 revision 快照帮助确认成员使用的技能版本；它不是运行中任意更换技能的保证。

### 完成、失败、取消不是同一种状态

- 正常完成后的邮箱监听清理，不应把已完成成员改为取消。
- 执行失败保留为 `failed`；受依赖失败影响的任务保持阻塞。
- 页面任务词汇没有 `failed` 时，展示为 `blocked`，并保留真实 `execution_status=failed`。
- 下一轮用户请求恢复任务图：中断中的执行任务和失败任务可回到待执行，完成与明确取消的任务保留。
- 失败不会在同一轮无休止重试；下一轮用户请求是恢复边界。

浏览器重连、服务重启后的任务图恢复，以及重复执行一个外部命令，是三个不同问题。
不能承诺恢复已经中断的模型流，也不能自动重放未知是否成功的有副作用命令。
审批卡片不跨进程重启自动恢复，旧版本已经丢失的任务也不能凭空重建。
详细设计见 [恢复说明](../team-resume-recovery.md) 与 [权限续接说明](../team-code-permission-lifecycle.md)。

## 五、使用与验收示例

在临时项目内新建集群任务，可发送：

> 创建两个成员，分别将一段简短说明写入 a.txt 和 b.txt。
> 再创建一个依赖这两个任务的验收任务，实际读取两个文件后生成 summary.txt。
> 文件互不覆盖，只有全部验证通过后再汇总。

检查顺序：

1. 模型请求包含 Team 工具，页面出现真实工具调用。
2. `team.snapshot` 有新成员，任务板有真实任务和依赖，而不是固定的 “Task for 团队领导”。
3. 每个成员有实际执行事件，文件出现在选定项目。
4. 验收任务在前置任务完成后启动，结果与文件内容一致。
5. 刷新、切换会话后成员和任务恢复；重启恢复另行测试，不能用刷新代替。

远端成员、A2A、human 席位需要各自的路由、鉴权和运行条件。
默认本机集群测试通过，不代表真实多机故障恢复、所有 Python 团队组织功能或 SwarmFlow 已验收。

## 六、源码与测试导航

- [团队控制与首轮绑定](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/team/TeamControlService.java)。
- [模型工具入口](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/TeamToolProvider.java)
  与 [Core 适配](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/team/CoreTeamToolsAdapter.java)。
- [运行协调器](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/harness/team/runtime/TeamRunCoordinator.java)
  与 [侧栏快照](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/team/TeamHistoryService.java)。
- [动态执行链测试](../../jiuwenswarm-server/src/test/java/com/openjiuwen/swarm/server/team/TeamDynamicExecutionChainTest.java)。
- [生产 Bean 装配测试](../../tests/src/test/java/com/openjiuwen/swarm/tests/TeamRuntimeProductionContextIT.java)
  和 [Team Code 审批测试](../../tests/src/test/java/com/openjiuwen/swarm/tests/TeamCodePermissionIT.java)。

完整门禁见 [WebUI 开发说明](../webui-development.md)。
排查侧栏缺成员时先检查 `team.snapshot` 和事件，不要用 `team.members.get` 的 human 过滤结果替代。
