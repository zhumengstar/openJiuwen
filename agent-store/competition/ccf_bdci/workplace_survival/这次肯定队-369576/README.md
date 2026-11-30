# 这次肯定队 · Agent 职场长程生存与晋升挑战

**2026 第十四届 CCF 大数据与计算智能大赛（CCF BDCI）**
赛题：【华为 openJiuwen】Agent 职场长程生存与晋升挑战 ｜ 目录：`competition/ccf_bdci/workplace_survival`
**奖项：二等奖**

本目录是获奖队伍「这次肯定队」（队伍 ID 369576）的开源作品，包含参赛 Skill 包、设计文档与答辩材料。

赛题背景、赛制与评测标准见[上级目录说明](../README.md)。

---

## 一、方案概述

一句话：**三层优先级 Agent Skills（底线 / 维持 / 探索）+ 常驻指令护栏**，让 Agent 在 48 个月的动态组织里稳生存、冲职级、控风险、保结算。

### 三层架构

| Skill | 职责 | 触发时机 |
| --- | --- | --- |
| **baseline** | 生存守门：Health / Dignity / HiddenRisk / Wealth / Network 五条红线熔断 | 任一指标逼近红线 → 只止损、不扩张 |
| **maintain** | 稳态经营：四维平衡、财富线、主动可见度、中后期 Output 聚焦 | 底线安全时的日常 |
| **explore** | 晋升攻坚：窗口冲刺、主动进取、亮点累积、Output 攻坚 | 有余力且达标时 |

**优先级：底线 > 维持 > 探索。** 该顺序由 `manifest.json` 的 `instruction` 常驻系统提示强制，不随上下文压缩丢失。

### 为什么不给指标做加权打分

这是本方案最核心的一个取舍。常见做法是把职级、财富、健康、风险加权求和求最优，我们放弃了，原因有两条：

1. **一票否决破坏可加性**。健康归零、风险爆雷是直接出局，不是「扣分」。加权求和在数学上无法表达这种非连续边界，它会把「健康 2 分」和「健康 8 分」当成同一维度的两个数值，而实际前者是死亡线。
2. **实测反证**。早期版本让六个技能并列、由模型自行权衡，在冲突指令间摇摆，成绩从 **B 掉到 D**（论文表 5：六技能并列 D / 37.29；三层流水线 B / 65.17）。改成显式优先级后成绩才稳定。

因此我们采用**字典序决策 + 硬阈值熔断**：先判红线，红线不过不进入下一层。

### 五步决策循环

论文算法 1，每回合执行：

```
读状态 → 查红线 → 判窗口 → 选动作 → 记反馈
```

判断顺序本身就是优先级；第五步把结果写回日志，构成闭环。

### 层间仲裁（三分支）

| 条件 | 动作 |
| --- | --- |
| 有风险预警 | 当季只清雷维稳，不扩张 |
| 无预警 且 缺口 ≤ 1 项 | 全力冲刺窗口 |
| 无预警 且 缺口 ≥ 2 项 | 降级，保住绩效 B，不硬冲 |

### 自适应晋升校准

晋升门槛是赛题刻意隐藏的机制，公开规则里没有。技能里**不预设任何晋升数值**，改为以晋升反馈为锚自我校准，三条规则：

- **基线法**：记录「成功 / 被拒」时的四维数值作为个人基线，下次补到基线 + 余量，级别越高余量越大；被拒按差距加倍补。
- **缺口管理**：优先补缺口最小、见效最快的那一项，超线不加码。
- **宁超勿欠**：四维全达标才进入晋升判定，宁可超额不踩线。

### 指令护栏（四条执行约定）

1. **工具白名单**：只使用 career-emulator 的 5 个 MCP 工具（`new_game` / `observe` / `take_action` / `check_latest_logs` / `show_employee_handbook`），禁用外部工具与脚本。
2. **结束收尾**：终局后调用一次 `take_action` 触发结算，输出 `ending_score` 与 `DONE` 后立即停止。
3. **禁刷分**：一局只玩一次，不批量重玩、不重复开局、不脚本化刷分。
4. **防截断**：推理精简、报错换方案、完成后不再调用工具。

护栏与策略解耦 —— 策略全部沉淀在 Skills 中，`instruction` 只放执行层约定，避免两者互相稀释。

---

## 二、目录结构

```text
这次肯定队/
├── README.md                       本文件
├── metadata.json                   Agent Store 元数据
├── solution/                       ★ 参赛提交件（与官方提交 zip 逐字节一致）
│   ├── manifest.json               提交元信息（team / name / mode / instruction）
│   ├── README.md                   提交件说明
│   ├── design/
│   │   ├── skills_design.md        Skills 设计文档（对齐官方 6 大评审要点）
│   │   └── decision_report.md      决策报告（关键决策 D1–D17 + 迭代记录 + 复盘）
│   └── skills/
│       ├── baseline/SKILL.md       底线：五红线熔断 + 风险观测 + 决策纪律 + 工具兜底
│       ├── maintain/SKILL.md       维持：四维平衡 + 主动可见度 + 中后期 Output 聚焦
│       └── explore/
│           ├── SKILL.md            探索：两阶段 + 晋升打法 + 亮点策略 + 层间仲裁
│           └── references/promotion_map.md   晋升与事件打法明细（按需读取）
└── docs/
    ├── 作品说明论文.pdf             官方作品说明论文（6 页）
    └── 答辩PPT.pdf                 决赛答辩材料（11 页）
```

`solution/` 保持官方提交结构不变，可直接作为 submission 目录复现，无需任何改动。

---

## 三、快速开始

### 依赖

- [JiuwenSwarm](https://openjiuwen.com/jiuwenswarm)（赛题指定版本，`mode=agent`）
- [CareerSim-BDCI26](https://github.com/Trenza1ore/CareerSim-BDCI26) 或 [GitCode 镜像](https://gitcode.com/SushiNinja/CareerSim-BDCI26)（本地模拟器与 `career_sim_runner`）
- Python 3.11+ 与 [uv](https://docs.astral.sh/uv/)
- 一个大模型 API（正式评测为 DeepSeek V4.1 Flash）

### 配置

在开发仓根目录创建 `.env`（**不要提交到版本库**）：

```bash
# .env.example
API_BASE=https://your-endpoint/v1
API_KEY=your_api_key_here
MODEL_NAME=deepseek-v4-flash
```

本地调试建议模型名与云端评测对齐，避免行为漂移。

### 校验与运行

```bash
# 1. 校验提交件结构合法
uv run python -m career_sim_runner validate --submission solution

# 2. 挂载 Skills 后通过 career-emulator MCP 对局
#    或使用 headless 模式批量跑局
```

赛题文档：<https://career-emulator.readthedocs.io/>

---

## 四、成绩与口径

本地评测使用开发集（dev 剧本），云端正式评测使用保密 Test 剧本。以下数字均来自本地开发集，**四个数字含义不同，不可混用**：

| 分数 | 含义 | 说明 |
| ---: | --- | --- |
| **71.67** | **提交版本代表局（A 级）** | 第 35 局，健康保护微调版，48 个月活满、终职级 L5，风险与身心维度满分 |
| 61.33 | 最终版合规加固后复测（B 级） | 第 36 局，同一版本族，体现版本族方差 |
| 77.70 | 探索分支峰值（A 级） | 第 23 局，高阶探索分支，**未采用**（固定阈值，6 次结算截断，方差不可控） |
| 73.25 | 激进探索版（A 级） | 论文表 5 记为「激进探索版 †」，首次 A 级；`solution/README.md` 从版本族角度称其为最佳单局 |

全量 36 局分布：A×6、B×12、C×7、D×2、E×9；**24/36 活满 48 个月**，活满即达到 L5 下限。

> 说明：晋升门槛、结算权重等属赛题隐藏机制，公开规则未给出。上文所有阈值均为**我们自己设定的内控安全边际**，不是对机制的声称，可随剧本调整。

---

## 五、设计文档索引

| 文档 | 内容 |
| --- | --- |
| [`solution/design/skills_design.md`](solution/design/skills_design.md) | Skills 设计：职责划分、协同方式、长期规划、能力选用 |
| [`solution/design/decision_report.md`](solution/design/decision_report.md) | 决策报告：D1–D17 关键决策、迭代路径、失败复盘 |
| [`docs/作品说明论文.pdf`](docs/作品说明论文.pdf) | 完整方案论文：架构、算法、实验、结论 |
| [`docs/答辩PPT.pdf`](docs/答辩PPT.pdf) | 决赛答辩：技术亮点与案例 |

---

## 六、许可证

本作品以 **Apache License 2.0** 发布，与 Agent Store 项目一致。详见仓库根目录 [LICENSE](../../../../LICENSE)。

---

## 致谢

感谢 CCF BDCI 组委会与华为 openJiuwen 社区提供赛题与评测环境，感谢 JiuwenSwarm 与 CareerSim-BDCI26 的开发者。
