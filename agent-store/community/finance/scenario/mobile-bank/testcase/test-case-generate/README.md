# test-case-generate 测试套件

针对 `test-case-generate` 项目的单元测试与端到端测试。

## 目录结构

```
test-case-generate/
├── ut/
│   └── test_all.py       # 单元测试（不依赖外部服务）
├── e2e/
│   └── test_e2e.py       # 端到端测试（含 main.py 子进程）
├── run-ut.bat            # UT 批量执行
└── run-e2e.bat           # E2E 批量执行
```

## 执行方式

### 单元测试

```bash
cd /path/to/testcase\test-case-generate
run-ut.bat
```

或直接：

```bash
cd /path/to/testcase
python -m pytest test-case-generate\ut\test_all.py -v
```

### 端到端测试

```bash
cd /path/to/testcase\test-case-generate
run-e2e.bat
```

或直接：

```bash
cd /path/to/testcase
python -m pytest test-case-generate\e2e\test_e2e.py -v
```

## 测试覆盖

### UT（23 个）

| 模块 | 测试数 | 覆盖点 |
|---|---|---|
| Config | 3 | 默认加载、收付款数量分级、场景分布 |
| DataLoader | 3 | 规则文档、场景解析、按 ID 查询 |
| PayeePayerGenerator | 3 | 生成结构、同音字包含、拼音大写 |
| LLMClient | 2 | TrayBuiltinClient mock 兜底、generate_json |
| TestCaseGenerator | 5 | distribute_cases、mock 用例、同音字场景、generate_all |
| ExcelWriter | 2 | 表头与数据行、收付款列表 sheet |
| MessageGenerator | 4 | 意图识别、txType 001/002/003 |
| MessageExcelWriter | 1 | 文件落盘与表头 |

### E2E（8 个）

| 测试 | 验证内容 |
|---|---|
| test_main_generates_basic_excel | main.py 子进程生成基础用例 Excel |
| test_generate_from_input_classifies_transfer | 输入分类（transfer/wealth/balance） |
| test_generate_from_input_produces_dialogue | 对话流程生成 |
| test_generate_from_input_writes_excel | 输入文件 → Excel 落盘 |
| test_generate_with_message_adds_messages | 报文注入到 Excel |
| test_generate_with_message_process_dialogue | process_dialogue 注入 txType 001/002/003 |
| test_web_html_exists_and_has_ui | Web 前端静态检查 |
| test_full_pipeline_basic_then_message | 全流程串联：基础 → 报文 |

## 注意事项

- LLM 未安装 `openai` 包时自动降级为 mock 数据，测试仍可通过
- E2E 会调用 `main.py` 子进程，单次运行约 3 秒
- 测试使用 `tmp_path` fixture，不污染项目目录
- 所有测试遵循代码门禁规则（行宽 ≤120、2 空行、无 try-except-pass 等）
