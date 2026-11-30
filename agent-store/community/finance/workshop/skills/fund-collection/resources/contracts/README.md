# references 索引（L3 · Agent 按需读取）

Agent 激活本 Skill 后用 `readFile` **按需**读取下列文件，**不要一次读完**。  
入口指引见根目录 [`SKILL.md`](../../SKILL.md)。

## 快速路径

| 顺序 | 文件 | 用途 |
|------|------|------|
| 1 | [workflow-branches.md](workflow-branches.md) | 分支树与终态 |
| 2 | [hitl-confirmations.md](hitl-confirmations.md) | 5 类 HITL |
| 3 | [fixed-phrases.md](fixed-phrases.md) | 固定话术（禁止 LLM 改写） |
| 4 | [command-codes.md](command-codes.md) | Versatile 指令映射 |
| 5 | [../schemas/collection-output-schema-v1.json](../schemas/collection-output-schema-v1.json) | 输出 JSON Schema |
| 6 | [../schemas/terminal-states.json](../schemas/terminal-states.json) | `COLLECTION_*` 终态码 |

## 集成与格式

| 文件 | 用途 |
|------|------|
| [openjiuwen-capabilities.md](openjiuwen-capabilities.md) | 宿主对接：registerSkill、VersatileClient |
| [openjiuwen-interaction.md](openjiuwen-interaction.md) | interact / INPUT_REQUIRED |
| [response-formats.md](response-formats.md) | pageCards / 回执形状 |
| [../schemas/collection-input-schema-v1.json](../schemas/collection-input-schema-v1.json) | 启动入参 |

## 人类运维 / QA（非 Agent 主路径）

打包、安装、pytest、CLI、T1–T10 → [docs/资金归集Skill测试和部署指导文档.md](../../docs/资金归集Skill测试和部署指导文档.md)。

发布文件清单 → [shared-files.json](shared-files.json)。
