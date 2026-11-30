# ai-coach-product-spec

保险产品文档自动入库与结构化生成技能。从原 `insurance-agent-product-wiki` 剥离而来，**仅保留产品入库功能**。

## 用途

接收用户上传的保险产品文档（PDF/Word/PPT/文本），自动生成：

1. **产品 Wiki 页**（`wiki.md`）——结构化产品档案（概览/责任/规则/卖点）
2. **销售话术页**（`scripts.md`）——分场景话术脚本

## 与原 product-wiki 的区别

| 维度 | 原 product-wiki | ai-coach-product-spec |
|------|-----------------|--------------------------|
| 工作模式 | 入库 + 学习问答 + 模拟演练 + 话术推荐 | **仅入库** |
| 数据来源 | 本地文档 + Tavily 联网 | **仅本地文档** |
| 复杂度 | 高 | 低、聚焦 |
| 依赖 | pdfplumber + docx + pptx + tavily | pdfplumber + docx + pptx |
| 后续能力 | 内部含学习/演练/话术 | 完成后建议转回 `insurance-agent-product-wiki` |

## 目录结构

```
ai-coach-product-spec/
├── SKILL.md                 # 技能主文件
├── config.json              # 配置
├── requirements.txt         # Python 依赖
├── README.md                # 本文件
├── scripts/
│   └── extract_doc.py       # 文档提取脚本
├── templates/
│   ├── product_wiki.md      # Wiki 模板
│   └── script_template.md   # 话术模板
└── products/                # 产物存放目录
    └── <product-slug>/
        ├── raw/             # 原始文档
        ├── extracted.md     # 提取的纯文本
        ├── wiki.md          # 生成的 Wiki
        └── scripts.md       # 生成的话术
```

## 快速使用

1. 准备产品文档（PDF/Word/PPT/文本）
2. 触发本技能，告知产品名称
3. 技能自动：
   - 调用 `scripts/extract_doc.py` 提取文本
   - 按 `templates/product_wiki.md` 生成 `wiki.md`
   - 按 `templates/script_template.md` 生成 `scripts.md`
4. 完成后可转 `insurance-agent-product-wiki` 进行学习问答/演练

## 合规

- 所有数据**仅来自用户上传的文档**，不联网、不编造
- 缺失字段标注"需核实"，不自动填充
- 话术必过 7 条红线（口语化、场景绑定、零术语等）
