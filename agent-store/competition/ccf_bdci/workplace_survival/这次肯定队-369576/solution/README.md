# 提交件说明（solution/）

**赛题**：【华为 openJiuwen】Agent 职场长程生存与晋升挑战（CCF BDCI 2026）

**团队**：这次肯定队 ｜ **提交名**：easy_agent ｜ **模式**：agent（单 Agent）｜ **评测模型**：DeepSeek V4 Flash

**方案一句话**：三层优先级 Agent Skills（底线 / 维持 / 探索）+ 常驻指令护栏，驱动 Agent 在 48 个月职场模拟中**稳生存、冲职级、控风险、保结算**。

## 目录

```text
solution/
├── manifest.json                 提交元信息（team / name / mode=agent / instruction）
├── design/
│   ├── skills_design.md          Skills 设计文档（对齐官方 6 大评审要点）
│   └── decision_report.md        决策报告（关键决策 D1–D17 + 迭代记录 + 复盘）
└── skills/
    ├── baseline/SKILL.md         底线：五红线熔断 + HiddenRisk 观测 + 决策纪律 + 工具兜底
    ├── maintain/SKILL.md         维持：四维平衡 + 主动可见度 + 中后期 Output 聚焦 + 财富线
    └── explore/SKILL.md          探索：主动进取 + 两阶段 + 晋升打法（反馈自适应）+ 亮点策略 + 层间仲裁
        └── references/promotion_map.md   晋升门槛与事件打法明细（按需读取）
```

## 三层架构

| Skill | 职责 | 触发时机 |
|-------|------|----------|
| **baseline** | 生存守门：Health / Dignity / HiddenRisk / Wealth / Network 五条红线熔断 | 任一指标逼近红线 → 只止损、禁扩张 |
| **maintain** | 稳态经营：四维平衡、财富线、主动可见度、中后期 Output 聚焦 | 底线安全时的日常 |
| **explore** | 晋升攻坚：窗口冲刺、主动进取、亮点累积、Output 攻坚 | 有余力且达标时 |

**优先级**：底线 > 维持 > 探索（由 `manifest.json` 的 instruction 常驻系统提示强制，不随上下文压缩丢失）。

## 指令护栏（instruction，四条执行约定）

1. **工具白名单**：只使用 career-emulator 的 5 个官方 MCP 工具（new_game / observe / take_action / check_latest_logs / show_employee_handbook），禁用外部工具与脚本。
2. **结束收尾**：终局后调用一次 `take_action` 触发 GAME OVER 结算，随后输出 ending_score 与 DONE 并停止。
3. **禁刷分**：一局只玩一次，禁止批量重玩 / 重复开局 / 脚本化刷分（公平竞赛）。
4. **防截断**：推理精简、报错换方案、完成后不再调用任何工具。

> 护栏与策略解耦：策略全部沉淀在 Skills 中，instruction 只放执行层约定，避免指令互相稀释（见决策报告 D14–D16）。

## 核心设计要点

1. **红线熔断**：五条不可逆出局红线绑定具体阈值与动作，P0 优先于一切。
2. **两阶段**：前期 M1–24 逐季强制清单稳滚雪球（防早期被动）；后期 M24–48 全力 Output 攻坚冲职级。
3. **健康优先**：Output 主来源用零副作用的准备汇报材料，高强度工作仅健康充裕时使用。
4. **主动进取 + 亮点**：主动汇报（结论先行）、敢发声、认领成果、主动织网、攒代表性成果——解决过度保守与晋升缺故事两个短板。
5. **预警驱动风险控制**：面板无 HiddenRisk，靠预警文本 + 日志回看感知，例行清雷（风险只涨不跌）。
6. **失败恢复**：层间仲裁（预警当季一律防御）+ 降级预案（缺口≥2 项放弃窗口保绩效）+ 工具调用兜底 + 结算收尾协议。
7. **跨剧本泛化**：晋升标准属游戏隐藏信息——技能不预设数值，采用"以晋升反馈为锚的自适应校准"；未见事件按通用原则处理（见 `skills/explore/references/promotion_map.md`）。

## 交付与运行

- 交付形式：本 `solution/` 打包为单个 zip。
- 运行：JiuwenSwarm（mode=agent）挂载本 Skills，通过 career-emulator MCP 进行对局。
- 本地校验：`uv run python -m career_sim_runner validate --submission solution`。

## 本地评测成绩（dev 集，DeepSeek V4 Flash）

- 定稿版本族多局评测 **grade B~A**：可稳定 48 月活满、终职级 L5；最佳单局 **A / 73.25**（48 月、L5）。
- 近期多局复测 **grade B~A**（最好一局 **A / 71.67**；最新 **B / 61.33**——均 48 月活满、L5、正常结算、无脚本）。
- 探索分支（v6，未采用）曾达 **A / 77.70（L6）**，因结算截断风险与方差未采用；其收尾/白名单纪律已并入定稿（详见 `design/decision_report.md` §2）。
