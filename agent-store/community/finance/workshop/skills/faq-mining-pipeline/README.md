# faq-mining-pipeline (skill)

从客服通话记录挖掘 FAQ 候选的离线批处理 Skill。封装 [`../../tools/faq-mining-pipeline`](../../tools/faq-mining-pipeline/) 工具链。

被 [`../../../scenario/marketing-assistant`](../../../scenario/marketing-assistant/) 引用——坐席助手 `faq-retrieval` 的 FAQ 库由本 Skill 离线产出。

## 快速开始

详见 [`SKILL.md`](SKILL.md)。核心：

```
cd ../../tools/faq-mining-pipeline
pip install -r requirements.txt
cp references/config.example.env references/config.local.env   # 填服务地址
python run_pipeline.py --input-dir records/ --classification-file 问题分类.csv --work-dir ./work
```

## 能力边界

- 离线批处理，非 Agent 沙箱内实时调用（聚类跑数小时、读写大 CSV）
- 依赖外部 LLM + BGE-M3 向量服务（OpenAI 兼容接口）
- 入 FAQ 判断为**建议性**，需人工最终确认

## 测试

手工用例见 [`references/test-cases.md`](references/test-cases.md)（UT 纯逻辑 + E2E 小样本全流程）。
