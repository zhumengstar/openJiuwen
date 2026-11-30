# Helix —— 组织化自演进的科研论文生成系统

<p align="center">
  <b>🧬 执行—观察—进化 三环组织 · 机械门控（fail-closed）· 证据可回查</b>
</p>

<p align="center">
  <a href="#-项目简介">项目简介</a> •
  <a href="#-核心能力">核心能力</a> •
  <a href="#-系统架构">系统架构</a> •
  <a href="#-项目结构">项目结构</a> •
  <a href="#-快速上手">快速上手</a> •
  <a href="#-成绩与证据">成绩与证据</a>
</p>

---

## 💡 项目简介

**项目地址（完整代码）**：<https://gitcode.com/hzwjy/helix> —— 本条目对应的代码快照为 `2ff3ae6`（2026-11-25）

**Helix** 是把「科研论文自动生成」当作**组织问题**而不是提示词问题来解的系统：在
[openJiuwen / JiuwenSwarm](https://atomgit.com/openJiuwen/jiuwenswarm) 之上搭一个
**执行（Worker）—观察（Supervisor）—进化（Upgrader）** 的三环组织，配一套 fail-closed 的机械门控，
让"论文能不能提交"由**证据**而不是模型自述决定。

- **赛题**：CCF BDCI 2026 · 1167【华为 openJiuwen】基于 JiuwenSwarm 的 Agent 科研论文自动生成
- **参赛队**：toagi（**三等奖**，获奖名单见本仓 `competition/ccf_bdci/research_paper_gen/README.md`）
- **评测**：Stanford Agentic Reviewer —— 复现稿 **6.4 / 10**、初赛最终稿 **7.1 / 10**
- **规模**：组织运行时 30 个模块、工具链 161 个脚本、12 个契约 skill、4 个治理护栏
- **资源**：无 GPU、无本地模型；唯一显著开销是 LLM token（全部经本地计量关口）

> 🎯 **一句话**：给一个方向，组织自己跑「调研 → 设计 → 预注册 → 实验 → 写作 → 内部评审 → 门控 → 提交」，
> 每一篇产出都带着可回查的证据链；任一硬门为红，稿件不允许提交。

---

## ✨ 核心能力

### 1️⃣ 三环组织：把"自我反思"拆成三个独立角色

单 agent 自我反思有三个结构性缺陷——反思偏见累积、机制缺陷自己发现不了、执行/观察无法并行。
Helix 把它们拆成三个专职角色：**Worker 执行**、**Supervisor 观察判定**、**Upgrader 机制迭代**；
外环是**超级监督者**，负责审批、配额与线际进化评审。

### 2️⃣ 硬门控：论文出厂前的机械检验

| 门 | 检查内容 | 失败后果 |
|---|---|---|
| 形状门 | 结构 / 篇幅 / 引用完整性 | 不得提交 |
| 内容门 | 评审意见与正文**逐条**对照（addressed / open） | open 项需人工署名授权 |
| 提交前门 | 基线分数 / 回归 / 页数 | 不得提交 |
| 判定件 | 产出 `decision=submit` | 无判定件不得提交 |

门控结果**按稿件 sha256 绑定**：改一个字，之前的门控全部作废，必须重跑。

### 3️⃣ 治理护栏：四道 fail-closed 的硬约束

- `self-check`：数值声明、引用完整性、结构判据；
- `budget-guard`：无批准或批准额度不足 ⇒ **拒绝开跑**；
- `token-meter`：逐请求计量并归因到线/会话；
- `state-digest`：状态摘要绑定，改版即作废。

### 4️⃣ 五条研究线并行 + 事件流耦合

`self-evolution` / `governance` / `observability` / `external` / `helix`，每条线独立蓝图、
预算与产物，通过 **append-only 事件流**耦合；线间隔离由路径权威保证。

### 5️⃣ 证据链：主张可回查

事件流（`events/*.jsonl`）、判定件（`decisions/*.json`）、预算账本（`proxy_usage.jsonl`，
每请求一行）、实验计量（`probes/*/metrics.json`）共同构成"归档即证据"，资源报告与论文数字均可复算。

---

## 🏗️ 系统架构

<p align="center">
  <img src="architecture.png" alt="Helix 系统架构" width="1000">
</p>

矢量版见 [`architecture.svg`](architecture.svg)（可编辑、可缩放）。

**数据流一句话**：任务书 + 预算批准 → Worker 在 JiuwenSwarm 团队会话里执行 → Supervisor 观察判定 →
Upgrader 把机制缺陷变成迭代任务 → 门控链逐项检验 → 通过后才允许提交评测；全过程的事件、判定与用量
都落进证据目录。

**与 openJiuwen 的关系**：本项目不是"调用 openJiuwen 的 API"，而是**修改框架源码**——
`code/jiuwenswarm/` 是上游基线 `cda5235e` 的变体快照，叠加本队 9 个补丁
（rail 注册、团队扩展 rails、MCP 下传、`--dotenv` 生效、工具幂等 rail、LLM 花费归因等），
另有 1 个 agent-core 补丁（LLM 流超时挂起）。详见代码仓 `code/jiuwenswarm/MODIFICATIONS.md`。

---

## 📁 项目结构

```
helix/                          # 代码仓：https://gitcode.com/hzwjy/helix
├── code/
│   ├── main.py                 # 组织入口：guard / supervisor / upgrader
│   ├── config/llm.env.example  # 统一 LLM 注入模板（唯一替换点）
│   ├── smoke_test.py           # 5 项确定性冒烟（无需 key、不联网）
│   ├── jiuwenswarm/            # 上游框架变体快照（基线 + 9 补丁）
│   ├── organization/           # 组织运行时：30 个模块（三环 / 线 / 账本 / 判定 / 验收）
│   ├── paper-gen-skill/        # 12 个契约 skill（worker-task / gate-eval / review-consume …）
│   ├── rails/                  # 4 个治理护栏
│   └── scripts/                # 161 个脚本（编排 / 门控 / 编译 / 计量 / 审计）
├── paper/                      # 两篇论文（PDF + TeX/Markdown 源 + references.bib）
├── docs/                       # 架构 / 模块调用 / 创新点 / MR 详情 / 复现 runbook
├── patches/                    # 10 个上游 patch（含应用顺序与验证记录）
├── framework_contribution.md   # 对 openJiuwen 的贡献汇总 + PR 链接
└── resource_report.md          # token / 时长 / 算力拆解
```

本目录（agent-store 索引）只放介绍与论文；**完整代码在个人仓**，避免把整棵上游框架树塞进索引仓。

---

## 🚀 快速上手

### 1) 环境

- Python **3.11**（本机验证 3.11.14）；包管理用 [uv](https://docs.astral.sh/uv/)
- 一个统一 LLM 的 API key（OpenAI 兼容接口即可）
- 论文编译需要 LaTeX 引擎 [tectonic](https://github.com/tectonic-typesetting/tectonic)（可选）

```bash
git clone https://gitcode.com/hzwjy/helix.git
cd helix/code
uv sync --locked                     # 脚本面依赖
cd jiuwenswarm && uv sync --locked   # 框架面依赖（283 个包）
cd ..
```

> `jiuwenswarm` / `openjiuwen` **不从 PyPI 装**：框架就是仓内这份源码（基线 + 补丁），
> `uv.lock` 把 `openjiuwen` 钉在固定 commit。

### 2) 配置（只改一个文件）

```bash
cp config/llm.env.example .jiuwenswarm-app.env
```

填三项：`MODEL_NAME`（模型名）、`BUDGET_PROXY_UPSTREAM`（上游 API base）、`API_KEY`（密钥，
只留在本机，建议 600 权限）。所有 LLM 调用经本地计量关口 `budget_proxy`（127.0.0.1:18099）转发，
换模型只换这两项，计量与门控口径不变。

### 3) 冒烟验证（不需要 key、不联网）

```bash
python3 smoke_test.py     # 期望 5/5：目录完整 / 模块可导入 / 账本守恒 / 事件流幂等 / 验收链拦截
```

### 4) 跑起来

```bash
bash scripts/start_backend.sh            # 起网关与 agentserver

python3 scripts/start_supervisor.py \    # 启动监督者，开一条线
    --topic "工具返回损坏下的声明式自检与执行式校验" \
    --direction "复现声明式输出契约对工具返回损坏下条件恢复率的因果效应……" \
    --budget 300000000 --line-id repro-1

.venv/bin/python scripts/monitor_watch.py --line-id repro-1   # 盯梢（0 token）
```

产物落在 `output/`（论文与门控记录）与 `logs/`（run.json / calls.jsonl）；证据落在 `runs/`。

### 5) 提交前门控（论文出厂检验）

```bash
python3 scripts/paper_shape_gate.py        # 结构 / 篇幅 / 引用完整性
python3 scripts/paper_content_gate.py      # 评审意见逐条对照
python3 scripts/paper_pre_submit_gate.py   # 基线分数 / 回归 / 页数
python3 scripts/submit_decision.py         # 生成 decision=submit 的判定件
```

---

## 🏆 成绩与证据

| 版本 | 日期 | Stanford Agentic Reviewer | PDF sha256 | 本目录 |
|---|---|---|---|---|
| 复现产出稿（主稿） | 2026-10-12 | **6.4 / 10** | `6be4e5be…` | [`paper.pdf`](paper.pdf) |
| 初赛最终稿 | 2026-10-09 | **7.1 / 10** | `a7f03422…` | [`paper-7.1.pdf`](paper-7.1.pdf) |

> **可复核性边界**：分数与日期属本队提交台账，评测平台的 Access Token 与评审页链接**不随仓**；
> 论文身份以各自的 sha256 为准。获奖事实的公开出处见 `competition/ccf_bdci/research_paper_gen/README.md`
> 的「奖项与获奖作品」表（由赛题方维护）与赛题页 <https://www.xir.cn/competition/1167>。

论文主题：**声明式输出契约的危害来自其判据而非形式**——在提示长度匹配的 2×2 分解下，
长度轴只移动 1–2 个百分点，内容轴移动 16–19 个百分点；跨两个模型家族复现，并给出"执行式校验器"基线
（比声明式契约高 17.5 个百分点，成本更低）。

---

## 🤝 对 openJiuwen 的贡献

10 个上游 PR（jiuwenswarm 9 个 + agent-core 1 个），明细见代码仓 `framework_contribution.md` 与 `docs/mr/`：

| 仓库 | 修复 / 能力 | PR | 状态（2026-11） |
|---|---|---|---|
| jiuwenswarm | `RailManager` 实例更换时清空已注册 rails | [!5501](https://gitcode.com/openJiuwen/jiuwenswarm/pull/5501) | open |
| jiuwenswarm | 团队成员装配扩展 rails：新实例 + enabled 判断 | [!5502](https://gitcode.com/openJiuwen/jiuwenswarm/pull/5502) | open |
| jiuwenswarm | 运行时注册的 MCP 服务器传播到子代理 spec | [!5503](https://gitcode.com/openJiuwen/jiuwenswarm/pull/5503) | open |
| jiuwenswarm | `--dotenv` 对运行时真正生效（项目级配置隔离） | [!7334](https://gitcode.com/openJiuwen/jiuwenswarm/pull/7334) | closed |
| jiuwenswarm | **新增**工具调用边界幂等 rail | [!7335](https://gitcode.com/openJiuwen/jiuwenswarm/pull/7335) | open |
| jiuwenswarm | **新增** LLM 花费按请求 / 会话归因 | [!7336](https://gitcode.com/openJiuwen/jiuwenswarm/pull/7336) | open |
| jiuwenswarm | `resolve_agent_workspace` 不再跟随 symlink | [!4398](https://gitcode.com/openJiuwen/jiuwenswarm/pull/4398) | open |
| jiuwenswarm | 测试固定 `git init` 默认分支（消除跨平台 flake） | [!4405](https://gitcode.com/openJiuwen/jiuwenswarm/pull/4405) | open |
| jiuwenswarm | 测试 teardown 关闭遗留事件循环 | [!4406](https://gitcode.com/openJiuwen/jiuwenswarm/pull/4406) | **merged** ✅ |
| **agent-core** | LLM 流超时不 await 被取消的任务（防挂起） | [!2539](https://gitcode.com/openJiuwen/agent-core/pull/2539) | closed |

另有 2 个面向 openJiuwen skill 生态的通用 skill：`paper-review-consume`、`review-wait-polling`。

---

## 📌 复现边界

代码仓里**没有**参赛期的运行产物，需要你自备或首次运行时生成：

| 未包含 | 说明 |
|---|---|
| `runs/`、`logs/`、`output/` | 参赛期五条线的事件流/账本/论文中间件；首次运行会自行生成 |
| `data/experiment-cache/` | 复现论文用的存量实验记录；重跑那次复现需自备 |
| 平台凭证 | 评测 Access Token、提交台账均不随仓 |

`code/tools/tectonic/` 只保留说明与 MIT 许可：**引擎二进制与 TeX 宏包缓存由使用者自备**
（二进制放 `bin/` 或进 `PATH`；首次编译由 tectonic 联网获取宏包）。

---

## 📄 许可

[Apache-2.0](https://gitcode.com/hzwjy/helix/blob/main/LICENSE)，与 openJiuwen Agent Store 主仓一致。
`code/jiuwenswarm/` 保留上游许可；论文使用 ICLR 2026 官方 LaTeX 模板（`code/templates/iclr2026/`，
未随附 `natbib.sty`/`fancyhdr.sty`，由 TeX Live 提供）。
