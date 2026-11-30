# 测试说明

## 单元测试（testcase/ut/）

针对纯函数（无需调用大模型）编写，例如：

- `extract_parameters`：从用户输入提取 5 参数。
- `classify_eval_pass_fail`：评估结论关键词分类（pass/fail/unknown）。
- `_collect_dim_stats` / `_is_accepted`：四维通过率统计与达标判定。

```powershell
# 在项目根目录执行
python -m pytest testcase/ut/ -v
```

## 端到端测试（testcase/e2e/）

需配置大模型 `.env` 后运行，验证完整优化链路：

```powershell
python agent/run_pipeline.py --prompt-file dataset/system_prompts.md --mode quick
```

> 注意：e2e 会真实调用大模型，耗时较长并产生 API 费用，仅在需要时运行。