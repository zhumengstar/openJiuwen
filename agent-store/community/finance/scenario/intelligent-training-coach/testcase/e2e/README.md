# e2e — 智能陪练端到端验收（HTTP → Flask 后端）

每个用例覆盖一个核心业务场景（见 `cases_manifest.json`），编号 `test-case-001` ~ `test-case-009`。

## 用例清单

| 用例 | 模块 | 难度 | 场景 |
|------|------|------|------|
| 001 | 客户画像 | 简单 | CRUD 全流程 |
| 002 | 聊天记录保存 | 简单 | 全量保存 + 增量追加 |
| 003 | 聊天记录获取 | 简单 | 读取已保存记录 |
| 004 | AI对话 | 中等 | exam_chat 流式响应 |
| 005 | 话术推荐 | 中等 | recommend_chat SSE 流式 |
| 006 | 阶段点评 | 中等 | 异步轮询获取点评结果 |
| 007 | 配置管理 | 简单 | NLP/IAM 配置读取与保存 |
| 008 | 聊天分析保存 | 简单 | 分析结果保存到 history_chat |
| 009 | 知识文件管理 | 简单+ | 列表/内容/删除全流程 |

## 前置

```powershell
# 启动 Flask 服务
cd __YOUR_PATH__/intelligent-training-coach/dryrun
python web_app.py
```

每个用例目录含 `input.json`、`expected.json`、`test_case_*.py`。

## 运行

```powershell
pip install -r testcase/e2e/requirements-dev.txt

# 单个用例
pytest testcase/e2e/test-case-001 -v

# 全部用例
pytest testcase/e2e -v

# 生成 HTML 报告
python testcase/run_tests.py
```

未启动服务或服务不可达时，用例 **skip**。

## 断言策略

1. **HTTP 状态码**：检查 `status_code` 与 `expected.status_code` 一致
2. **响应字段**：逐字段比较 `expected.fields` 中的键值
3. **success 标志**：`response.success` 与期望一致
4. **流式接口**：检查 SSE 事件流中是否包含期望文本片段
5. **异步接口**：轮询状态接口直到完成，检查结果文件
6. **AI 依赖接口**：后端不可达时自动 skip，不计为失败
