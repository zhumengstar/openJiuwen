# faq-mining-pipeline 测试用例（手工）

UT 验证纯逻辑函数（无需 LLM/向量服务，可用 `python -c` 跑）；E2E 需真实服务（小样本跑全流程）。

## UT — 纯逻辑函数

代码在 `../../tools/faq-mining-pipeline/`。以下用例从该目录执行：

```
cd ../../tools/faq-mining-pipeline
```

### UT-1 preprocess_text 文本清洗

**用例**：`preprocess_text("你好请问  保险！！怎么退")`
**预期**：`"你好请问保险！！怎么退"`（多空格合并、特殊字符去除、重复字符收敛）
**命令**：
```
python -c "from qa_clustering import preprocess_text; print(preprocess_text('你好请问  保险！！怎么退'))"
```

### UT-2 extract_keywords_improved 关键词提取

**用例**：`extract_keywords_improved("保单查询怎么查保单状态查询进度", top_n=5)`
**预期**：返回 list，含 `"保单"` `"查询"` `"状态"` 等，不含停用词 `"怎么"` `"的"`
**命令**：
```
python -c "from qa_clustering import extract_keywords_improved as f; print(f('保单查询怎么查保单状态查询进度', 5))"
```

### UT-3 augment_question_for_embedding 答案增强

**用例**：`augment_question_for_embedding("怎么退保", "登录APP后进入保单页点退保")`
**预期**：`"怎么退保 [答案] 登录APP后进入保单页点退保"`
**命令**：
```
python -c "from qa_clustering import augment_question_for_embedding as f; print(f('怎么退保','登录APP后进入保单页点退保'))"
```

### UT-4 determine_faq 入FAQ判断（高质量小簇→可选）

**用例**：`determine_faq(cluster_size=5, answer="登录APP点击进入保单页", category="业务办理")`
**预期**：`"可选"`（高质量答案，小簇也推荐人工审核）
**命令**：
```
python -c "from classify_cluster import determine_faq as f; print(f(5,'登录APP点击进入保单页','业务办理'))"
```

### UT-5 determine_faq 入FAQ判断（低质量大簇→可选/否）

**用例**：`determine_faq(cluster_size=50, answer="具体以系统为准", category="其他")`
**预期**：`"否"`（低质量答案，非超大簇不推荐）
**命令**：
```
python -c "from classify_cluster import determine_faq as f; print(f(50,'具体以系统为准','其他'))"
```

### UT-6 determine_faq 入FAQ判断（中等质量大簇→是）

**用例**：`determine_faq(cluster_size=100, answer="可以办理，前往柜面提交材料", category="业务办理")`
**预期**：`"是"`（中等质量 + 大簇→推荐）
**命令**：
```
python -c "from classify_cluster import determine_faq as f; print(f(100,'可以办理，前往柜面提交材料','业务办理'))"
```

### UT-7 generate_reason 理由生成

**用例**：`generate_reason(cluster_size=5, answer="登录APP点击进入", category="业务办理", is_faq="可选")`
**预期**：非空字符串，含 "操作指引" 或人工审核含义
**命令**：
```
python -c "from classify_cluster import generate_reason as f; print(f(5,'登录APP点击进入','业务办理','可选'))"
```

### UT-8 parse_model_output 模型输出解析

**用例**：`parse_model_output("该问题属于【保单查询】类别", ["保单查询","投保流程"])`
**预期**：`"保单查询"`
**命令**：
```
python -c "from classify_cluster import parse_model_output as f; print(f('该问题属于【保单查询】类别',['保单查询','投保流程']))"
```

### UT-9 build_prompt 分类prompt构建

**用例**：`build_prompt("怎么退保", "退保金额", "登录APP退保", ["保单查询","退保类"])`
**预期**：含 "问题：怎么退保" "答案关键词：退保金额" "典型答案：登录APP退保"
**命令**：
```
python -c "from classify_cluster import build_prompt as f; print(f('怎么退保','退保金额','登录APP退保',['保单查询','退保类']))"
```

## E2E — 小样本全流程（需真实服务）

前置：`config.local.env` 已填三个服务地址；准备 `records/`（3 条通话记录 .txt）+ `问题分类.csv`（用 `references/sample-classification.csv`）。

### E2E-1 单步 QA 提取

**步骤**：`python batch_process.py --input-dir records/ --output QA.csv`
**预期**：生成 `QA.csv`（含 记录ID/Q/A 三列，至少 1 条）；`fail.csv` 记录失败
**通过**：QA.csv 存在且非空，Q/A 字段有效

### E2E-2 单步聚类

**步骤**：`python qa_clustering.py --csv QA.csv --output 聚类结果_详细.csv --summary 聚类结果_摘要.csv`
**预期**：生成 详细 + 摘要 csv；摘要含 代表性问题/答案关键词/典型答案
**通过**：两个 csv 存在，聚类ID 非全 -1（样本太少可能全噪声，≥3 条样本应能成簇）

### E2E-3 单步分类入FAQ

**步骤**：`python classify_cluster.py --input 聚类结果_摘要.csv --classification-file 问题分类.csv --output 分类结果.csv --full`
**预期**：分类结果 csv 含 问题类型/一级分类/是否建议入FAQ/分类理由
**通过**：每行有分类结果（非空），入FAQ 列为 是/可选/否 之一

### E2E-4 一键全流程 run_pipeline

**步骤**：`python run_pipeline.py --input-dir records/ --classification-file 问题分类.csv --work-dir ./work`
**预期**：依次跑三步，`work/` 下产出全部文件
**通过**：流程不中断，`work/聚类结果_分类结果.csv` 存在

### E2E-5 断点续跑

**步骤**：E2E-4 后删 `work/QA.csv`，`python run_pipeline.py ... --start-step 1`
**预期**：重新从 QA 提取跑（因 QA.csv 被删需重产）；或 `--start-step 2` 跳过提取（需 QA.csv 在）
**通过**：--start-step 2 时跳过 step1，聚类读取现有 QA.csv

### E2E-6 失败重试

**步骤**：在 `fail.csv` 有记录时 `python batch_process.py --input-dir records/ --output QA.csv --retry`
**预期**：重试失败文件，成功追加到 QA.csv，仍失败的回写 fail.csv
**通过**：fail.csv 记录数减少或为空
