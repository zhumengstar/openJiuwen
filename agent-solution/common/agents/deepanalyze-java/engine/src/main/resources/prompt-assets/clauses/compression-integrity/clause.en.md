<!-- 迁移自 DA compact-prompt.ts DETAILED_ANALYSIS_INSTRUCTION 第 3/4 条（标识符完整性检查 +
     分析进度检查），按 core 压缩模板英文习惯改写；注入 OUTPUT RULES 指令区。2026-09-16 -->

### Identifier Integrity and Progress Preservation (MANDATORY)

- Identifier integrity check: verify one by one that the following identifiers are preserved
  verbatim in each block summary:
  - File paths, URLs and links, UUIDs and hash values.
  - Document IDs (doc_xxx) and page IDs (page_xxx).
  - Skill names.
  These identifiers MUST NOT be simplified, omitted, or replaced with descriptive paraphrases.
- Analysis progress check: verify one by one that the following progress information is preserved
  in the summary:
  - The list of documents already read via expand / read_file / doc_grep (document ID + file name).
  - Key findings and factual conclusions extracted from those documents.
  - Work file paths already written, with a brief summary of their contents.
  - Overall analysis progress (completed vs. unfinished parts).
  This information is critical to avoid re-reading already-analyzed documents after compression.
