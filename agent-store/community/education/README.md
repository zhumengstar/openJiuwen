# education — 教育行业 Agent 解决方案

本目录按**业务场景**与**可复用能力**组织资产：业务方案在 `scenario/`，精品 Skill / MCP / Tool 在 `workshop/`。

**Agent 实现只放在 `scenario/<场景>/agent/`，禁止在 `education/` 顶层再建 `agent/`。**

本专区与 [`../finance/`](../finance/) 采用**同一套组织约定**（分层目录、名称表、模板先行、`*.ref.yaml` 引用、安全底线），两者可互为参照。差异仅在于业务口径与资产内容。

## 目录结构

```
education/
├── scenario/
│   ├── _scenario_template/   # 场景骨架（含 dryrun、agent 文档模板）
│   └── <场景名>/
│       ├── README.md
│       ├── dryrun/           # 可运行样板（可空）
│       ├── agent/            # Agent 实现（可空）
│       ├── skills/ mcp/ tools/   # 多为 *.ref.yaml → workshop
│       └── dataset/ model/ doc/ testcase/
└── workshop/
    ├── skills/_skill_template/
    ├── skills/               # 精品 Skill（实现真源）
    ├── mcp/_mcp_template/    # 预留，暂未建立
    ├── tools/_tools_template/# 预留，暂未建立
    └── builder/              # 预留，暂未建立
```

## 资产关系

```
scenario/*/dryrun  ──引用──► 同场景 agent
scenario/*/skills|mcp|tools  ──*.ref.yaml──► workshop/*
```

- Skill / MCP / Tool **精品真源**只在 `workshop/` 维护一份
- 无明确场景归属的能力件留在 `workshop/`，不硬建场景
- 场景允许残缺（仅 agent / 仅 dryrun）；空子目录合法（可用 `.gitkeep`）

---

## README 文档规范

每个资产 README 须包含 **文档标题** 与 **名称表**：

| 部分 | 语言 | 说明 |
|------|------|------|
| 文档标题 | 中文 | 与名称表「中文名称」一致 |
| 名称表 · 中文名称 | 中文 | 业务名 + 中文类型后缀 |
| 名称表 · 英文名称 | 英文 | 业务名 + 英文类型后缀（短横线，如 `lesson-planner-skill`） |

中英文都是「业务名 + 类型后缀」，分列书写，互不混写。场景根目录无类型后缀；场景下的可运行样板、智能体须加后缀。

### 各类资产类型命名举例

下表仅为命名格式示例，**非已入库资产**。

| 资产类型 | 英文名称（示例） | 中文名称（示例） |
|----------|------------------|------------------|
| 场景 / scenario | `lesson-prep` | 备课助手 |
| 可运行样板 / dryrun | `lesson-prep-dryrun` | 备课助手可运行样板 |
| 智能体 / agent | `lesson-prep-agent` | 备课助手智能体 |
| 技能 / skill | `lesson-planner` | 备课助手技能 |
| 技能组合包 / skill-pack | `exam-sprint` | 考前冲刺技能组合包 |
| 协议服务 / mcp | `edu-school-data` | 校务数据协议服务 |
| 工具 / tool | `workvault` | 知识库工具 |

单资产 README / SKILL 的名称表统一为「第一列标签、第二列值」：

```markdown
| 中文名称 | 备课助手技能       |
| -------- | ------------------ |
| 英文名称 | lesson-planner     |
```

清单类 README（一张表列出多个资产）仍用「英文名称 | 中文名称」表头横排。

Skill 的 `SKILL.md` 另在文件头 YAML 中填写 `name`（英文名称）与 `metadata.zh_name`（中文名称），取值与名称表一致。

模板见各 `_*_template`。

---

## 第三方资产来源标注（本专区约定）

教育领域已有多个活跃的开源教学技能库，本专区**允许收录第三方 Skill**，但必须满足：

1. **许可证兼容**：仅收录 Apache-2.0 / MIT / BSD 等宽松许可证资产；在 `SKILL.md` 的 YAML 中保留 `license` 字段，并在名称表中单列许可证
2. **来源可溯**：在 YAML 中保留 `source_url` 指向原始仓库与该文件的原始路径
3. **字段归一**：第三方 `name` 必须与所在目录名一致；缺失的 `metadata.zh_name` 由收录方补齐（基于原文件标题，不得自创）
4. **依赖披露**：若原技能依赖其它平台专有工具，必须在 README 中列明，并标注在 openJiuwen 生态下**是否可直接运行**
5. **清单分组**：`workshop/skills/README.md` 中第三方资产单独成组，不与自研资产混排

> 收录第三方资产不等于背书其正确性；教学场景涉及学生数据，须自行复核脱敏与合规。

---

## 当前资产清单

下列与各子目录实际文件夹一致（模板 `_*/` 不计）。

### 场景（scenario）— 0 个

本专区场景层**待贡献**。教育业务闭环建议按教学五环节建模：

| 规划中的场景（未落地） | 说明 |
|------------------------|------|
| 备课 | 教案 → 课件 → 配套练习 |
| 授课 | 课堂活动设计、随堂互动 |
| 作业 | 分层布置与分发 |
| 批改 | 客观判分 + 主观批注 + 报告 |
| 学情 | 诊断报告与补救路径 |

> 上表为规划，**不是已入库资产**；落地后须从 [`scenario/_scenario_template/`](scenario/_scenario_template/) 复制。

### Skills（workshop/skills）— 21 个

完整清单与分组见 [`workshop/skills/README.md`](workshop/skills/README.md)。

| 英文名称 | 来源 | 中文名称 |
|----------|------|----------|
| `analyst-diagnosis` | 自研 | 学情诊断技能 |
| `courseware-maker` | 自研 | 课件生成技能 |
| `eduswarm-leader-orchestrator` | 自研 | 教研组长调度技能 |
| `exercise-recommend` | 自研 | 习题推荐技能 |
| `grading-assistant` | 自研 | 批改助手技能 |
| `homework-assigner` | 自研 | 作业分发助手技能 |
| `knowledge-graph-builder` | 自研 | 知识图谱构建技能 |
| `learning-path` | 自研 | 学习路径规划技能 |
| `lesson-planner` | 自研 | 备课助手技能 |
| `peer-discussion` | 自研 | 同伴讨论引导技能 |
| `ppt-craft-edu` | 自研 | 课件生成助手技能 |
| `quiz-generator` | 自研 | 出题助手技能 |
| `sandbox-lab` | 自研 | 实训模板与指导设计技能 |
| `tutor-agent` | 自研 | AI 辅导员技能 |
| `hermes-adult-vocational-certificate` | 第三方（MIT） | 职业证书备考技能 |
| `hermes-adult-workplace-writing` | 第三方（MIT） | 职场写作技能 |
| `hermes-college-academic-writing` | 第三方（MIT） | 学术写作技能 |
| `hermes-college-cet4-sprint` | 第三方（MIT） | 大学英语四级备考技能 |
| `hermes-junior-biology-quick-practice` | 第三方（MIT） | 初中生物快速巩固技能 |
| `hermes-teacher-physics-homework-generation` | 第三方（MIT） | 物理作业生成技能 |
| `workvault` | 第三方（MIT） | 知识库工具 |

### MCP（workshop/mcp）— 0 个

目录待建立。

### Tools（workshop/tools）— 0 个

目录待建立。

### Builder（workshop/builder）— 0 个

目录待建立。

---

## 如何开发一类资产（基于文件夹模板）

所有新资产都应**先复制对应 `_*_template`，再改名填写**，不要从空白目录手搭结构。

| 你要做的事 | 复制模板 | 目标路径 | 必填文档 |
|------------|----------|----------|----------|
| 新建业务场景 | [`scenario/_scenario_template/`](scenario/_scenario_template/) | `scenario/<scenario-name>/` | 根 `README.md` |
| 补可运行样板 | 模板内 `dryrun/` | `scenario/<scenario-name>/dryrun/` | 有内容时 `dryrun/README.md` |
| 补 Agent 实现 | 模板内 `agent/` | `scenario/<scenario-name>/agent/` | 有内容时 `agent/README.md`；建议 `metadata.json` |
| 新建原子 Skill | [`workshop/skills/_skill_template/`](workshop/skills/_skill_template/) | `workshop/skills/<skill-name>/` | `SKILL.md` |
| 新建 Skill 组合包 | 同上（保留根 `README.md` + 复制 `_sub_skill_example/`） | `workshop/skills/<skill-pack-name>/` | 根 `README.md` + 每个子目录 `SKILL.md` |

### 推荐步骤

1. **选类型**：场景方案 → `scenario`；可复用能力 → `workshop/{skills,mcp,tools}`
2. **复制模板**：整目录复制 `_*_template`，目录名改为英文短横线标识（如 `lesson-planner`）
3. **填文档**：按模板填写文档标题与名称表（见上文「README 文档规范」）；删掉模板提示块
4. **接依赖**：场景内对精品能力用 `*.ref.yaml` 指向 `workshop/`，**不要**在场景里长期保留实现副本
5. **登记清单**：更新本文「当前资产清单」，并更新 `workshop/skills/README.md`
6. **安全**：密钥只进 `.env`（提交 `.env.example`）；**学生姓名、学号等 PII 语料必须脱敏**

### 命令示例（Windows PowerShell）

```powershell
# 新建场景
Copy-Item -Recurse community\education\scenario\_scenario_template `
  community\education\scenario\my-scenario

# 新建原子 Skill（可删掉 README.md 与 _sub_skill_example，只留 SKILL.md）
Copy-Item -Recurse community\education\workshop\skills\_skill_template `
  community\education\workshop\skills\my-skill
```

---

## 贡献约定

1. 新业务样板进 `scenario/<场景>/`，可复用能力进 `workshop/skills/`
2. 每个场景根目录必须有 `README.md`；`dryrun` / `agent` 有实质内容时必须有各自 `README.md`
3. `workshop/skills` 资产清单写在 `workshop/skills/README.md`，并同步维护本文清单
4. 敏感信息只放 `.env.example`，禁止提交密钥；**学生 PII 语料禁止入库**
5. 第三方资产按上文「第三方资产来源标注」处理
6. 遵循仓库 [贡献指南](../../CONTRIBUTING.md) 与 [Agent 指南](../../AGENT_GUIDELINES.md)
