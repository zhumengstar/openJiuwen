# career-strategy：职场长程生存与晋升策略

【华为 openJiuwen】Agent 职场长程生存与晋升挑战（CCF BDCI 2026）获奖作品，参赛队伍为 **乃龙**，获一等奖。

本目录保存参赛提交包的策略与设计文档，由 JiuwenSwarm 加载，通过 career-emulator MCP 与模拟环境交互；不包含模型、模拟器或运行凭据。

## 结构

```text
career-strategy/
  manifest.json                          # 队伍信息、运行模式、常驻策略指令
  README.md
  design/
    skills_design.md                     # 技能设计说明
    decision_report.md                   # 决策框架与实测记录
  skills/
    career-strategy/
      SKILL.md                           # 主协议（触发器 + 执行循环 + 铁律）
      references/
        game-model.md                    # 机制参考：回合结构、上限、淘汰、结算
        action-playbook.md               # 明牌行动的打法
        ledger.md                        # 台账模板与异常恢复
```

## 运行模式

`mode: agent` —— 单 Agent 模式。本提交不使用多 Agent 协作：本赛题的瓶颈是**跨月状态一致性与红线纪律**，而不是并行吞吐；多 Agent 会引入争抢同一 `choice` 序列的风险，并挤占单局预算。

## 设计要点

技能解决的是"现成 Agent 在长程不完全信息博弈里的三个结构性缺陷"：

1. **记不住账** —— 48 个月、上百次决策，且上下文会被压缩。对策：技能目录下的最小台账 + 固定的对账流程。
2. **看不见隐藏状态** —— 隐患值、晋升阈值、剧情选项后果都不可见。对策：把可观测的替代信号（每月口风、谈话语气、事后净变化）显式变成决策输入。
3. **会浪费行动** —— 属性有职级相关的硬上限，连续归零会淘汰。对策：贴着上限推进 + 红线优先级 + 明牌行动的组合枚举。

详见 [design/skills_design.md](design/skills_design.md)。

## 本地验证

先按 [CareerSim-BDCI26 开发仓库](https://github.com/Trenza1ore/CareerSim-BDCI26)（[GitCode 镜像](https://gitcode.com/SushiNinja/CareerSim-BDCI26)）的说明准备 JiuwenSwarm、career-emulator MCP 和模型配置。以下命令在该开发仓库的运行环境中执行，`SUBMISSION_DIR` 替换为本目录的绝对路径：

```bash
SUBMISSION_DIR=/path/to/agent-store/competition/ccf_bdci/workplace_survival/career-strategy
uv run python -m career_sim_runner validate --submission "$SUBMISSION_DIR"  # 契约与环境检查
uv run python -m career_sim_runner play --submission "$SUBMISSION_DIR"      # 跑一局并评分
uv run python -m career_sim_runner replay --live                          # 复盘
```

运行时会在 `skills/career-strategy/state/ledger.md` 写入台账，技能目录须可写。对局会调用模型并产生费用，历史实测记录见 [design/decision_report.md](design/decision_report.md)，其中各轮记录仅代表对应策略版本与对局环境。

## 许可证

本作品遵循仓库的 [Apache License 2.0](../../../../LICENSE)。
