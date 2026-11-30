# UT 单元测试用例

> 对应《金融中队代码入 openJiuwen 开源仓操作指导书 V4.0》第 5.4 节「本地自测试 / UT 测试」。

本目录收录**纯逻辑单元测试**——不依赖 Flask app、模型权重、样图、网络，可在任意开发机直接跑通。

## 用例清单

| 文件 | 覆盖的 FCC 修复 | 说明 |
|------|----------------|------|
| `test_soft_delete_ut.py` | `eval_dataset_manager` 硬删→软删除 | `delete_dataset`/`delete_case` 移入 `.trash/` 回收站，非 `shutil.rmtree`/`os.remove` |
| `test_hf_model_placeholder_ut.py` | HF 真实用户名脱敏 | `DEFAULT_SETTINGS.hf_detector_models` 全占位符；`routing_strategies.yaml` 的 HF 模型键均为占位符格式 |
| `test_config_env_no_leak_ut.py` | config_manager env 注入泄漏 | `LLM_API_KEY` 环境变量注入后仅存内存，`save_settings` 不落盘 settings.json |

## 运行方式

```bash
# 从项目根目录（mantifake/）执行
python -m pytest testcase/ut/ -q -p no:cacheprovider

# 单个用例
python -m pytest testcase/ut/test_soft_delete_ut.py -q
```

## 通过标准

全部用例 PASS。预期输出示例：

```
testcase/ut/test_soft_delete_ut.py ...                                  [ 33%]
testcase/ut/test_hf_model_placeholder_ut.py ...                        [ 66%]
testcase/ut/test_config_env_no_leak_ut.py ..                            [100%]
8 passed
```
