<h1 align="center" style="margin: 0 0 4px; padding:0; line-height:1.1;">IsMyGo</h1>

<p align="center" style="margin-top: 0;">
  <b>科研短论文自动生成 Agent —— 受控记忆实验 · 数字全溯源 · 零幻觉成稿</b>
</p>

<p align="center">
  <a href="#-项目简介">项目简介</a> •
  <a href="#-核心功能">核心功能</a> •
  <a href="#-使用方式">使用方式</a> •
  <a href="#-架构详解">架构详解</a> •
  <a href="#-项目结构">项目结构</a> •
  <a href="#-快速上手">快速上手</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/python-3.11-blue.svg" alt="Python">
  <img src="https://img.shields.io/badge/framework-OpenJiuwen-orange.svg" alt="OpenJiuwen">
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue.svg" alt="License">
  <img src="https://img.shields.io/badge/CCF%20BDCI-2026%20%E4%B8%89%E7%AD%89%E5%A5%96-red.svg" alt="CCF BDCI 2026">
</p>

---

## 💡 项目简介

- **项目地址（个人仓，完整代码）**：https://atomgit.com/gcw_sZpSWqT4/IsMyGo
- **赛题**：CCF BDCI 2026 · 华为 openJiuwen · 赛题三「基于 JiuwenSwarm 的 Agent 科研论文自动生成」
- **成绩**：三等奖（队伍 IsMyGo，队伍 ID 369459）

**IsMyGo** 是一套**两段式科研流水线**：把「做实验 → 写论文」拆成可以分别验证、且彼此用**逐题记录**强绑定的两段。

- **实验段**：在 **LongMemEval-S** 上对 **6 种记忆策略**（full-context / 滑窗 / BM25 检索 / recency 检索 / 压缩 / 分层）做**同 token 预算的受控对比**，覆盖 25 个配置格 × 500 题，产出 **12,500 条逐题记录**。
- **写作段**：论文里的每个数字都必须能回溯到这些逐题记录，表格与图全部由脚本编译，生成**零幻觉**成稿。

**产出论文**：*The Memory Trilemma Under a Fixed Token Budget: Accuracy, Cost, and Latency Trade-offs on LongMemEval-S*（ICLR 模板，正文 15 页 + 补充材料 3 页）。

**核心发现**：预算受限下不存在全能策略 —— 小预算下检索领先，分层策略随预算单调上升，压缩单独使用劣于 BM25；**瓶颈在读取侧而非检索排序**（重排器把离线 Recall@5 从 0.834 提到 0.954，在线准确率不变）。

**兼容性**：openJiuwen（JiuwenSwarm）`develop@3fea8d162` 基线，Apache-2.0。

---

## ✨ 核心功能

1. **同预算受控记忆实验**：6 种策略 × 25 个配置格 × 500 题，预算对齐后横向比较，避免"多给 token 就赢"的伪结论。
2. **数字纪律（唯一真相源）**：主网格 `results.jsonl`（21 格）+ `results_r8.jsonl` / `results_r9.jsonl`（4 格），主读者 deepseek-v4.1-flash 全量 12,500 条，副读者 mimo-v2.6-flash 2,520 条；论文数字只从这些记录取。
3. **零幻觉写作段**：章节骨架 → 数据对账 → 图表编译 → 成稿，任一环节失败即停止，不允许"自由发挥"补数字。
4. **paper_guard 护栏**：`HallucinationCheckRail`（数字回查落盘）与 `AcademicFormatRail`（章节与格式校验），作为 Rails 装在 openJiuwen 上，默认关闭、按需开启。
5. **可复现**：零 LLM 确定性路径约 10 秒可跑通；离线测试 69 passed / 1 skipped；数据集与模型走带 SHA256 校验的 fetch 脚本。
6. **openJiuwen 框架贡献**：10 文件 / +843 行，含 2 条 Rails、2 个 Toolkit 与装配改动，MR !5577。

---

## 🔧 使用方式

| 我想做什么 | 命令 |
|---|---|
| 验证环境（不调用任何 LLM） | `python code/main.py` |
| 跑离线测试套件 | `python -m pytest code/tests -q` |
| 完整复现（真实 LLM，两段式） | `python code/main.py --paper-run` |
| 只换模型 / 换预算档 | 改 `~/.jiuwenswarm/config/config.yaml` |
| 拉数据集 / 拉模型 | `python code/scripts/fetch_data.py --check`、`python code/scripts/fetch_models.py --check` |
| 按样例打包提交 | `python code/scripts/make_submission.py --name 队伍名` |

统一 LLM 配置只读一处：`~/.jiuwenswarm/config/config.yaml`（模板 `code/config/config.yaml.example`，密钥不入库）。

---

## 🏗️ 架构详解

![IsMyGo 系统架构](img_1.jpg)

### 三段数据流

1. **实验段**：`code/experiments/longmemeval/` 在 LongMemEval-S 上按配置格执行 6 种记忆策略，逐题记录题干、策略、记忆命中、答案与评分。
2. **逐题记录**：结果落盘为唯一真相源 —— `results.jsonl`（21 格）+ `results_r8/r9.jsonl`（4 格），共 25 格 × 500 = 12,500 条。
3. **写作段**：`code/paper_system/` 先做数据对账（数字 ↔ 逐题记录），再由 `code/charts_system/` 编译表格与图，最后产出正文与补充材料。
4. **护栏层**：`paper_guard` Rails 在成稿前后各拦一道 —— 数字回查与格式校验，任何不一致即报错而非静默通过。

### 框架层

底层是 openJiuwen / JiuwenSwarm：Swarm 编排、Rails 护栏装配、TOOL 注册（DeepSearch / MemoryEval）、子进程隔离（900s / 7200s）。IsMyGo 以"Rails + Toolkit"的方式接入，而不是改框架主链路。

---

## 📁 项目结构

```
IsMyGo/
├── readme.md                 # 本文件
├── metadata.json             # 作品元数据
├── img_1.jpg                 # 系统架构图
├── paper.pdf                 # 论文正文（15 页，ICLR 模板；可选交付项）
└── （完整工程见个人仓 https://atomgit.com/gcw_sZpSWqT4/IsMyGo）
    ├── code/
    │   ├── main.py                   # 唯一入口：确定性路径 / --paper-run 完整复现
    │   ├── experiments/longmemeval/  # 实验段：6 策略 × 25 配置格
    │   ├── paper_system/             # 写作段：章节生成与数据对账
    │   ├── charts_system/            # 图表编译（表格 / 图由脚本生成）
    │   ├── swarmflow/                # JiuwenSwarm 侧编排与 Rails 装配
    │   ├── skills/  tests/  scripts/  config/
    │   └── requirements.txt
    ├── data/                         # 数据说明（数据集按需 fetch，264.5 MiB 不入库）
    ├── output/                       # 运行产物：逐题记录、定稿源、补充材料
    ├── logs/                         # 产生论文结果那次运行的程序日志
    ├── docs/                         # 架构 / 模块调用 / 创新点
    ├── resource_report.md            # 资源消耗与运行对账
    └── framework_contribution.md     # openJiuwen 框架贡献说明（MR !5577）
```

---

## 🚀 快速上手

```bash
# 1. 取代码（个人仓，完整工程）
git clone https://atomgit.com/gcw_sZpSWqT4/IsMyGo.git
cd IsMyGo

# 2. 装依赖
pip install -r code/requirements.txt

# 3. 零 LLM 确定性路径（约 10 秒，不需要任何密钥）
python code/main.py

# 4. 离线测试（不访问网络）
python -m pytest code/tests -q          # 69 passed / 1 skipped

# 5. 按需取数据与模型（带 SHA256 校验、幂等）
python code/scripts/fetch_data.py --check    # LongMemEval-S
python code/scripts/fetch_models.py --check  # 三个 bge 模型（仅消融需要）

# 6. 完整复现（真实 LLM，两段式；先配好 ~/.jiuwenswarm/config/config.yaml）
python code/main.py --paper-run
```

> 数据集（264.5 MiB）与本地模型（约 1.6 GiB）**不随仓提交**，全部由 fetch 脚本按校验和拉取，保证仓库轻量且结果可验证。

---

## 📄 论文（可选交付）

- 本目录：`paper.pdf`（正文 15 页，ICLR 模板）
- 个人仓：`paper/paper.pdf`；补充材料 `output/final/supplementary.pdf`（3 页）

---

## 🧩 openJiuwen 框架贡献

- 基线：`develop@3fea8d162`（2026-10-10），改动 **10 文件 / +843 / −0**。
- 新增：`paper_guard` Rails（`HallucinationCheckRail`、`AcademicFormatRail`）、`DeepSearchToolkit`、`MemoryEvalToolkit`、`swarm/providers/research_tools.py`。
- 装配：`member_rails.py` / `registry.py` / `config_specs.py`，并在 `resources/config.yaml` 增加 `paper_guard:` / `research_tools:` 段（**默认 `enabled: false`**，不影响既有行为）。
- MR：`gitcode.com/openJiuwen/jiuwenswarm!5577`（配套 GitHub PR `openJiuwen-ai/jiuwenswarm#4185`）。

---

## 📜 许可与声明

本作品采用 **Apache License 2.0**。底层框架 openJiuwen / JiuwenSwarm 亦为 Apache-2.0，本目录**不重复分发框架源码**，需从上游仓库获取；框架改动以补丁与说明形式记录在个人仓 `framework_contribution.md` 与 `code/framework-contribution/` 中。
