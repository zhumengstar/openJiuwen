# 算法说明

## 总体流程

```
加载 badcase 与评估提示词
        │
        ▼
基线评估（优化前提示词，逐条生成优化建议）
        │
        ▼
综合优化建议 → 生成新系统提示词
        │
        ▼
回测（新提示词，逐条生成 + 四维评估）
        │
        ├─ quick：回测一次，直接输出报告
        │
        └─ deep：若四维通过率未达标，基于失败样本生成修复建议
                   → 再次综合生成新提示词 → 再次回测，直到达标或达最大轮次
        │
        ▼
生成优化点总结 + 汇总 HTML 报告
```

## 关键组件

- `engine.run_optimization(...)`：总入口，返回 `(report_data, optimization_summary, report_html)`。
- `call_api(prompt, model_type)`：OpenAI 兼容调用。`standard` 非流式（优化建议/综合提示词），
  `reasoning` 流式（生成 + 四维评估，可返回 reasoning_content）。
- `extract_parameters(...)`：从用户输入中提取 5 参数（startTime / question / answer / history / referList）。
- `evaluate_output(...)`：用 4 份评估提示词逐维度评估，合规性最多重试 3 次。
- `classify_eval_pass_fail(...)`：基于关键词粗分类评估结论为通过/不通过/未判定。
- `build_combined_iterative_report_html(...)`：复用 badcase 报告模板生成单文件 HTML。

## 进度分配（供前端进度条）

| 区间 | 阶段 |
|------|------|
| 0–2% | 加载数据 |
| 6–32% | 基线评估 |
| 34% | 生成优化建议 |
| 45–90% | 回测 / 迭代 |
| 92% | 生成优化点总结 |
| 98% | 生成报告 |
| 100% | 完成 |

## 阈值与迭代

- 四维通过率阈值默认 `0.80`（`PASS_RATE_THRESHOLD`）。
- 深度模式最大迭代轮次默认 `5`（`MAX_ITERATIONS`）。
- 达标判定：四维通过率均 ≥ 阈值（`_is_accepted`）。
