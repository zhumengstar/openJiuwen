# 企业贷后风险评估 — 可运行样板

| 中文名称 | 企业贷后风险评估可运行样板                    |
| ---- | -------------------------------- |
| 英文名称 | post-loan-risk-eval-agent-dryrun |

运行 `run_demo.py`，读取 `../dataset/` 下 5 个脱敏样例，调用 `../agent/core/engine.py` 完成评估，并在 `../dataset/` 生成 Markdown 评估报告。

> ⚠️ 样例数据均为脱敏虚构数据，仅用于学习、研究与演示，不可用于真实风控生产决策。

## 基本功能

- 一键运行 5 个脱敏样例（正常 / 关注 / 次级 / 可疑 / 损失）
- 生成评估报告到 `../dataset/*.report.md`
- 环境自检脚本 `check_env.ps1`（Windows）

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 风控 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) `post-loan-risk-eval-agent` |
| 依赖 Agent | `../agent/core/engine.py`（评估引擎） |

## 架构概览

```
run_demo.py（CLI 批量入口）
      │
      ├── 读取 ../dataset/ 下 5 个脱敏样例（demo_*.json）
      │
      ▼
../agent/core/engine.py（三层递进评估）
      │   Layer1 一票否决（硬止损）→ Layer2 多维打分（加权）→ Layer3 专家规则（弹性修正）
      │
      ├── ../mcp/external_data_mcp.py（外部数据，未配置时回退 mock）
      ├── ../mcp/internal_data_mcp.py（行内数据，未配置时回退 mock）
      │
      ▼
生成评估报告 → ../dataset/demo_*.report.md（含五级分类与违约风险结论）
```
## 快速开始

### 环境要求

- Python 3.9+
- `PyYAML`（`pip install -r ../requirements.txt`）

### 运行

```bash
# 在场景根目录执行
python dryrun/run_demo.py
```

### 验收

运行后终端应输出 5 个样例的文件名、最终评分、五级分类与违约风险判定，
并在 `dataset/` 目录生成 `demo_*.report.md` 报告文件。

## 目录说明

| 路径 | 说明 |
|------|------|
| `run_demo.py` | 批量运行样例并生成报告 |
| `check_env.ps1` | Windows 环境自检（Python / Git 可用性） |

## 配置与安全

- 敏感配置仅放 `.env`（参考 [`../.env.example`](../.env.example)），禁止提交密钥
- 样例数据全部脱敏，不涉及任何真实金融机构或企业

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| 评估引擎 | [`../agent/core/engine.py`](../agent/core/engine.py) |
| 脱敏样例 | [`../dataset/`](../dataset/) |

## 开源协议

本项目采用 [Apache License 2.0](../LICENSE)。
Copyright 2026 post-loan-risk-eval-agent contributors
