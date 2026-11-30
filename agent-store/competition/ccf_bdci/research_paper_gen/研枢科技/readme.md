<h1 align="center" style="margin: 0 0 4px; padding:0; line-height:1.1; color: #1f4fd6;">
  SciAnchor
</h1>

<p align="center" style="margin-top: 0;">
  <b>可靠的长程科研 Agent —— JiuwenSwarm 编排 · 关卡逐级推进 · 结果数字可追溯</b>
</p>

<p align="center">
  <a href="#-项目简介">项目简介</a> •
  <a href="#-核心功能">核心功能</a> •
  <a href="#-使用方式">使用方式</a> •
  <a href="#-架构详解">架构详解</a> •
  <a href="#-快速上手">快速上手</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/python-3.11+-blue.svg" alt="Python">
  <img src="https://img.shields.io/badge/framework-JiuwenSwarm-orange.svg" alt="JiuwenSwarm">
  <img src="https://img.shields.io/badge/CCF%20BDCI%202026-%E4%B8%80%E7%AD%89%E5%A5%96-red.svg" alt="CCF BDCI 2026">
  <img src="https://img.shields.io/badge/license-Apache--2.0%20%7C%20AGPL--3.0-blue.svg" alt="License">
</p>

---

## 💡 项目简介

SciAnchor 是研枢科技团队在 2026 年第十四届 CCF 大数据与计算智能大赛（CCF BDCI）华为 openJiuwen 赛题「基于 JiuwenSwarm 的 Agent 科研论文自动生成」中的**一等奖**作品（1,447 名选手、325 份作品中排名第一）。

一个科研任务约 1 小时、数百次模型调用，任何一步出错都会沿链条传到论文里。SciAnchor 把可靠性做进系统：

- **编排与能力分离**：JiuwenSwarm 负责多角色编排，科研能力层（Research Harness）负责文献、证据、实验与写作，两者只经一个白名单接口相连；
- **状态存放于模型上下文之外**：阶段、产物、检查点与用量只追加写盘，进程中断后从最近通过的阶段续跑；
- **关卡逐级推进**：每个阶段有必交产物和关卡，未通过即回退上游重做，缺产物或超预算直接拒绝推进。

| 成绩 | |
|---|---|
| 📄 Stanford Agentic Reviewer | 参赛论文 **7.3 / 10**，推荐接收（ICLR 录用线 5.39，FARS 百篇均分 5.05） |
| ⏱️ 一次启动 | 64 分钟产出 35 页 ICLR 模板论文（8 张数据图、14 张表），561 次模型调用 0 失败，手改 TeX 0 处 |
| 🔁 可复核 | 一条命令免模型重跑，论文全部结果数字与随包产物逐字节一致 |

参赛论文：[*SciRigorBench: Provable and Automated Evaluation of Long-Horizon Research Agents via Hierarchical Sequential Testing*](paper.pdf)（35 页，ICLR 模板，全文由本系统一次运行生成）。

## ✨ 核心功能

### 1️⃣ 多角色科研团队
协调者按阶段规则派发任务、登记产物、申请推进，自身不产出研究内容；文献员、分析员、实验员、撰稿人、审稿人各司其职，每个角色是一个 JiuwenSwarm DeepAgent。审稿人使用异源模型，只看冻结稿。角色经 `research_platform_call` 调用科研工具，越权调用在执行前即被拒绝。

### 2️⃣ 交付门与过程检查（rail）
- **过程检查**：每次模型调用前后检查引用、数字与用量，发现问题提示写作者修正，不中断运行；
- **交付门**：逐节核对数字来源、引用键、DOI 真实性、子图与残留文字，不合格即拒绝交付。

### 3️⃣ 结果数字可追溯
正文结果数字只经 LaTeX 宏打印，每个宏登记到生成它的脚本与实验记录；参赛论文的审计器先通过统计认证（随机植入缺陷 20/20 检出，误指控上界 0.081）才允许交付。

### 4️⃣ 范文锚定写作与跨学科
写作前检索同类已发表的开放获取论文，提炼各节的角色与写作动作，按形式类比规划本文。`--discipline` 选择学科写作规范与图样式（计算机会议、Nature 系期刊、社科人文、生物医学四套）。

### 5️⃣ 润色不变量门控
逐节润色前后比对宏、引用、交叉引用、图表、环境、正文数字与篇幅，内容有变动的节保留原文。

### 6️⃣ 成本可控、可复现
逐次模型调用记入账本（token、耗时、阶段）；写作应答按提示词缓存，重跑未改动章节不再调用模型；十个流水线阶段中四个不调用模型。

## 🔧 使用方式

一次运行从一个研究题目出发，产出一篇经过核对与审稿修订的 PDF。按输入分两条路径：

| 路径 | 输入 | 证据来源 | 阶段 |
|---|---|---|---|
| brief 路径 | `--topic` + `--brief` 研究简报 + `data/` | 在植入数据上实际运行审计实验 | experiment → analysis → figures → write → verify → review → revise → polish → compile |
| topic 路径 | 只给 `--topic` | 检索 arXiv 并筛选的文献语料 | literature → write → verify → review → revise → polish → compile |

- 参赛论文走 brief 路径；topic 路径用于任意新题目（跨主题泛化）。
- 每个阶段只读更早阶段写在 `--output` 下的文件，任一阶段可单独重跑，例如 `--stages figures,compile`。
- 团队编排路径：`code/run_scianchor_team.py serve` 带科研平台配置启动 JiuwenSwarm，`ask` 把研究题目交给六角色团队。

## 🏗️ 架构详解

### 系统架构

![系统架构](img_1.png)

五层结构：①任务接入 → ②编排层（JiuwenSwarm：协调者 + 五个执行角色，底座为 DeepAgent、Skill 与经验库，rail 做过程检查）→ 唯一接口 `research_platform_catalog()` / `research_platform_call(name, args)` → ③能力层（Research Harness，以 Skill + MCP 形式提供）→ ④执行后端（模型 API、学术检索源、Python 实验沙箱、LaTeX 编译）；⑤状态层贯穿全程，存于模型上下文之外。

### 阶段与关卡

![阶段与关卡](img_2.png)

六个阶段逐关推进：问题界定 → 文献检索 → 证据梳理与空白识别 → 方案论证与实验设计 → 实验执行与结果核验 → 论文写作与科研绘图。关卡未过即回退上游阶段重做；默认全自动，研究者可在启动和完稿两处提意见，意见按对象回流，只重做受影响的产物。

### 项目结构

完整代码：<https://github.com/Biajin-PKU/jiuwenswarm/tree/ccf-bdci-2026-yanshutech>

```
├── README.md
├── 提交说明.md                 # 按评分维度的材料索引、论文与流水线详解
├── paper/paper.pdf            # 参赛论文（35 页，ICLR 模板）
├── code/
│   ├── main.py                # 论文流水线入口
│   ├── README.md              # 安装、模型配置、运行、测试
│   ├── jiuwenswarm/           # 相对 JiuwenSwarm 上游 8aa41f95 改动或新增的文件，含 17 个 skill
│   │   └── jiuwenswarm/agents/harness/
│   │       ├── common/research/   # 流水线各阶段：literature / rigor_experiment / rigor_figures / paper_writer …
│   │       └── team/rails/        # GovernanceReviewRail、RigorAuditRail、UsageLedgerRail 与交付门
│   ├── scianchor/             # 科研能力层 Research Harness 源码
│   ├── run_scianchor_team.py  # 团队编排路径启动入口
│   ├── check_scianchor_orchestration.py  # 编排路径调度检查，不调用模型
│   └── discriminator_training/
├── data/                      # brief 路径输入：研究简报、植入稿件、参考文献
├── output/                    # 参赛论文运行与跨学科运行的全部产物
├── logs/                      # 运行摘要 run.json 与逐次调用账本 calls.jsonl
├── docs/                      # 架构、模块调用、创新点、科研平台集成
├── contribution/              # 上游 PR 补丁与 CI 记录
├── reproduce_check.sh         # 一键核对，不调用模型
├── recount_usage.py           # 从逐次调用记录重算模型用量
└── SHA256SUMS                 # output/、logs/、paper/ 文件哈希
```

## 🚀 快速上手

### 环境要求
- Python 3.11+，[uv](https://docs.astral.sh/uv/)
- [tectonic](https://tectonic-typesetting.github.io)（LaTeX 编译，macOS 可 `brew install tectonic`）
- 一个 OpenAI 兼容的模型接口
- 无需本地 GPU

### 1) 获取代码

```bash
git clone -b ccf-bdci-2026-yanshutech https://github.com/Biajin-PKU/jiuwenswarm.git yanshutech
cd yanshutech
```

### 2) 一键核对（不调用模型）

```bash
bash reproduce_check.sh
```

脚本依次执行：核对产物哈希 → 从调用账本重算用量 → 取 JiuwenSwarm 上游 `8aa41f95` 到 `jw/` 并覆盖本作品改动 → `uv sync` 安装依赖 → 随包测试 → 交付门自检 → 审计器认证 → 免模型重跑 analysis、figures、compile → 与随包论文逐字节比对。每步的命令、耗时与退出码写入 `logs/reproduce/`。

跳过核对、直接安装：

```bash
git clone https://atomgit.com/openJiuwen/jiuwenswarm.git jw
git -C jw checkout 8aa41f95
cp -R code/jiuwenswarm/. jw/
(cd jw && uv sync --extra research --group test)
```

### 3) 配置模型

```bash
export LLM_BASE_URL=https://host/v1   # OpenAI 兼容接口
export LLM_API_KEY=...
export LLM_MODEL=...
export LLM_REASONING_EFFORT=low       # 可选
export LLM_MAX_CONCURRENCY=6          # 可选，默认 8
```

### 4) 运行

```bash
# brief 路径：复现参赛论文
jw/.venv/bin/python code/main.py \
    --topic "SciRigorBench: provable automated evaluation of long-horizon research agents" \
    --brief data/brief_scirigorbench.md --output reproduced/scirigorbench

# topic 路径：任意新题目
jw/.venv/bin/python code/main.py \
    --topic "<研究题目>" --discipline "<学科，可选>" --output reproduced/<name>
```

成稿位于 `<output>/paper/main.pdf`，运行摘要与逐次调用账本位于 `<output>/logs/`。参赛论文一次运行约 64 分钟、1,223 万 token。

### 5) 单独运行测试

```bash
cd jw
.venv/bin/python -m pytest -q --no-cov -p no:cacheprovider $(cd ../code/jiuwenswarm && find tests -name 'test_*.py')
.venv/bin/python scripts/review_workflow.py   # 交付门自检，退出码 0 为通过
```

## 🔗 相关链接

- 完整代码：<https://github.com/Biajin-PKU/jiuwenswarm/tree/ccf-bdci-2026-yanshutech>
- 对 JiuwenSwarm 的贡献：[!7499 Research governance rails and framework reliability fixes](https://gitcode.com/openJiuwen/jiuwenswarm/merge_requests/7499)、[!7810 Research paper pipeline](https://gitcode.com/openJiuwen/jiuwenswarm/merge_requests/7810)

## 📄 许可

- `code/scianchor/`：GNU AGPL-3.0
- 其余内容（含基于 JiuwenSwarm 的改动）：Apache-2.0
