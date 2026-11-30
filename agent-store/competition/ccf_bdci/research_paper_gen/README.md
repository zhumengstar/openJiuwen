# 基于 JiuwenSwarm 的 Agent 科研论文自动生成

本目录对应 2026 年第十四届 CCF 大数据与计算智能大赛（CCF BDCI）赛题 **【华为 openJiuwen】基于 JiuwenSwarm 的 Agent 科研论文自动生成**（目录名 `research_paper_gen`）。

官方赛题页：<https://www.xir.cn/competition/1167>

## 赛题概览

| 项目 | 内容 |
| --- | --- |
| 赛题名称 | 【华为 openJiuwen】基于 JiuwenSwarm 的 Agent 科研论文自动生成 |
| 主办 | 中国计算机学会（CCF），CCF BDCI 2026 |
| 出题方 | 华为 openJiuwen 开源 AI Agent 社区 |
| 比赛时间 | 2026/06/23 – 2026/10/31（北京时间） |
| 赛制 | 初赛、决赛两级 |
| 奖金池 | 50,000 元（税前） |
| 参赛规模 | 1447 人参赛，325 份作品提交（页面统计，比赛已结束） |

赛题依托 openJiuwen 的蜂群智能体架构，要求参赛队开发智能体，自动完成 Agent 方向科研短论文的生成。

## 赛题任务

开发智能体，完成比赛方指定 Agent 方向的科研短论文（Short Paper）全流程或半流程自动化生成。流程覆盖：

选题拆解 → 文献调研 → 方法设计 → 论文撰写 → 结果分析

输出需符合学术规范。建议使用 ICLR 模板，以便用 Stanford Agentic Reviewer 做自动化评测。

建议主题（聚焦 Agent 关键技术）：

- Agent 上下文工程设计
- Agent 记忆引擎设计
- Agent 自演进

推荐实现路径：

- 基本思路：基于 JiuwenSwarm，用单个 skill 或 team skill 完成论文自动化生成。
- 进阶思路：修改 JiuwenSwarm 源码，通过 rail 扩展 harness 能力。

## 评测标准

初赛与复赛共用四维评价框架，满分 100。赛程里的第二阶段称为决赛，评测页中对应表格标题为「复赛评分标准」。

### 初赛（100 分）

| 维度 | 分值 | 说明 |
| --- | ---: | --- |
| 论文质量 | 60 | Stanford Agentic Reviewer 官方评分 40 分，论文评测 Agent 评分 20 分 |
| Agent 系统能力 | 15 | 根据 Agent 源码与设计文档 |
| 资源消耗 | 10 | 根据资源与成本相关设计及资源报告 |
| openJiuwen 贡献 | 15 | 代码（bug fix / feature 等）、Skill、说明文档、PR 链接或 patch |

### 决赛 / 复赛（100 分）

| 维度 | 分值 | 说明 |
| --- | ---: | --- |
| 论文质量 | 60 | Agentic Reviewer 自动评分 20 分，专家评审 20 分，长文生成与跨主题泛化测试 20 分 |
| Agent 系统能力 | 15 | 源码与设计文档，并结合专家复核 |
| 资源效率 | 10 | 根据决赛现场复现的实际资源消耗 |
| openJiuwen 贡献 | 15 | 对 openJiuwen 的代码与生态贡献，并结合专家复核 |

初赛按各队在五轮排行中的最高得分排序，TOP 5 经复现审核后入围决赛。

## 赛程

时间均为北京时间，实际安排以官方通知为准。

**初赛（2026/06/23 – 10/09）**

- 2026/06/23：发布赛题，开放报名
- 2026/07/01 – 07/31：第一轮提交
- 2026/08/01 – 08/20：第二轮提交
- 2026/08/21 – 09/10：第三轮提交
- 2026/09/11 – 09/28：第四轮提交
- 2026/09/29 – 10/09：第五轮提交
- 2026/10/09 12:00：截止报名组队及团队信息修改
- 2026/10/09 24:00：截止初赛作品提交

**决赛（2026/10/09 – 10/31）**

- 10 月上旬：提交复现资料与决赛答辩材料
- 10 月中旬：线上决赛评审
- 10 月下旬：颁奖典礼
- 2026/10/31：比赛结束

## 奖项与获奖作品

| 奖项 | 数量 | 奖金（税前） | 获奖队伍 |
| --- | --- | --- | --- |
| 一等奖 | 1 | 20,000 元 | 研枢科技（ID：362202） |
| 二等奖 | 2 | 10,000 元 / 队 | summer（ID：364330）、Blacklions（ID：367934） |
| 三等奖 | 2 | 5,000 元 / 队 | IsMyGo（ID：369459）、toagi（ID：362080） |

获奖队伍另获 CCF 颁发的证书和大赛荣誉奖杯。

获奖作品会开源到本目录，每个获奖队伍一个子目录。作品入库后，在这里补充入口链接和简要说明。

## 参考标杆

赛题参考 Analemma（日行迹）的 FARS（Fully Automated Research System，全自动研究系统）。FARS 把科研流程拆成 Ideation、Planning、Experiment、Writing 四个模块，用多智能体流水线完成从研究假设到论文成稿。公开运行中，它在约 228 小时内完成 100 篇 AI 短论文；经 Stanford Agentic Reviewer（ICLR 评审标准）打分，平均分为 5.05 / 10。原理、运行数据和能力说明见官方赛题页「数据与评测」。

相关链接：

- openJiuwen 官网：<https://openjiuwen.com/>
- openJiuwen 仓库：<https://atomgit.com/openJiuwen>
- JiuwenSwarm：<https://atomgit.com/openJiuwen/jiuwenswarm>
- JiuwenSwarm 快速上手：<https://atomgit.com/openJiuwen/jiuwenswarm/blob/develop/docs/zh/Quickstart.md>
- SwarmSkill：<https://teamskills.openjiuwen.com/>
