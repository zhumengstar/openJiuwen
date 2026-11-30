# skills — 教育精品 Skill

本目录是教育专区的 **Skill 实现真源**。21 个 Skill 均为**原子 Skill**（不含子 Skill）。自研 Skill 以 `SKILL.md` 为唯一真源，部分附带 `scripts/`、`references/`、`assets/`、`resources/`、`prompts/`；第三方 Skill 按其收录约定额外**原样保留**原始 `README.md`。场景通过 `*.ref.yaml` 引用此处，不在场景内维护副本。

新建 Skill 请复制 [`_skill_template/`](_skill_template/)。

## 当前资产清单

统计：**21 个**（自研 14 + 第三方 7）。

两组的字段规范不同：自研组使用本专区 `_skill_template` 的 frontmatter；第三方组**保留其原始 `license` 与 `source_url`**，仅归一 `name` 与补齐 `metadata.zh_name`。规则见 [`../../README.md`](../../README.md) 的「第三方资产来源标注」。

### 自研 Skill — 14 个

覆盖率教学五环节。许可证随本仓库 Apache-2.0。

| 英文名称 | 中文名称 | 职责 | 主要资源 |
|----------|----------|------|----------|
| `eduswarm-leader-orchestrator` | 教研组长调度技能 | 教学多 Agent 编排与任务分派（LEADER 调度协议） | — |
| `lesson-planner` | 备课助手技能 | 依据课标与学情生成教案 | — |
| `courseware-maker` | 课件生成技能 | 生成结构化课件（含脚本与提示词模板） | `scripts/` `prompts/` `references/` |
| `ppt-craft-edu` | 课件生成助手技能 | 生成教学 PPT 大纲与页面结构 | — |
| `quiz-generator` | 出题助手技能 | 按知识点与难度出题 | `resources/` |
| `homework-assigner` | 作业分发助手技能 | 分层作业布置与分发 | — |
| `grading-assistant` | 批改助手技能 | 客观题判分 + 主观题批注 + 学情报告 | `resources/` |
| `exercise-recommend` | 习题推荐技能 | 按薄弱点推荐练习 | — |
| `learning-path` | 学习路径规划技能 | 生成个性化学习路径 | — |
| `knowledge-graph-builder` | 知识图谱构建技能 | 维护「班级→学生→薄弱点」知识图谱（Obsidian Vault） | `scripts/` `references/` `assets/` |
| `peer-discussion` | 同伴讨论引导技能 | 组织学生协作讨论 | — |
| `tutor-agent` | AI 辅导员技能 | 学生一对一答疑辅导 | — |
| `analyst-diagnosis` | 学情诊断技能 | 汇总批改与练习数据生成诊断报告 | `resources/` |
| `sandbox-lab` | 实训模板与指导设计技能 | 生成多语言实训沙盘与引导文档 | `references/` |

**职责边界提示**：`courseware-maker`（中文名「课件生成技能」，偏完整课件生成）与 `ppt-craft-edu`（中文名「课件生成助手技能」，偏教学 PPT 大纲）能力相近，中文名均含「课件生成」、历史上易混。收录时**保留二者各自的原中文名未做改动**。**二者的最终边界（合并 / 明确分工 / 改名消歧）留待维护者裁定**，见下文「待裁定事项」。

### 第三方 Skill — 6 个（`hermes-*`，MIT 许可证）

来自第三方教育技能库 `hermes-edu-skills`，frontmatter 中 `author` 为 `zhongwei`，`license` 为 `MIT`。**与我们自研 Skill 无衍生关系。**

| 英文名称 | 中文名称 | 学段 / 学科 | 上游 `source_url` |
|----------|----------|-------------|-------------------|
| `hermes-junior-biology-quick-practice` | 初中生物快速巩固技能 | 初中 / 生物 | `github.com/hezkvectory/hermes-edu-skills` |
| `hermes-teacher-physics-homework-generation` | 物理作业生成技能 | 小初高 / 物理 | `github.com/hezkvectory/hermes-edu-skills` |
| `hermes-adult-vocational-certificate` | 职业证书备考技能 | 成人 / 职业教育 | `github.com/hezkvectory/hermes-edu-skills` |
| `hermes-college-cet4-sprint` | 大学英语四级备考技能 | 高校 / 英语 | `gitcode.com/MaxWuSM/hermes-edu-skills` |
| `hermes-college-academic-writing` | 学术写作技能 | 高校 / 通识写作 | `gitcode.com/MaxWuSM/hermes-edu-skills` |
| `hermes-adult-workplace-writing` | 职场写作技能 | 成人 / 职业教育 | `gitcode.com/MaxWuSM/hermes-edu-skills` |

> ⚠️ **依赖披露**：本组 6 个 Skill 的原始 `requires_tools` 依赖 `context.load`、`entitlement.check`、`workflow.create`、`memory.write`（`hermes-teacher-physics-homework-generation` 另依赖 `practice.generate_items`、`practice.grade_answers`、`organization.query_context`）。这些是 **Hermes 平台专有工具，并非 openJiuwen 官方工具**，因此本组 Skill 在 openJiuwen 生态下**不能开箱即用**，需先做工具适配。收录目的是保留可复用资产，**不代表其可运行性已通过验证**。
>
> ⚠️ **来源不一致提示**：这 6 个文件的上游 URL 分别指向 `github.com/hezkvectory/` 与 `gitcode.com/MaxWuSM/` 两个账号，但 frontmatter 中 `author` 统一写作 `zhongwei`。**上游归属信息本身不自洽**，本专区原样保留 `source_url` 以便追溯，未做归并。

### 第三方工具 — 1 个（MIT 许可证）

| 英文名称 | 中文名称 | 说明 | 上游 |
|----------|----------|------|------|
| `workvault` | 知识库工具 | 把资料/数据整理成 Markdown 知识库，**通用工具、非教育专有** | `license: MIT`，`type: tool`，`metadata.version: 0.4.9` |

> `workvault` 在能力上属通用知识库工具，因随教育项目一起引入而暂置于此。**是否迁往 `workshop/tools/` 留待维护者裁定**，见下文。

## 收录时的规范化处理

迁入本仓库时对资产做了以下**可复核**的处理，均不改变技能行为：

| 范围 | 处理 | 说明 |
|------|------|------|
| 自研 14 个 | 删除逐个目录下的 `README.md` | 原文件为迁移脚本产物（正文即 `SKILL.md` 全文复制，且出现两个 H1），与本目录「自研以 `SKILL.md` 为唯一真源」的约定不符，删除无信息损失；`sandbox-lab` 原本即无 |
| 自研 14 个 | `SKILL.md` 补 `metadata.zh_name` | 取值与本文档及 [`../../README.md`](../../README.md) 名称表一致 |
| 第三方 6 个 | `name` 归一为目录名 | 迁入时为标识来源统一加了 `hermes-` 前缀，故同步 `name` 字段，避免目录名与 `name` 不一致 |
| 第三方 6 个 | 补 `metadata.zh_name` | 依据原文件 H1 中文名填写，未自创；其余字段（含 `license`、`source_url`、`metadata.hermes.*`）**原样保留** |

> 第三方资产除上表所列外**不做其它改动**，其原始 `README.md` 一并保留。

## 待裁定事项

以下两点属于**归属与边界的判断问题**，不是笔误，故在此显式提出而非擅自决定：

1. `courseware-maker` 与 `ppt-craft-edu` 的职责边界（合并 / 明确分工 / 改名消歧）
2. `workvault` 应留在 `workshop/skills/` 还是迁往 `workshop/tools/`

## 贡献说明

1. 新建原子 Skill：复制 [`_skill_template/`](_skill_template/) 后改名，保留 `SKILL.md`；`README.md` 与 `_sub_skill_example/` 可删除
2. `SKILL.md` 的 YAML 中 `name` 必须与目录名一致，`metadata.zh_name` 必须与名称表中文名一致
3. 每个 Skill 须在本文档与 [`../../README.md`](../../README.md) 两处清单登记
4. 第三方 Skill 单独成组，保留 `license` 与 `source_url`，并在本文件披露其外部依赖
5. 密钥只进 `.env`（提交 `.env.example`）；**学生 PII 语料不得入库**
6. 遵循仓库 [贡献指南](../../../../CONTRIBUTING.md) 与 [Agent 指南](../../../../AGENT_GUIDELINES.md)
