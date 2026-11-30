# 我们两个真厉害 · 长程职场规划

`career-planner-v3` 是「我们两个真厉害」（队伍 ID 369839）在 2026 CCF BDCI「Agent 职场长程生存与晋升挑战」中获得二等奖的作品。`solution/` 收录了 2026 年 9 月 27 日提交的原版文件。

单个 `career-planner` Skill 通过 JiuwenSwarm 和公开的 `career-emulator` MCP 处理 48 个月的职场模拟。它在每次行动后重新观察，先处理生存和组织风险，再根据绩效缺口与实际收益分配资源。

## 复现

1. 检出参赛运行器的 `f61c738` 版本。[GitCode 镜像](https://gitcode.com/SushiNinja/CareerSim-BDCI26/tree/f61c738c72e51b77298cc1c14c7c6ebf4b6c527d)
2. 将本目录的 `solution/` 放到运行器仓库根目录，在运行器的 `.env` 中配置 `API_BASE`、`API_KEY` 和 `MODEL_NAME`，并按运行器文档准备公开 Dev 数据。
3. 按参赛包说明安装、校验并启动对局。原版 v3 的本地对局使用 `play --submission solution --timeout-s 14400`。[运行说明](solution/README.md)

[Skill 源码](solution/skills/career-planner/SKILL.md) · [Skills 设计](solution/design/skills_design.md) · [实验与决策记录](solution/design/decision_report.md)
