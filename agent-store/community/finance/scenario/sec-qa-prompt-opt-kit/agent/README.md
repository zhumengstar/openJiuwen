# 证券 QA 提示词优化智能体

| 中文名称 | 证券 QA 提示词优化智能体 |
| ---- | --------------------- |
| 英文名称 | sec-qa-prompt-opt-kit-agent |

基于 badcase 回测的证券 QA 系统提示词优化引擎，完成「诊断 → 生成新提示词 → 回测验证 → 总结优化点」闭环，供 CLI 或 dryrun 后端调用。

## 基本功能

- `run_optimization(...)` 总入口：返回报告数据、优化点总结与 HTML 报告
- quick（单轮）与 deep（迭代闭环）两种优化模式
- OpenAI 兼容调用：`standard`（非流式）与 `reasoning`（流式，含 reasoning_content）
- 四维评估（准确性 / 合规性 / 完整性 / 逻辑性），达标阈值 0.80、最大轮次 5

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 证券 QA 提示词优化的文本处理引擎（非对话） |
| 触发方式 | CLI（`run_pipeline.py`）或 dryrun Flask 后端调用 |
| 输入 | 系统提示词、badcase 数据集、评估提示词、优化模式 |
| 输出 | `(report_data, optimization_summary, report_html)` |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/*.py` | 优化引擎、报告生成、LLM 配置、CLI 总控 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 暂无引用，优化/评估逻辑内聚于本目录 |
| 本目录引用声明 | 无 `*.ref.yaml` | 不引用 workshop 资产 |
| 验收 | `testcase/` | UT（纯函数）/ E2E（真实调用大模型） |

## 目录结构

```
agent/
├── README.md
├── __init__.py
├── engine.py          # 优化引擎（基线 → 建议 → 新提示词 → 回测 → 报告）
├── report_html.py     # 汇总 HTML 报告生成
├── llm_env.py         # 大模型配置读取
└── run_pipeline.py    # CLI 总控
```

## 快速开始

```bash
cd community/finance/scenario/sec-qa-prompt-opt-kit
pip install -r requirements.txt
cp .env.example .env       # 填写模型配置

# 命令行单轮优化
python agent/run_pipeline.py --prompt-file dataset/system_prompts.md --mode quick

# 命令行深度迭代
python agent/run_pipeline.py --prompt-file dataset/system_prompts.md --mode deep
```

## 配置与安全

- 禁止提交 API Key；仅使用根目录 `.env.example` 说明变量名，`.env` 已被 `.gitignore` 排除
- 示例 badcase 为演示合成数据，不含真实客户资产或敏感信息