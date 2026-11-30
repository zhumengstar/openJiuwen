# 特性 20：Consumer 控制台与运行体验

## 特性概述

Consumer 前端是面向知识包使用者和管理员的 React 控制台，覆盖登录、工作空间选择、聊天、运行轨迹、知识包管理、配置中心、记忆/Evolution、观测和 Solver 工作台。它消费后端统一 API 和 `agent-stream.v2`，不在浏览器内复制业务执行逻辑。

## 主要功能区

| 功能区 | 能力 |
| --- | --- |
| 登录与账号 | 登录、Token 刷新、注销、密码修改和账号管理入口 |
| Chat | 新建/切换会话、知识包选择、消息输入、流式回答、取消和 HITL 交互 |
| Trace | 展示模型、工具、子 Agent、Checkpoint、Solver 和终态过程 |
| Evidence | 展示知识来源与运行事实证据 |
| 知识包工作台 | 导入、版本切换、文件/树/图浏览、启停、下载和数据源配置 |
| 配置中心 | 全局模型与系统配置、Workspace 配置、MCP、成员、个人记忆和主题 |
| Evolution | 查看和评审 Operation 改进建议 |
| Observability | 本地运行分析、筛选和性能查看 |
| Solver | 候选结果、作业状态和验证结论展示 |

## 运行体验

- SSE 增量渲染回答和过程事件。
- 连接中断后可基于 Run/Session 重新获取状态。
- 支持用户取消长任务和回答人工交互问题。
- Markdown 支持代码块、表格和长内容布局。
- 工作空间切换会重新加载知识包、会话和配置，避免跨空间展示旧状态。
- 对只读成员隐藏或禁用管理动作。
- 新手引导协助完成模型、知识包和数据源初始化。

## 前置条件

- Backend 和 auth-server 正常运行。
- 浏览器能访问前端、后端和 SSE 连接。
- 用户登录并至少拥有一个可访问 Workspace。
- 对话前配置默认模型；知识增强场景还需知识包和数据源。

## 边界与注意事项

- 前端显示的可用按钮不替代后端权限校验。
- Trace 为安全展示会省略或截断敏感参数和大结果。
- CheckPoint 开关只控制工具可见性，不自动为 Operation 生成阶段配置。
- 知识包建模不在本控制台范围内；工作台主要负责导入、浏览和运行管理。

## 主要代码依据

- `consumer/frontend/src/features/auth/`
- `consumer/frontend/src/features/chat/`
- `consumer/frontend/src/features/knowledge/`
- `consumer/frontend/src/features/settings/`
- `consumer/frontend/src/features/evolution/`
- `consumer/frontend/src/features/observability/`
- `consumer/frontend/src/features/solver/`
- `consumer/frontend/src/shared/`

