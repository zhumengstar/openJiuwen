# IntentAgent Builder 0.1.0 发布自检清单

本清单记录 `0.1.0` 候选版本的实际执行状态。`PASS`、`FAIL`、`BLOCKED` 和
`NOT_RUN` 分别记录，未执行项不视为通过。详细证据见
[0.1.0 发布验证报告](./reports/release-validation.md)。

## 1. 范围与版本

- [x] Python 分发包版本为 `0.1.0`
- [x] Intent Ingestion Agent、Data Factory Agent 和 Intent Agent Developer
  版本均为 `0.1.0`
- [x] Intent Agent Orchestrator 和 Evaluation Agent 标记为规划中
- [x] 包版本、实现、文档和 Release Notes 的交付范围一致
- [x] 未把规划能力或确定性测试替身描述为已交付的模型效果

## 2. 代码基线

- [x] 初始实现已通过 !504 合入，提交为 `03db0ba33cda70ac5b37377db4debe0fe5231173`
- [x] 版本提交 `b86870c9` 与 loopback 修复提交 `181aaeef` 已记录
- [x] 在独立 `intent-agent-builder-0.1.0` 环境完成安装和验证
- [x] `git diff --check` 通过
- [x] Ruff、mypy 和 `pip check` 通过
- [x] 版本修正 !526 已合入 `openJiuwen/agent-store:finance`
- [ ] 正式发布提交和 `0.1.0` 标签已经记录

## 3. 安装与制品

- [x] `python -m pip install -e ".[test,runtime,data-factory,dev]"` 成功
- [x] 仓库 wheel 构建成功并包含三个模块
- [x] 缺省原则、Router Schema、配置模板等运行资源进入制品
- [x] Developer 生成的 Intent Agent 可独立构建 wheel
- [x] 生成 wheel 可在全新 venv 中安装并调用 Runtime
- [x] 制品验证覆盖无上下文和带上下文请求

## 4. 测试结果

| 范围 | 结果 | 状态 |
| --- | --- | --- |
| Intent Ingestion Agent | `114 passed` | PASS |
| Data Factory Agent 非远程测试 | `81 passed` | PASS |
| Intent Agent Developer | `133 passed, 1 skipped` | PASS |
| 全仓非远程回归 | `328 passed, 1 skipped, 17 deselected` | PASS |
| 迁仓及版本修正最终全量复验 | `337 passed, 15 skipped` | PASS |
| 本地授权材料跨模块 E2E | 三个阶段通过 | PASS |
| Intent Ingestion 远程语义模型效果 | 未配置凭据 | NOT_RUN |
| Data Factory 远程 LLM/embedding | 17 项未执行 | NOT_RUN |

- [x] 原始分层材料的结构问题能够被明确检出
- [x] 修订后的 Intent 清单能够形成正式验收结果
- [x] Data Factory 能够交付主数据集、划分数据集和阶段报告
- [x] Developer 产物实际完成构建、隔离安装和 Runtime 调用
- [x] 未执行测试和已知偏差已单独记录

## 5. 文档

- [x] 根 README 和 `docs/README.md` 与当前能力一致
- [x] 三个已实现 Agent 均有使用指南
- [x] Intent Ingestion 和 Data Factory 有模块测试验收报告
- [x] Developer 使用指南记录公开 API 和验证结果
- [x] 部署说明区分已验证、规划中和未验证能力
- [x] `0.1.0` Release Notes 已更新
- [x] 跨模块发布验证报告已生成

## 6. 安全与数据

- [x] 本地授权输入材料和 E2E 中间制品未加入 Git
- [x] 发布脚本不记录源文件路径、名称、哈希或原始内容
- [x] 确定性测试只使用占位凭据
- [x] 模型地址、凭据和证书仍通过外部配置注入
- [ ] 依赖许可证和已知安全漏洞完成发布级复核

## 7. 部署与运行

- [x] Intent Ingestion Runtime 契约完成自动化验证
- [x] Data Factory A2A、Agent Card 和最小任务完成自动化验证
- [x] Developer Runtime Binding 和生成制品自检完成自动化验证
- [x] 本地持久化目录和 Artifact 位置可由调用方指定
- [x] 容器、多实例、性能和共享存储能力未被描述为已验证
- [ ] Docker、Kubernetes、Linux 和 macOS 完成验证
- [ ] 容量和 P95 性能完成验收

## 8. 发布确认

| 项目 | 内容 |
| --- | --- |
| 初始实现基线 | `03db0ba33cda70ac5b37377db4debe0fe5231173`（!504） |
| 版本修正提交 | `b86870c9` + loopback 修复 `181aaeef`（!526） |
| 正式仓版本修正合入提交 | `a9a8368b2df2be714d5ffc40264d361c7ec2ebbc` |
| 发布标签 | `finance-intent-agent-builder-v0.1.0`（待创建） |
| 候选工程结论 | `PASS`，存在明确的 `NOT_RUN` 项 |
| 待决策风险 | 远程模型、跨平台、容器、性能、许可证和漏洞复核 |
| 最终决策人 | 待 Maintainer 填写 |
| 最终决策时间 | 待填写 |
