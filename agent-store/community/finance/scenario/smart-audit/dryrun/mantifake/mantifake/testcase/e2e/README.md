# E2E 端到端测试用例

> 对应《金融中队代码入 openJiuwen 开源仓操作指导书 V4.0》第 5.4 节「本地自测试 / E2E 测试」。

本目录收录**端到端测试**——通过 Flask `test_client` 在内存里起 app，覆盖 API 层行为，不依赖真实模型权重（权重缺失的检测器会 `bypassed`，不影响 API 路由与参数校验链路）。

## 用例清单

| 文件 | 覆盖的 FCC 修复 | 说明 |
|------|----------------|------|
| `test_path_security_e2e.py` | `/api/detect_by_path` 路径穿越防护 | `secure_filename` + `realpath` 边界校验：拒绝 `../`、绝对路径，缺参 400，合法但不存在 404 |

## 运行方式

```bash
# 从项目根目录（mantifake/）执行
python -m pytest testcase/e2e/ -q -p no:cacheprovider

# 单个用例
python -m pytest testcase/e2e/test_path_security_e2e.py -q
```

## 通过标准

全部用例 PASS。预期输出示例：

```
testcase/e2e/test_path_security_e2e.py ....                              [100%]
4 passed
```

## 补充：完整 E2E（需模型权重 + 起服务）

若需跑完整检测流程的 E2E（真实 `/api/detect` 跑通检测器），参考 `tests/test_api_judgement_e2e.py`（settings/scenario/detect 串并行分支）与 `scripts/tests/smoke_test*.py`（需 `test_images/` 样图 + `models_backup/` 权重）：

```bash
python -m pytest tests/test_api_judgement_e2e.py -q
```

> 注：`tests/test_pipeline_flow.py::test_parallel_record_has_judgement_mode` 与 `tests/test_eval_dataset_manager.py::test_add_case_and_update` 为**预存失败**（前者依赖 `/tmp/nonexistent.jpg`，后者 Windows 路径分隔符 `\` vs `/`），与本次 FCC 修复无关，已在父提交 `01680b8d` 验证同样失败。
