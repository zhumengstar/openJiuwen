# Blacklions · Jiuwen Research Swarm 科研 Agent

项目仓库：[blacklions-research-swarm](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm)。

Jiuwen Research Swarm 是 Blacklions 团队面向 Agent 记忆与上下文工程的科研论文生成系统，也是 2026 CCF BDCI「基于 JiuwenSwarm 的 Agent 科研论文自动生成」参赛项目。

工程基于 openJiuwen / JiuwenSwarm，通过 SwarmFlow 编排文献调研、假设生成、创新性筛选、实验规划、实验执行、完整性验证、论文写作、内部评审与修订。实验通过本地子进程执行，指标经工件哈希和解析结果复核后进入论文，形成从实验命令到论文数字的可追溯链路。

参赛论文：[BudgetMem: Utility-Aware Memory Selection for Long-Horizon Agents under Fixed Context Budgets](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/paper/paper.pdf)。论文提出固定上下文预算下的记忆选择方法，方法实现、基线与实验脚本位于 `code/jiuwenswarm/budgetmem/`。

## 整体方案与架构

![Jiuwen Research Swarm 整体架构](https://raw.atomgit.com/gcw_KAuIMAW8/blacklions-research-swarm/raw/main/docs/architecture.png)

[查看可缩放的 SVG 架构图](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/architecture.svg)。

[在项目仓库中打开 PNG 架构图](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/architecture.png)。

### 核心功能

系统由科研流程、实验完整性机制和论文产出工具组成：

- **科研流程**：文献调研 → 研究假设 → 创新性筛选 → 实验规划 → 执行 → 验证 → 写作 → 评审 → 修订。文献调研与评审采用并行 worker，修订按问题类型返回写作或实验规划，并限制重试与修订次数。
- **实验完整性**：记录实验声明、运行状态、环境指纹、工件 SHA-256 和指标解析位置；写作前重新校验工件与指标，保留失败实验记录。
- **论文与资源报告**：以已验证指标构建表格，审计论文中的数字与引用，输出草稿、内部评审结果和资源使用报告。

SwarmFlow 提供编排能力，`TeamWorkerBackend` 将各阶段任务交给 openJiuwen DeepAgent worker 执行。工作流、实验工具和写作工具通过结构化数据契约衔接。

## 工程组成

| 目录 | 内容 |
| --- | --- |
| `code/jiuwenswarm/research_workflow/` | 九阶段 SwarmFlow 工作流、结构化契约、启动入口 |
| `code/jiuwenswarm/research_integrity/` | experiment → run → artifact → metric 血缘和重新校验 |
| `code/jiuwenswarm/budgetmem/` | 记忆选择方法、基线、合成矩阵与 HotpotQA 实验代码 |
| `code/jiuwenswarm/paper_writer/` | 只接受已验证指标的表格、声明审计、论文导出工具 |
| `code/jiuwenswarm/resource_report/` | 模型用量、实验执行与失败记录的资源报告 |
| `code/jiuwenswarm/reproduction/` | 复现材料打包及工件一致性检查 |
| `code/` 其他目录 | 固定版本的上游框架、资源和测试；保留上游许可与署名 |
| `docs/` | 系统架构、模块调用、实验复现和测试说明 |
| `paper/` | 最终参赛论文 PDF、LaTeX 源码、参考文献及论文检查报告 |
| `run_agent.py` | 环境检查、离线演示和模型运行的统一入口 |

详细设计见 [系统架构](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/architecture.md)、[模块调用关系](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/module_call.md) 和 [实验完整性机制](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/experiment_integrity.md)。

### 项目结构

```text
blacklions-research-swarm/
├── README.md                     # 工程介绍与运行说明
├── metadata.json                 # 项目信息
├── run_agent.py                  # check / demo / run
├── requirements-research.txt     # 科研流程与测试依赖
├── requirements-experiments.txt  # HotpotQA 等实验依赖
├── code/jiuwenswarm/
│   ├── research_workflow/        # 九阶段科研编排
│   ├── research_integrity/       # 实验与指标血缘
│   ├── budgetmem/                # 方法、基线与实验
│   ├── paper_writer/             # 写作、审计与导出
│   ├── resource_report/          # 用量与失败记录
│   └── reproduction/             # 复现材料打包
├── docs/                         # 架构图、设计与复现说明
├── paper/                        # 最终论文与 LaTeX 源码
└── scripts/                      # 数据准备与架构图生成
```

## 快速上手

需要 Python 3.11–3.13、Git 和 Git LFS。先克隆个人项目仓库，再从工程根目录执行安装命令。Windows PowerShell 示例：

```powershell
git lfs install
git clone --config core.longpaths=true https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm.git
cd blacklions-research-swarm
python -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -r requirements-research.txt
python -m pip install -e ./code --no-deps
python run_agent.py check
```

macOS/Linux 使用 `source .venv/bin/activate` 激活虚拟环境。项目依赖 [openJiuwen agent-core](https://gitcode.com/openJiuwen/agent-core)，`requirements-research.txt` 将 SDK 固定到提交 `691347b97ef5089a0b0caf7861c98cb9ad35aa2b`。

先通过 requirements 安装科研流程所需依赖，再用 `--no-deps` 安装 `code/` 中的框架源码。Web 服务、消息渠道等框架扩展的依赖定义见 `code/pyproject.toml`。

## 使用方式：离线演示

```powershell
python run_agent.py demo --scenario both --output-dir artifacts/demo-01
```

两个场景均执行真实实验子进程、生成文件并重新验证 SHA-256：

- `revision`：评审要求补充实验后返回规划，六次实验运行，第二轮评审接受。
- `bounded_failure`：失败实验最多重试两次，总共三次尝试，停止写作并保留失败和资源记录。

演示的语言模型节点使用 `MockBackend` 固定响应，无需 API 密钥。实验执行与工件校验仍通过实际子进程和文件完成，便于查看修订、重试和失败处理过程。各场景输出 `run_summary.json`、`manifest/` 和 `resource_report.md`。

每次指定新的输出目录，避免覆盖此前的实验记录。

## 使用方式：配置模型并运行

参考 [环境变量示例](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/.env.example)，在当前 shell 中设置以下变量；程序从环境变量读取配置：

| 变量 | 含义 |
| --- | --- |
| `RESEARCH_API_BASE` | OpenAI 兼容模型服务的接口地址 |
| `RESEARCH_API_KEY` | 模型服务密钥 |
| `RESEARCH_MODEL` | 服务支持的模型名称 |

```powershell
$env:RESEARCH_API_BASE='https://你的兼容接口/v1'
$env:RESEARCH_API_KEY='填写自己的密钥'
$env:RESEARCH_MODEL='填写接口支持的模型名'
python run_agent.py check
python run_agent.py run --topic '固定上下文预算下的 Agent 记忆选择' --project-root ./code --output-dir artifacts/live-01 --max-tokens 50000
```

`--topic` 指定研究主题，`--project-root` 指向实验工程，`--output-dir` 指定本次运行目录，`--max-tokens` 设置模型 Token 预算。worker 可使用文件、命令执行和网页搜索/读取工具，检查工程、实现实验并提交结构化结果。

主要输出如下：

| 文件或目录 | 内容 |
| --- | --- |
| `result.json` | 工作流状态、指标、评审与修订结果 |
| `paper.json`、`paper.md` | 结构化论文草稿与 Markdown 版本 |
| `journal.json` | 工作流执行记录 |
| `manifest/` | 实验声明、运行记录、工件与指标血缘 |
| `resource_report.md` | 模型用量、实验执行与重试情况 |

内部评审用于驱动修订流程。论文表格、声明审计和 LaTeX 导出工具位于 `paper_writer` 模块。

## 实验与数据

合成矩阵无需模型 API 或外部数据，在工程根目录运行：

```powershell
python -m jiuwenswarm.budgetmem.run_matrix --output-dir artifacts/budgetmem-matrix
```

HotpotQA 与稠密检索实验需要额外依赖：

```powershell
python -m pip install -r requirements-experiments.txt
python scripts/prepare_hotpotqa.py
# 若无法直连，可显式选择镜像；内容仍必须通过同一个哈希校验
python scripts/prepare_hotpotqa.py --endpoint https://hf-mirror.com
```

数据获取脚本下载固定版本的 HotpotQA，并校验 SHA-256。数据来源、配置和许可见 [数据与实验复现](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/%E6%95%B0%E6%8D%AE%E4%B8%8E%E5%AE%9E%E9%AA%8C%E5%A4%8D%E7%8E%B0.md)。P1/P2/P3 的实验命令见 [复现指南](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/reproduction.md) 与 `code/docs/research_swarm/` 的实验协议。稠密实验首次运行时下载协议指定的模型权重；阅读器实验按对应脚本配置模型服务。

## 论文与设计文档

- [最终参赛论文 PDF](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/paper/paper.pdf)
- [论文 LaTeX 源码](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/paper/paper.tex) 与 [参考文献](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/paper/references.bib)
- [系统架构](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/architecture.md) 与 [模块调用关系](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/module_call.md)
- [方案设计](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/innovation.md) 与 [实验复现指南](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/reproduction.md)

## 测试

在 `code/` 下运行科研模块测试：

```powershell
python -m pytest tests/unit_tests/budgetmem tests/unit_tests/paper_writer tests/unit_tests/reproduction tests/unit_tests/research_integrity tests/unit_tests/research_workflow tests/unit_tests/resource_report -o addopts= -q
```

测试覆盖记忆选择、实验血缘、工件校验、写作审计、流程修订、资源统计和复现打包。`test_cli.py` 使用本地 HTTP 固定响应服务验证 SDK worker 与结构化工具调用。测试范围及结果见 [测试说明](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/docs/validation.md)。

## 贡献与许可

代码采用 Apache-2.0，保留上游版权与 [第三方声明](https://gitcode.com/gcw_KAuIMAW8/blacklions-research-swarm/blob/main/OPEN_SOURCE_SOFTWARE_NOTICE.md)。HotpotQA 数据和第三方模型各自适用其许可。

相关框架贡献：[实验完整性 !6098](https://gitcode.com/openJiuwen/jiuwenswarm/pull/6098/)、[可复现实验 Skill !7299](https://gitcode.com/openJiuwen/jiuwenswarm/pull/7299/)。

欢迎通过 issue 或 PR 交流和改进工程。报告问题时请提供运行环境、复现步骤和相关日志，提交代码时附上对应测试结果。
