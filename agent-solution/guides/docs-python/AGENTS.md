# Python 文档 AI 维护规则

本文件只约束 `guides/docs-python/`。它是 AI Coding 的维护入口，不进入用户文档导航。

## 事实源

- Python Core 的事实源是 `agent-core` 仓的 `openjiuwen` 包；公开签名与行为以 `compatibility.md` 指定的版本及对应实现为准，不从 Java 同名能力推断。
- runtime 的公开签名与行为以 `agent-solution/common/agent-runtime-ext-python` 的源码、测试和部署级 E2E 为准。
- 版本和依赖只在 `compatibility.md` 维护；协议 wire 形态以 runtime 测试和实际响应为准。
- “已支持”必须同时说明实现入口、装配路径和验证等级；替身测试不能证明真实框架或后端可用。

## 文档职责

- `README.md`、`quick-start/` 负责导航，不复制完整契约。
- `architecture/` 解释心智模型与边界，不维护完整源码包地图。
- `how-to/` 写任务步骤、排错与验收；`api/` 写可调用符号；`spi/` 写外部实现义务。
- `conventions/project-conventions.md` 只保留简短、强制、可检查的工程规则。
- `examples/minimal-agent-service/` 是完整可复制工程；其余 Example 是类型或协议源码骨架，`snippets/` 只放可叠加片段。

## 编辑规则

1. 修改签名、配置键、事件名或错误形态前，先在对应事实源中核实。
2. 新业务 Agent 优先使用 agent-core；只有异构框架、远端协议或 runtime 验收替身才直接实现 `AgentHandler`。
3. Python 示例必须包含完整 import，并满足 `compatibility.md` 的组件适用范围与依赖约束。Core API/SPI 与 Runtime 服务示例分别验证，不绕过依赖上限混装。
4. 不把内部 helper、私有翻译器或测试替身写成公开 API/SPI。
5. 同一事实只保留一个正文来源，其他页面使用链接引用。
6. 新增或移动页面时，同步更新 `README.md`、对应 `overview.md` 和所有相对链接。
7. 修改示例后运行对应 `examples/<name>/tests`；测试不得依赖真实模型凭据。
8. 提交前至少检查 Markdown 链接、残留旧路径、版本字面量和示例导入。

## 导航索引

- `README.md`：版本、三条主路径、working baseline、能力入口和验证证据。
- `quick-start/overview.md`：五段 Golden Path；`build-first-agent.md`、`publish-agent-service.md`、`extend-openjiuwen.md` 分别对应新建、服务化和 SPI 二开。
- `quick-start/integrate-framework.md`：执行引擎专项实施指南，不重复通用七步法。
- `how-to/overview.md`：按 Build、Add capabilities、Integrate and operate 查任务；生产入口包括 `observability.md` 和 `production-readiness.md`。
- `api/overview.md`：可 import 的公开符号；`spi/overview.md`：按执行、协议、能力 Provider、基础设施与状态选择扩展缝。
- `spi/contract-testing.md`：所有用户 SPI 和高级端口共用的契约测试矩阵。
- `examples/overview.md`：独立最小工程、Agent 类型骨架和协议闭环骨架；`snippets/overview.md`：新增、替换、合并和仅验收动作。

## 仓库边界

本目录只收录开发 Agent 所需的架构、契约、任务路径、示例和版本基线。决策过程、审计报告、临时计划和验证日志不进入用户文档。
