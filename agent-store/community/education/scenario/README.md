# scenario — 教育业务场景

本目录承载**面向具体教育业务闭环的场景方案**。每个场景是一个独立文件夹，内含该场景的 `README.md`，以及按需出现的 `agent/`、`dryrun/`、`skills/`、`mcp/`、`tools/`、`dataset/`、`model/`、`doc/`、`testcase/`。

组织与命名约定见 [`../README.md`](../README.md)；新建场景请复制 [`_scenario_template/`](_scenario_template/)。

## 当前资产清单

| 英文名称 | 中文名称 | 状态 |
|----------|----------|------|
| —        | —        | 暂无场景入库 |

> `_scenario_template/` 是模板，不计入清单。

本专区场景层**待贡献**。教育业务闭环建议按教学五环节建模：备课 → 授课 → 作业 → 批改 → 学情。规划说明见 [`../README.md`](../README.md) 的「当前资产清单」。

## 贡献说明

1. 从 [`_scenario_template/`](_scenario_template/) 复制出新场景目录，英文名用短横线（如 `lesson-prep`），与目录名一致
2. 填写场景根 `README.md` 的文档标题与名称表；`agent/`、`dryrun/` 有实质内容时必须补各自 `README.md`
3. 场景需要复用 `workshop/` 的精品 Skill / MCP / Tool 时，在对应子目录放 `*.ref.yaml` 引用，**不要**在本目录长期保留实现副本
4. `dataset/` 只放**脱敏**样例数据；学生姓名、学号、成绩等 PII 一律不得入库
5. 落地后同步更新本清单与 [`../README.md`](../README.md) 的资产清单
