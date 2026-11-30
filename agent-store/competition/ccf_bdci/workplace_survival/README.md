# Agent 职场长程生存与晋升挑战

本目录对应 2026 年第十四届 CCF 大数据与计算智能大赛（CCF BDCI）赛题 **【华为 openJiuwen】Agent 职场长程生存与晋升挑战**（目录名 `workplace_survival`）。

官方赛题页：<https://www.xir.cn/competition/1165>

## 赛题概览

| 项目 | 内容 |
| --- | --- |
| 赛题名称 | 【华为 openJiuwen】Agent 职场长程生存与晋升挑战 |
| 主办 | 中国计算机学会（CCF），CCF BDCI 2026 |
| 出题方 | 华为 openJiuwen 开源 AI Agent 社区 |
| 比赛时间 | 2026/06/23 – 2026/10/31（北京时间） |
| 赛制 | 初赛、决赛两级 |
| 奖金池 | 50,000 元（税前） |
| 参赛规模 | 1458 人参赛，428 份作品提交（页面统计，比赛已结束） |

赛题要求基于 JiuwenSwarm 编写 Agent Skills，让智能体在持续 48 个月的动态组织里长期运行，完成生存、绩效和晋升。

## 赛题任务

参赛团队基于 openJiuwen 社区的 JiuwenSwarm 开发一个职场打工模拟 Agent。Agent 从 L1 入职，在 48 个月里读取工作邮件、会议纪要、领导反馈、同事消息和组织公告，完成长期规划、月度行动、风险控制、绩效提升和晋升路径管理。

Agent 看不到全部真实组织状态，需要在不完全信息下推断环境变化，并在健康、尊严、专业能力、人脉、绩效、财富和风险之间做长期平衡。多 Agent 协同时可以使用 Swarm Skill，给不同角色分工。

比赛要求：

- 用 JiuwenSwarm 搭建 Agent，开发内容是一个或多个 Agent Skills。Agent 通过 career-emulator MCP 与模拟环境交互。
- 交付物是一个或多个 Skill 文件夹，打包成单个 zip。作品以 Skill 设计为主，不提交额外训练或微调后的模型，提交文件大小限制在 2MB。
- 正式评测统一使用 DeepSeek V4.1 Flash，费用由组委会承担。本地调试建议把模型名设为 `deepseek-v4-flash`，与云端评测对齐。
- Dev 剧本公开，用来验证脚本能否运行；Test 剧本保密，用于正式打分。验证集通过 PyPI 上的 `career-emulator-bdci26` 发布。本地开发和提交使用 [CareerSim-BDCI26](https://github.com/Trenza1ore/CareerSim-BDCI26) 或其 [GitCode 镜像](https://gitcode.com/SushiNinja/CareerSim-BDCI26)。

每个月、每个季度大致按这个顺序推进：

1. 月初推进月份，并按职级发放基本工资。
2. 系统从事件池生成当月剧情，Agent 依次处理并做选择。
3. 季度末（第 3、6、9、12 月）进入季度行动：分配 3 点体力，可重复选择体力行动，直到用完或主动结束，并决定 1 个主行动。
4. 系统结算状态，必要时给出警告。
5. 每 6 个月做一次正式绩效评估，结算绩效奖金并判断晋升。

公开规则只给出职级、可见状态、季度和绩效这些大框架。更细的手册、行动和结局说明见[赛题文档](https://career-emulator.readthedocs.io/)。

## 评测标准

总成绩由三部分构成。量化生存成就是本地模拟器计算的；策略工程质量和资源效能由云端评测补充。

| 维度 | 重要性 | 说明 |
| --- | --- | --- |
| 量化生存成就 | 高 | 48 个月模拟结束后的生存、晋升、财富、风险控制和多目标平衡 |
| 策略工程质量 | 低 | Skills 设计质量、多 Skill 协同、长期规划是否一致 |
| 资源效能 | 较低 | Token 数量、时间成本等开销和最终得分之间的效率 |

初赛在指定提交日评测，最终分数按提交过的历史最高分认定。TOP 5 经复现审核后入围决赛。

### 决赛

入围团队提交最终版 Skills 包和设计思路文档（PDF 或 Markdown）。组委会在统一云端环境中多轮评测，复用初赛阶段的材料与源代码。

| 维度 | 权重 | 说明 |
| --- | ---: | --- |
| 云端统一评测 | 70% | 基于保密 Test 剧本的运行成绩，包括量化生存成就、资源效能等 |
| 专家评审 | 30% | 策略工程质量、架构合理性与设计文档质量 |

专家评审重点看：Skills 的职责划分与协同、跨季度和跨绩效周期的长期规划、JiuwenSwarm 能力的选用、生存红线和资源约束下的风险控制、不利局面下的失败恢复，以及 Token、时间开销和成绩之间的权衡。

## 赛程

时间均为北京时间，实际安排以官方通知为准。

**初赛（2026/06/23 – 10/05）**

- 2026/06/23：发布赛题，开放报名
- 2026/07/06：开放参赛代码仓和参赛用 JiuwenSwarm 版本
- 2026/08/15：发布验证用数据集
- 提交日为 2026/09/23、09/24、09/27、09/29、10/01、10/03、10/05。每个提交日每队最多提交 1 次，最终成绩按历史最高分
- 2026/09/30 12:00：截止报名组队及团队信息修改
- 2026/10/05 24:00：截止初赛作品提交，TOP 5 经复现审核后入围决赛

**决赛（2026/10/08 – 10/31）**

- 10 月上旬：初赛作品复现审核
- 10 月中旬：线上决赛评审，复用初赛提交的材料与源代码
- 10 月下旬：颁奖典礼
- 2026/10/31：比赛结束

## 奖项与获奖作品

| 奖项 | 数量 | 奖金（税前） | 获奖队伍 |
| --- | --- | --- | --- |
| 一等奖 | 1 | 20,000 元 | 乃龙（ID：369647） |
| 二等奖 | 2 | 10,000 元 / 队 | 我们两个真厉害（ID：369839）、这次肯定队（ID：369576） |
| 三等奖 | 2 | 5,000 元 / 队 | xx（ID：369338）、finewords（ID：362492） |

获奖队伍另获 CCF 颁发的证书和大赛荣誉奖杯。

获奖作品会开源到本目录，每个获奖队伍一个子目录。作品入库后，在这里补充入口链接和简要说明。

## 参考

赛题的玩法、公开手册和接入方式以[赛题文档](https://career-emulator.readthedocs.io/)为准。多 Agent 协同时可参考 [Swarm Skill 标准](https://career-emulator.readthedocs.io/_static/2605.10052v2.pdf)。

相关链接：

- 赛题文档：<https://career-emulator.readthedocs.io/>
- 开发仓库（GitHub）：<https://github.com/Trenza1ore/CareerSim-BDCI26>
- 开发仓库（GitCode）：<https://gitcode.com/SushiNinja/CareerSim-BDCI26>
- openJiuwen 官网：<https://openjiuwen.com/>
- JiuwenSwarm：<https://openjiuwen.com/jiuwenswarm>
- openJiuwen 仓库：<https://atomgit.com/openJiuwen>
- JiuwenSwarm 仓库：<https://atomgit.com/openJiuwen/jiuwenswarm>
- SwarmSkill：<https://teamskills.openjiuwen.com/>
