# 脱敏说明（Redaction）

本包为对外精简版。下列文件为可共享的工具代码与配置模板，不含内部 prompt 案例库、真实服务地址或未脱敏语料。

## shared_files

- ../../tools/faq-mining-pipeline/batch_process.py
- ../../tools/faq-mining-pipeline/qa_clustering.py
- ../../tools/faq-mining-pipeline/classify_cluster.py
- ../../tools/faq-mining-pipeline/run_pipeline.py
- ../../tools/faq-mining-pipeline/requirements.txt
- ../../tools/faq-mining-pipeline/references/config.example.env
- SKILL.md
- README.md
- references/sample-classification.csv
- references/test-cases.md

## 已脱敏项

- 三个外部服务（QA LLM / 分类 LLM / BGE-M3）真实地址 → `config.example.env` 空值占位，真实值仅在 `config.local.env`（已 gitignore）
- 通话记录语料不随包提交（用户自备 `--input-dir`）
- QA 提取 prompt 已泛化为通用客服场景，不含特定业务产品名

## 路径映射（完整版）

| 精简版 | 完整版 |
|--------|--------|
| `SKILL.md` | `SKILL.external.md` |
