# 长程职场规划 · 我们两个真厉害

JiuwenSwarm 单 Agent Skills 参赛包。通过公开 `career-emulator` MCP，在月度事件、季度资源分配和半年绩效之间持续规划，直到模拟器明确终局。

核心策略：先解除生存与组织风险，再根据真实绩效补足产出、技能和人脉；用公开增量比较季度组合，避免无效恢复与高代价低收益行动；用简短周期记忆保持跨事件承诺和异常恢复能力。

## 包结构

```text
solution/
  manifest.json
  README.md
  skills/career-planner/SKILL.md
  design/skills_design.md
  design/decision_report.md
```

## 官方环境复现

将本目录放入官方 `CareerSim-BDCI26` 仓库，按官方文档安装依赖，并在项目 `.env` 配置 `API_BASE`、`API_KEY`、`MODEL_NAME`。包内不提供或覆盖凭据。

```sh
uv sync --locked
uv run python -m career_sim_runner setup
uv run jiuwenswarm-start --name career_emu all
```

保持服务运行，在另一终端校验并启动：

```sh
uv run python -m career_sim_runner validate --submission solution
uv run python -m career_sim_runner play --submission solution
```

继续中断的同一局时，使用官方 `play --continue`，不要再次安装提交包或新建游戏；以官方运行环境说明为准。Windows 可设置 `PYTHONUTF8=1` 以正常显示中文。

## 运行约束与证据

- `manifest.json` 使用 `agent` 模式；全部游戏决策由 JiuwenSwarm 加载技能后执行。
- 不读取隐藏数据、模拟器实现或数据库；不硬编码剧情答案；不修改评测环境；不在技能里自行调用其他模型服务。
- 本地模型为 `deepseek-v4-flash`，不能等同于赛事页面标注的 `deepseek-v4.1-flash`。
- 设计详见 [Skills 设计](design/skills_design.md)，已完成验证、实验结果和局限详见 [实验与决策记录](design/decision_report.md)。
- 本包不含模型权重、密钥、完整对局日志、开发试验器或平台提交记录。
