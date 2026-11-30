# workshop — 教育可复用能力

本目录存放**可被多个场景复用的教学能力件**。`scenario/` 下的场景通过 `*.ref.yaml` 引用本目录资产，**精品真源只在这里维护一份**。

| 子目录 | 用途 | 当前状态 |
|--------|------|----------|
| [`skills/`](skills/) | 精品 Skill（教学能力真源） | 21 个，见 [`skills/README.md`](skills/README.md) |
| `mcp/` | 协议服务（校务系统、题库、学情数据等） | 目录待建立 |
| `tools/` | 工具（脚本、校验器、转换器） | 目录待建立 |
| `builder/` | 教学资产构建器 | 目录待建立 |

## 命名与文档

各类型的英文名 / 中文名对照规则、名称表格式见 [`../README.md`](../README.md) 的「README 文档规范」。

## 贡献说明

1. 可复用能力件优先进 `workshop/`，**无明确场景归属也留在本目录**，不硬建场景
2. 新建资产先复制对应 `_*_template/`，再改名填写，不要从空白手搭
3. 新增 / 删除 Skill 后，同步更新 [`skills/README.md`](skills/README.md) 与 [`../README.md`](../README.md) 的资产清单
4. 第三方资产须标注来源与许可证，规则见 [`../README.md`](../README.md) 的「第三方资产来源标注」
5. 密钥只进 `.env`（提交 `.env.example`）；**学生 PII 语料不得入库**
6. 遵循仓库 [贡献指南](../../../CONTRIBUTING.md) 与 [Agent 指南](../../../AGENT_GUIDELINES.md)
