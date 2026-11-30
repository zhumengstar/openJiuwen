---
name: courseware-maker
description: |
  根据自然语言描述或上传教材（PDF/Word/PPT/Markdown/文本）生成结构化 Markdown 课件（供 Reveal.js 播放器展示），含两阶段内容生成（结构规划→内容填充）与排版美化，支持随堂练习与互动元素。
  Triggers include: "生成课件","做课件","创建课件","制作PPT","课件制作","把教案转成课件","根据教材生成课件","上传材料生成课件","课件美化","课件优化","courseware","generate courseware","create slides","make a presentation","lesson slides".
tags: [课件生成, 教学设计, Markdown, Reveal.js, 两阶段生成]
category: edu
metadata:
  zh_name: "课件生成技能"
applicable_agent: edu_courseware_maker
---

# Courseware Maker（课件生成）

> **输出必须是纯 Markdown 文本，不是 JSON**：第一行 `---`（YAML frontmatter 开始），每页幻灯片用 `---` 分隔；禁止图片链接 `![]()` 与 `<img>` 标签（平台无真实图片资源，插入会导致裂图）；示例代码必须用带语言标注的围栏代码块呈现。

## Overview

将教师的教学需求（自然语言描述或已有材料）转化为结构清晰、可交互的 Markdown 课件，可直接用于 EduSwarm 授课模式的 Reveal.js 播放器。

**适用场景：**
- 教师输入课程主题、年级、知识点 → AI 自动生成完整课件
- 教师上传已有教案（.docx）/ PPT（.pptx）/ PDF / 纯文本（.txt）→ AI 提取内容并生成课件
- 在已有教案基础上补充、美化、增加互动环节

## Prerequisites

- 输入至少满足一项：`description`（自然语言描述）或 `uploaded_files`（上传文件）
- 上传文件格式：`.docx` / `.pptx` / `.pdf` / `.md` / `.txt`（由 `scripts/parse_upload.py` 解析）
- 生成结果依赖模型推理能力；格式不符合要求时自动重试（最多 3 次）

## Core Workflow

### 阶段一：输入解析与结构规划

1. **解析输入**
   - 自然语言描述 → 提取 subject / grade / knowledge_tags / 教学风格
   - 上传材料 → 运行 `python scripts/parse_upload.py <file>` 提取文本与结构
2. **结构规划**：生成课件大纲（章节划分、页数分配、教学目标、重难点）

### 阶段二：内容生成与排版美化

1. 按大纲**逐页生成** Markdown 内容（文本、公式、表格、代码块）
2. 按 style 配置**应用排版**（主题/配色/布局密度）
3. 生成**随堂练习**（选择/填空/简答，含答案与解析）与**互动提示**
4. **组装输出**：合并完整 Markdown + YAML frontmatter（title/subject/grade/slide_count）

> 可选：`python scripts/generate_slides.py` 预渲染幻灯片 HTML（供展示层使用）。

## Parameter Confirmation

| 参数 | 必填 | 说明 |
|------|------|------|
| input_type | 是 | `description`（自然语言）或 `upload`（上传材料） |
| description | 条件必填 | input_type=description 时的教学描述 |
| uploaded_files | 条件必填 | input_type=upload 时的文件 ID 列表 |
| subject | 否 | 学科名称（缺省由 AI 提取） |
| grade | 否 | 年级（缺省由 AI 提取） |
| knowledge_tags | 否 | 知识点标签列表 |
| style.theme | 否 | science / math / language / general |
| style.color_scheme | 否 | blue / green / warm / dark |
| include_exercises | 否 | 是否含随堂练习，默认 true |
| exercise_count | 否 | 练习题数量，默认 5 |

## Output Format

返回 Markdown 课件（含 frontmatter），结构：封面 → 教学目标 → 教学重难点 → 教学过程（含代码块示例）→ 随堂练习 → 参考答案 → 课堂总结。总页数 8–15 页。

## Reference Documents

- `references/markdown_template.md` — 标准 Markdown 课件模板
- `references/design_guidelines.md` — 排版与教学设计规范
- `prompts/plan_prompt.txt` — 结构规划提示词模板
- `prompts/generate_prompt.txt` — 内容生成提示词模板
- `scripts/parse_upload.py` — 上传材料解析脚本
- `scripts/generate_slides.py` — 幻灯片 HTML 预渲染脚本

## Edge Cases

| 场景 | 处理 |
|------|------|
| 输入为空/无效 | 返回错误，提示需提供描述或文件 |
| 上传文件解析失败 | 提示用户检查文件格式 |
| 生成内容不符合格式要求 | 自动重试（最多 3 次），仍失败则报错 |
| 用户要求插入图片 | 明确说明平台不支持图片链接，改用文字/表格/公式表达 |

## Notes

- **纯 Markdown 输出**：严禁 JSON 包装、代码块包裹整篇课件
- **图片禁令**：禁止 `![]()` 与 `<img>`（会裂图）
- **代码完整**：示例代码必须完整可运行、标注语言
- **教案/习题分离**：教案（目标/重难点/过程）与习题（随堂练习/参考答案）独立成节
