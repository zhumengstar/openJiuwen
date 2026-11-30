# xx：Career Controller v0.78

2026 CCF BDCI「Agent 职场长程生存与晋升挑战」xx队作品，获三等奖（队伍ID：369338）。参赛期间正式评测最高分为 **61.29**。

本目录开源最终选用的原始 `v0.78-quarter-feasible-set`：单Agent、单控制Skill，通过JiuwenSwarm和career-emulator MCP在48个月职场模拟中持续决策。`solution/`中的两个文件直接取自队名为xx的原始提交包，保留原始字节。

## 目录

```text
xx/
├── README.md
├── DESIGN.md                  # 设计、探索历程与实现边界
├── design/
│   ├── decision_report.md     # 独立实验复盘与最终选型依据
│   └── evidence_summary.json  # 历史事实摘录与来源校验
├── metadata.json
├── provenance.json            # 原始提交包与源文件SHA-256
├── SHA256SUMS                 # solution/中两个文件的校验值
├── .env.example               # 开发运行器的配置示例
├── LICENSE
└── solution/
    ├── manifest.json
    └── skills/career-controller/SKILL.md
```

`solution/`是可交给赛题运行器的作品目录；其他文件提供开源说明。最终Skill不调用包内脚本，也不读取本地日志或私有引擎变量。

## 核心方法

- **最新观察驱动的单步闭环**：观察、提交一个当前菜单动作、等待结果、再次观察；当前状态始终取最新工具返回。
- **逐字段容量学习**：在成功、同月同职级且无额外事件结算时核对实际增益，用公开零增长证据修正后续收益；晋升后清除旧容量。
- **季度可行组合比较**：先满足必要义务与预算、健康约束，再比较S/O/N缺口，包含菜单允许重复的低成本动作；组合只执行下一步后刷新。
- **分阶段风险义务**：付费清雷和免费避险分别记账，成功后核销，新季度重置。
- **阶段目标切换**：保护评审前交付；M48最终评审后按有效计分增量比较，应用容量和计分上限。

详见[设计说明](DESIGN.md)、[实验与决策复盘](design/decision_report.md)和[原始Skill](solution/skills/career-controller/SKILL.md)。

## 使用

### 1. 准备赛题运行环境

使用[CareerSim-BDCI26开发仓库](https://gitcode.com/SushiNinja/CareerSim-BDCI26)，按其README安装依赖、配置模型、初始化并启动JiuwenSwarm及career-emulator MCP。也可参考[赛题文档](https://career-emulator.readthedocs.io/)。

本作品依赖运行器提供的`skill_tool`及`show_employee_handbook`、`new_game`、`observe`、`take_action`对应的实际工具名称。无需额外安装策略脚本、模型权重或第三方Python库。

模型地址、密钥和模型名配置在运行器侧。可参考本目录的[.env.example](.env.example)，将值填入运行器的私有`.env`；具体模型别名以服务商和赛题运行环境为准。本次开源未触发新的整局评测。

### 2. 指定作品目录

在配置好的CareerSim-BDCI26目录中执行，将示例路径替换为本目录的实际绝对路径：

```bash
uv run python -m career_sim_runner validate --submission /absolute/path/to/agent-store/competition/ccf_bdci/workplace_survival/xx/solution
uv run python -m career_sim_runner play --submission /absolute/path/to/agent-store/competition/ccf_bdci/workplace_survival/xx/solution
```

`validate`同时检查提交目录和本地运行环境，需要先准备好运行器服务；`play`会调用模型并开始游戏。新局读取手册并创建一次会话，续局使用原session，动作后刷新，观察到终局后停止。

### 3. 校验原版

在`xx/`目录中执行：

```bash
sha256sum -c SHA256SUMS
```

Windows PowerShell可使用：

```powershell
Get-FileHash -Algorithm SHA256 -LiteralPath .\solution\manifest.json
Get-FileHash -Algorithm SHA256 -LiteralPath .\solution\skills\career-controller\SKILL.md
```

结果应与`SHA256SUMS`和`provenance.json`一致。目录中的Git属性固定`solution/`字节，避免检出时换行转换改变原始文件。

## 打包

打包时以`solution/`为根：ZIP根目录应直接包含`manifest.json`和`skills/`，不额外包一层`xx/`或`solution/`。重新压缩的ZIP文件哈希可能变化，源文件一致性以逐文件SHA-256为准；历史ZIP哈希记录于`provenance.json`。

## 结果与适用边界

正式最高分61.29为团队确认的参赛历史结果。Skill中的S/O/N表是规划参考，不是已公开的真实晋升门槛；HR风险仅能粗粒度估计。规则仍由模型执行，不能保证所有长程动作均符合预期，也不保证重跑获得相同成绩。

## 许可证

本目录作品按[Apache License 2.0](LICENSE)开源，与Agent Store许可证一致。JiuwenSwarm、赛题运行器和模拟器由各自项目提供，遵循各自许可证。
