# <中文名称>技能组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README 模板。  
> - 组合包根目录：本 `README.md`（必填）；英文名称填 `<skill-pack-name>`（与根目录名一致）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）；英文名称填 `<sub-skill-name>`（与子目录名一致）  
> - 原子 Skill（无子目录）：只需根目录 `SKILL.md`，英文名称填 `<skill-name>`，可不设本 README  

| 中文名称 | `<中文名称>技能组合包`     |
| ---- | ----------------- |
| 英文名称 | <skill-pack-name> |

`<一句话：本组合包覆盖什么业务工作流。>`

## 基本功能

- `<包级能力概述>`
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/<scenario-name>/`](../../../scenario/<scenario-name>/) 或「未挂场景」 |
| 典型流程 | `<步骤 A → 子 Skill1 → 子 Skill2 → 交付>` |
| 目标用户 | `<角色>` |

## 子 Skill 清单

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| `<sub-a>/` | `<sub-skill-name>` | `<中文名称>技能` | `<职责>` | 是/否 |
| `<sub-b>/` | `<sub-skill-name>` | `<中文名称>技能` | `<职责>` | 是/否 |

每个子目录必须包含符合标准的 [`SKILL.md`](./_sub_skill_example/SKILL.md)。

## 目录约定

```
<skill-pack-name>/
├── README.md                 # 组合包必填
├── <sub-skill-a>/
│   └── SKILL.md              # 子 Skill 必填
├── <sub-skill-b>/
│   └── SKILL.md
└── （可选共享）references/ scripts/ assets/
```

新建组合包时可复制 `_skill_template/`，将 `_sub_skill_example/` 复制为真实子 Skill 目录。
