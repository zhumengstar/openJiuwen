# EG-SERS 科研论文 Agent · summer

EG-SERS 是 summer 队（364330）在 2026 CCF BDCI「基于 JiuwenSwarm 的 Agent 科研论文自动生成」赛题的作品。输入英文论文标题或研究方向，系统可完成选题评估、可执行实验、证据约束写作和交付检查，输出英文 LaTeX/PDF、实验制品和运行记录。

完整可运行工程和修改后的 JiuwenSwarm 源码发布在个人仓库。本条目对应 Git 标签 `v2.0.3`。 [源码仓库](https://gitcode.com/liujiahong-2026/eg-sers-paper-agent)

## 系统架构

![EG-SERS 架构图，主流程依次为选题调研、计划与实验、写作与评审、编译与检查、交付与记录，证据账本、预算与阶段检查点贯穿流程](https://raw.gitcode.com/liujiahong-2026/eg-sers-paper-agent/blobs/3affd857d4080ae947dec58980ee44635e907033/docs/architecture.png)

`main.py` 将标题或方向交给研究流程。Crossref、arXiv 提供学术来源，Tavily 提供应用线索。Leader 给出选题建议，Critic 根据同一批来源复核。证据和实验条件满足时，Planning 绑定实验合同，Experiment 运行登记脚本，Writer 根据证据账本写作，Critic 核对并反馈。Tectonic 编译后，程序检查引用、缺字、溢出和物理页数，再写入交付状态。 [设计与模块调用](https://gitcode.com/liujiahong-2026/eg-sers-paper-agent/blob/main/docs/architecture.md)

## 核心功能

- **先判断方向是否值得做。** 系统对照近期工作、研究缺口和实验可行性，给出继续、缩题、转向、补证据或停止的建议。可以用 `--assess-only` 只产出调研和决策记录。
- **论断绑定实验来源。** 登记指标、分母、随机种子和失败条件，记录实验结果与制品摘要。Writer 从获准使用的证据生成论断，便于核对论文数字。
- **评审驱动的有限修订。** Writer 按 Critic 的反馈修订，重新通过评审和编译检查。认证检查点支持从已经核验的阶段继续运行。
- **模型与预算集中管理。** 千问平台可用配置调用 DeepSeek Pro 或 Flash。自适应模式按目标页数和可比的完整历史记录分配资源，并在配置的 Token、调用次数、时长和费用上限内运行。

## 项目结构

以下路径位于个人源码仓库根目录。

```text
main.py                    一条命令入口
code/src/jiuwenswarm/      修改后的研究编排、模型适配及质量检查源码
code/reproduction_support/ 配置、预算、恢复和运行记录
code/scripts/              已登记的实验脚本
config/                    Pro/Flash 配置、公共实验注册与 ICLR 样式
data/README.md             公开实验输入、来源和获取方式
tests/、code/tests/         回归测试
tools/、docs/              包校验、运行指南和扩展说明
```

## 快速上手

以 Windows PowerShell 为例。安装 Git 和 Python 3.13，克隆本版并安装依赖。

```powershell
git clone --branch v2.0.3 --single-branch https://gitcode.com/liujiahong-2026/eg-sers-paper-agent.git
Set-Location eg-sers-paper-agent
py -3.13 -m venv .venv
$python = ".\.venv\Scripts\python.exe"
& $python -m pip install -r requirements.txt
& $python tools/verify_package.py
& $python main.py --direction "Evidence-preserving agent memory" --config config/qianwen_flash.json --budget-mode adaptive --max-pdf-pages 12 --plan-budget
```

预算预览可先查看 Token、调用次数和时长配置，用量为零。生成 PDF 时，将 Windows 版 Tectonic 0.16.9 放入 `tools/tectonic/tectonic.exe`。按下方示例在当前会话读入千问和 Tavily 凭据。初次编译需要联网获取 TeX 资源。 [Tectonic 发行页](https://github.com/tectonic-typesetting/tectonic/releases/tag/tectonic@0.16.9)

```powershell
$env:DASHSCOPE_API_KEY = [System.Net.NetworkCredential]::new("", (Read-Host "千问 API Key" -AsSecureString)).Password
$env:TAVILY_API_KEY = [System.Net.NetworkCredential]::new("", (Read-Host "Tavily API Key" -AsSecureString)).Password
& $python main.py --direction "Evidence-preserving agent memory" --config config/qianwen_flash.json --compiler tools/tectonic/tectonic.exe --run-id flash01
```

- **指定标题或方向。** `--title "英文标题"` 和 `--direction "英文方向"` 二选一。替换为 `config/qianwen_pro.json` 可以切换到 Pro。学术检索模式使用 `--assessment-scope academic`，只查询 Crossref 和 arXiv。完整配置和预检例子见 [复现指南](https://gitcode.com/liujiahong-2026/eg-sers-paper-agent/blob/main/docs/reproducibility.md)。
- **查看输出。** `output/flash01/logs/run.json` 记录状态、模型和用量。完整交付时，`status` 为 `completed`，`paper.role` 为 `accepted_candidate`，PDF 位于 `output/flash01/paper/paper.pdf`。选题阶段停止时，查看工作区的调研报告与审核理由。运行状态和预算参数见 [参数表](https://gitcode.com/liujiahong-2026/eg-sers-paper-agent/blob/main/docs/reproduction_parameters.md)。

## 赛事材料

- [summer 作品说明论文（PDF）](paper.pdf) · 介绍系统设计、实验结果、资源管理与可维护性。
- [summer 队答辩 PPT（PDF）](summer-defense.pdf)

作品说明论文和答辩中的 `--same-study` 对应赛事期间的输入。公开工程的快速上手使用标题或方向和随仓发布的实验登记。代码采用 Apache-2.0。 [源码许可证](https://gitcode.com/liujiahong-2026/eg-sers-paper-agent/blob/main/LICENSE)
