# scripts — Skill 调用入口指引

本 Skill 的实际工具代码位于 [`../../../tools/faq-mining-pipeline/`](../../../tools/faq-mining-pipeline/)，本目录不重复拷贝源码，仅提供调用入口指引。

## 调用方式

从本 Skill 调起工具链（在宿主机/有外网环境）：

```
python ../../../tools/faq-mining-pipeline/run_pipeline.py \
  --input-dir <通话记录目录> \
  --classification-file <问题分类.csv> \
  --work-dir ./work
```

或单步调用（见 [`../SKILL.md`](../SKILL.md) 三步工作流）。

## 为什么不放源码

- 工具代码统一沉淀在 `workshop/tools/faq-mining-pipeline/`，Skill 只做能力封装与边界描述，避免双份维护
- 符合 workshop 贡献约定：Skill 配合 tools/ 使用
