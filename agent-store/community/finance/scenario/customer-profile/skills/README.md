# skills - 场景技能索引

| 中文名称 | 客户画像技能集 |
| ---- | ------- |
| 英文名称 | customer-profile-skills |

本目录为场景级**技能索引位**。技能的精品真源位于 [`../dryrun/backend/.agents/skills/`](../dryrun/backend/.agents/skills/)，本目录不维护副本。

## 技能清单

| 英文名称 | 中文名称 | 持有方 | 用途 |
| ---- | ---- | --- | --- |
| `customer-insight` | 客户洞察 Skill | dryrun/backend | 解读单个客户的画像、行为事件与状态演化（只读，不绕过授权门卫） |
| `customer-timeline` | 客户时间线 Skill | dryrun/backend | 还原事件与证据时间线，区分业务发生/系统接收/状态生效时间（只读） |
| `relationship-graph` | 关系图谱 Skill | dryrun/backend | 解读关系网络、家庭/企业关联与股权穿透，说明私有边裁剪（只读） |
| `nba-plan` | NBA 建议 Skill | dryrun/backend | 解释下一个最佳行动候选的命中依据、排除原因与有效期 |
| `prospect-list` | 名单经营 Skill | dryrun/backend | 按条件检索与受控圈选客户名单，解释分层/城市/标签统计口径 |
| `action-assist` | 行动助手 Skill | dryrun/backend | 为已存在的正式行动生成受控话术草稿并重验依据/资格/同意 |
| `action-outcome` | 行动结果 Skill | dryrun/backend | 回看行动结果与状态迁移历史，区分正式/演练、真实/合成（只读） |
| `value-funnel` | 行动效果 Skill | dryrun/backend | 按行动类型统计创建/触达/反馈/转化/流失漏斗（只做相关性对照） |
| `referral-handoff` | 转介协作 Skill | dryrun/backend | 查看客户可用的专业协作转介包及有效性（只读，不发送转介） |

## 规范说明

- 每个技能为自包含目录：`SKILL.md` + `scripts/` + 可选 `references/`
- `SKILL.md` frontmatter 使用标准字段：`name`、`description`、`allowed-tools`、`metadata`；中文名写入 `metadata.zh_name`
- 运行时通过 OpenJiuwen `SkillUseRail` 渐进加载：系统提示只放技能目录，正文按需读取
- `allowed-tools` 只声明技能可用的工具交集，不自动授予运行权限

## 真源与约定

| 项 | 说明 |
|----|------|
| 声明真源 | [`../dryrun/backend/.agents/skills/<name>/SKILL.md`](../dryrun/backend/.agents/skills/)（Agent Skills 开放目录规范 + 本仓原子 Skill 模板） |
| 执行真源 | [`../dryrun/backend/app/api/agent.py`](../dryrun/backend/app/api/agent.py) 的 `build_tools`（工具合同）+ [`../dryrun/backend/app/services/`](../dryrun/backend/app/services/)（领域实现），经 `agent_runtime.py` 绑定为 `LocalFunction` |
| 挂载方式 | `agent_runtime.py` 为每个专家子代理各建一个 `SkillUseRail(skills_dir=skill_roots(), skill_mode="all", include_tools=False, enabled_skills=…)`；主 Agent 不挂技能，只经 `task_tool` 委派 |
| 外部技能根 | `CDP_SKILLS_DIRS`（`os.pathsep` 分隔）可追加项目外技能目录，同名以项目根优先；引用外部资产无需复制副本 |
| 是否入 workshop | 否。9 个技能均为场景专属业务规则（绑定本场景 Evidence/Claim/State 链、Principal 授权门卫与领域服务），脱离 `dryrun/` 无法运行；入 `workshop/skills/` 只会产生第二份真源 |
| 是否放 `*.ref.yaml` | 是（显式声明不外引）。见 [`customer-profile-skills.ref.yaml`](customer-profile-skills.ref.yaml)：`no-external-ref: true` + 理由，说明本场景 9 个技能均为场景专属、精品真源留在 `dryrun/`，不引用 `workshop/`；若后续沉淀出跨场景可复用能力，按 `community/finance/README.md` 约定迁入 `workshop/skills/` 并在此改为指向 `workshop/` 的引用 |

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| 技能真源 | [`../dryrun/backend/.agents/skills/`](../dryrun/backend/.agents/skills/) |
