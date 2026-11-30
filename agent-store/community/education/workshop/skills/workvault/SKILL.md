---
name: workvault
description: 把数据/资料变成 Markdown 知识库的通用工具，带 Agent 会话记忆。能力：run（结构化数据按模板转笔记）、compile（原始资料交给 LLM 编译成结构化 wiki）、query（基于 wiki 回答并可选归档）、session/memory（会话记忆：写入/检索/提炼/确认，透明 Markdown 记忆）、lint（wiki 健康检查）。适合"保存/整理/查询知识库 + 跨会话记住用户信息"。（触发词：知识库、安装知识库、使用知识库、上传至知识库、建立知识库、创建知识库、录入知识库——提到这些即用 workvault）
category: edu
type: tool
triggers: [知识库, 安装知识库, 使用知识库, 上传至知识库, 建立知识库, 创建知识库, 录入知识库, 查询知识库]
license: MIT
metadata:
  version: 0.4.9
  keywords: [knowledge-base, notes, wiki, memory, mcp, obsidian-optional]
  zh_name: "知识库工具"
---

# workvault

把「数据 / 资料」变成「结构化 Markdown 知识库」的通用工具，内置 Agent 会话记忆。
任意 Markdown 目录即 vault（Obsidian 可选，装上插件只是多一层可视化）。
> **收录说明（重要）**：为控制仓库体积并避免提交构建产物，本仓库**未随附 `cli.js`**（上游 TypeScript 的 esbuild
> 打包产物），也**未包含其 TypeScript 源码与构建脚本**。因此当前目录只有 `SKILL.md`、`README.md`、入口脚本与
> `templates/`，**开箱不可直接运行**；请从上游 workvault 仓库获取源码与产物，或用环境变量
> `WORKVAULT_CLI` 指向自备的 `cli.js`。

脚本找不到 `cli.js` 时会尝试自动执行 `npm install && npm run build:cli`（仅在补齐上游源码后可用）；
也可以显式执行 `python scripts/workvault_cli.py build`。

# 给 Agent 的指令（整段可复制进任意 Agent 的系统提示；eduSwarm 等加载本 SKILL 正文时自动生效）

- **workvault 是一个工具（通过运行脚本调用），不是目录、不是工作区名**。听到"用 workvault 做 X"，动作是运行入口脚本，而不是找目录或反问用户"workvault 在哪"。
- **入口脚本**（统一，子命令参数与下方示例一致）：
  `python3 <workvault 安装目录>/skills/workvault/scripts/workvault_cli.py <子命令> [参数]`
- **vault（知识库）位置不问用户**，解析顺序：`--vault <目录>` ＞ 环境变量 `WORK_VAULT_VAULT` ＞ 配置文件 ＞ **默认 = 运行命令时的当前目录下的 `.workvault`**（零配置自动创建并提示）。不知道 vault 在哪 → 先运行 `... workvault_cli.py doctor`，按输出行动。
- **口语 → 命令映射**：
  - "检查知识库健康" → `lint`（报告页面数、断链、孤立页、矛盾线索）
  - "把资料/文件收进知识库" → `compile --input <资料目录或文件>`
  - "把这份数据/口述的数据同步成笔记" → `run --profile <profile名> --data <数据.json>`（字段未知时先读 `templates/profiles/<名>.json` 再填）
  - "查知识库里的事 / 基于知识库回答" → `query --question <问题>`
  - "我记过的事 / 查记忆" → `memory search --query <关键词>`
  - "记住 / 记录这个" → `memory write|capture`
- **报错时先自愈再问人**：先跑 `doctor`（纯离线，输出 vault/LLM/构建状态），按提示处理；仍失败再把错误原样转述用户，并说明已尝试的步骤。
- **知识库唯一入口**：知识库只通过本工具维护。若宿主环境自带同类"知识库/LLM Wiki"内置工具（如 jiuwenswarm 的 wiki_ingest），**不要使用**——它们会生成示例骨架，用户不想要。
- **vault 位置由部署决定，不猜不写死**：以 `--vault` > 环境变量 `WORK_VAULT_VAULT` > 配置文件为准；部署时通过环境变量或配置文件注入具体目录，不要在提示词里硬编码路径。
- **数据获取在前，入库在后**：输入必须真实存在——用户口述、文件、或宿主环境查询结果；不知道数据在哪 → 先问用户或先查宿主数据源，**绝不编造/脑补数据**。
- **引用结论而非重算**：统计/分析类数字（比率、排名、薄弱点、汇总等）优先**直接引用已存在的结构化结论**（库内统计页、指标字段、标签聚合），不要自行重新计算；确需计算时，在页面里写清口径（满分制、分子/分母、时间范围）。宿主环境或库内若已有口径说明/统计口径页，以它为准。
- **禁用旧概念**：不要使用 `.llm_wiki` 等旧目录名；知识库就是 vault 根目录下的 `wiki/`、`memory/` 等目录。

## 统一入口脚本（推荐，装备即用）

本技能自带脚本 `scripts/workvault_cli.py`：运行它等于运行 `node cli.js`，
自动定位产物、缺失时尝试自动构建，不依赖当前目录；子命令参数与下面的 `node cli.js` 示例完全一致。

```bash
python scripts/workvault_cli.py <子命令及其参数...>

# 例：自检 / 构建 / 搜记忆 / 写记忆 / 会话开始
python scripts/workvault_cli.py doctor
python scripts/workvault_cli.py build
python scripts/workvault_cli.py memory search --query 咖啡
python scripts/workvault_cli.py session start --focus "今天主题"
python scripts/workvault_cli.py help
```

- `doctor`：纯离线自检，输出 vault 位置/页面数/LLM key 配置/构建状态——Agent 不确定或命令报错时先跑它
- 产物缺失时会先尝试自动构建（幂等，产物已存在则跳过）；本仓库未随附产物与源码，通常需先按上方「收录说明」自备 `cli.js`
- skills/ 被复制到仓库之外时，设置环境变量 `WORKVAULT_CLI=<workvault 安装目录>\cli.js` 即可
- `WORK_VAULT_VAULT` / `WORK_VAULT_API_KEY` 等环境变量会自动透传

下面所有示例均可把 `node cli.js` 换成 `python scripts/workvault_cli.py`。

## run：数据 → 笔记（确定性）

```bash
node cli.js run --vault <vault目录> --profile <person|article|project|...> --data <数据.json> [--dry-run]
```

- 数据为 JSON 数组，一条记录一篇笔记；profile 定义模板/输出目录/增量
- 通用内置 profile：person、article、project；示例包见 examples/

## compile：资料 → wiki（LLM 编译）

```bash
node cli.js compile --vault <vault目录> --schema templates/schemas/wiki.AGENTS.md \
  --input <资料目录或文件> \
  --provider openai --api-base <API> --api-key <KEY> --model <模型> [--max-tokens 8192] \
  [--instruction "自然语言指令"]
```

- 把原始资料交给 LLM 编译成 wiki 实体/概念/主题/index，带双链、来源标注与 claims 台账
- 编译前自动读取已有 wiki（index + 页面清单）喂给 LLM：新资料对应已有实体/概念 → 更新整页；全新概念 → 新建页；矛盾 → 页内标注分歧 + claims 记 conflict_with
- 每次编译动作写日志到 `<vault>/wiki/.logs/wiki.md`

- 录入流程（优先级，重要）：向知识库录入数据时按此顺序——
  ① 查询/取数（如 EduSwarm 的 class/analytics/submission 数据）→ 组装成 profile JSON；
  ② 优先 `run --profile 学情/班级/知识点 --data <json> --vault <vault>`（模板渲染，离线、无需 LLM）；
  ③ 完成后 `lint` 检查；
  ④ 仅在资料为非结构化文本（报告全文/口述/文章）且 LLM 已配置时才用 `compile`；
  LLM 未配置（doctor 显示 LLM: echo）时**禁止**用 compile/query，一律走 run + 手写。
- 写入约定：向 wiki 写页面优先用 workvault 的 `run --profile` 或 `compile`（模板渲染产出，
  不会触发框架写保护）；如必须直接 write_file：新文件/空文件可直接写；
  已存在的非空页面必须先 read_file 完整读取覆盖后再写（框架要求全量覆盖前先读全）。（什么时间写入了什么），与 LLM Wiki 实践的 log.md 对应

## query：基于 wiki 问答（来源纪律 + 可选归档）

```bash
node cli.js query --vault <vault目录> --question "问题" \
  --provider openai --api-base <API> --api-key <KEY> --model <模型> [--archive]
```

- 读 index → 定位相关页 → 读页 → 综合回答（标注来源/缺口）；`--archive` 把稳定新认知写回 wiki

## session / memory：会话记忆（核心通用能力）

```bash
# 会话开始：给 Agent 注入记忆上下文（概览/相关/今日日志/待确认）
node cli.js session start --vault <vault目录> [--focus "主题"]

# 会话结束：写今日日志 + 可选 auto-capture 提炼候选记忆到 .pending/
node cli.js session end --vault <vault目录> --summary "本次会话摘要" \
  --provider openai --api-base <API> --api-key <KEY> --model <模型> [--project p]

# 直接写记忆（手写纪律：无指纹的手写文件不会被覆盖）
node cli.js memory write --vault <vault目录> --type fact --title "标题" --description "一句话钩子" [--content "正文"]

node cli.js memory search --vault <vault目录> --query "关键词"
node cli.js memory capture --vault <vault目录> --text "会话记录" --provider echo  # 预览/写 .pending/
node cli.js memory pending --vault <vault目录>                                  # 列出挂起
node cli.js memory pending --vault <vault目录> --confirm <名称>                  # 确认入库
```

- 记忆类型：fact / preference / decision / finding / learning / reference
- 目录结构：`memory/{facts, preferences, decisions, findings, learnings, references}/` + `journals/` + `.pending/` + `index.md`（自动维护）
- 记忆是普通 Markdown，可手改、可 git 追踪（透明记忆）
- 提炼规范见 `templates/schemas/memory.AGENTS.md`

## lint：wiki 健康检查

```bash
node cli.js lint --vault <vault目录> [--wiki-dir wiki]
```

- 检查断链 / 孤立页 / index 一致性；另扫描 claims 台账（`.ledgers/claims.json`）中带 `conflict_with` 的记录，输出矛盾线索供人工核实

## 环境变量（可选）

- `WORK_VAULT_VAULT`：默认 vault 目录 —— **CLI/MCP/HTTP 全部生效**。优先级：`--vault` 参数 ＞ `WORK_VAULT_VAULT` ＞ 配置文件 ＞ **默认工作区 = 当前目录下的 `.workvault`**（零配置兜底：自动创建并提示；注意它跟随当前目录，每个目录一个知识库，要固定一处就设环境变量）。让 Agent 指令零路径：每台机器在环境变量里设一次即可
- `WORK_VAULT_API_BASE` / `WORK_VAULT_API_KEY` / `WORK_VAULT_MODEL`：LLM 默认配置（CLI/MCP/HTTP 都认；CLI 也可改用配置文件 provider 段或 --api-* 参数）
- 旧前缀 `WORK_OBSIDIAN_*` 仍兼容（迁移期）

## MCP（Agent 通信）

构建后 `node mcp.mjs`（`mcp.mjs` 与 `cli.js` 一样未随本仓库收录），配置到任意 MCP 客户端（Claude Desktop / Codex / Cursor / DSH）。
工具：run_notes、compile_wiki、query_wiki、session_start、session_end、
memory_write、memory_search、memory_list、memory_capture、memory_pending、lint_wiki。