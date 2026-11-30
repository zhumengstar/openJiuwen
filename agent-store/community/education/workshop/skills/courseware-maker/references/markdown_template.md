# Markdown 课件模板（Reveal.js 优化版）

本模板定义了 EduSwarm 课件生成的 Markdown 规范，用于 edu_courseware_maker Agent 生成课件时的格式参考。

## YAML Frontmatter

课件开头必须包含以下元数据：

```yaml
---
title: 课件标题
subject: 学科名称
grade: 年级
slide_count: 总页数
---
```

## 幻灯片分隔

**每页幻灯片使用 `---` 单独成行分隔。**

---

## 内容元素与 Reveal.js 指令

### 标题

使用 `#` 表示页面主标题。

### 布局类型

在幻灯片内容前使用 HTML 注释指定布局：

| 布局类型 | 注释 | 说明 |
|---------|------|------|
| 封面 | `<!-- layout: title-slide -->` | 含标题、副标题、作者 |
| 图文混排 | `<!-- layout: content-left -->` | 文本在左，图片在右 |
| 双栏对比 | `<!-- layout: two-column -->` | 左右两列内容 |
| 引用 | `<!-- layout: quote -->` | 大号引用文字 |
| 代码 | `<!-- layout: code -->` | 突出代码块 |

### 动画 (Fragments)

使用 `class="fragment"` 实现逐条显示：

```html
- <span class="fragment">第一步：观察现象</span>
- <span class="fragment">第二步：提出假设</span>
```

### 自动动画 (Auto-Animate)

为相邻幻灯片中的相同元素添加 data-id：

```html
<h2 data-id="title">标题一</h2>
<h2 data-id="title">标题二</h2>
```

### 演讲者备注

使用 `Note:` 开头（单独成行）：

```markdown
# 幻灯片标题

正文内容...

Note: 此处为教师提示内容，仅在演讲者视图中可见。
```

### 背景设置

使用 `.slide: data-background` 属性：

```markdown
<!-- .slide: data-background="#4d7e65" -->
# 章节标题
```

### 图片

使用 `![替代文本](图片URL)`。

### 公式

- 行内：`\( E = mc^2 \)`
- 独立：`$$ F = ma $$`

### 表格

标准 Markdown 表格。

---

## 完整示例

```markdown
---
title: 实际课件标题
subject: 实际学科
grade: 实际年级
slide_count: 14
---

<!-- layout: title-slide -->
# 实际课件标题
### 实际年级 · 实际章节名
#### 授课教师：AI 助教

---

# 教学目标

1. 教学目标一
2. 教学目标二
3. 教学目标三

---

# 教学重难点

**重点**：本节教学重点

**难点**：本节教学难点

---

<!-- .slide: data-background="#e8f4f8" -->
# 导入：情境引入

- 要点一
- 要点二
- 要点三

![图片描述](https://example.com/image.png)

Note: 此处为教师提示，如"可播放一段相关短视频"。

---

<!-- layout: two-column -->
# 核心概念

<div style="display: flex; gap: 20px;">
<div style="flex:1;">

左侧内容：概念描述

> **重点**：关键提示

</div>
<div style="flex:1;">

![示意图](https://example.com/diagram.png)

</div>
</div>

---

# 核心公式

$$ F = ma $$

- 符号一：含义说明
- 符号二：含义说明
- 符号三：含义说明

---

# 随堂练习（第 1 题）

1. 题目一（选择题）
   - A. 选项一
   - B. 选项二
   - C. 选项三
   - D. 选项四

**答案**：正确选项

**解析**：题目解析说明

---

# 随堂练习（第 2 题）

2. 题目二（填空题）

填空：____

**答案**：正确答案

**解析**：题目解析说明

---

# 随堂练习（第 3 题）

3. 题目三（编程题/简答题）

题目描述...

**答案**：参考答案

**解析**：解题思路说明

---

# 课堂总结

- 核心知识点一
- 核心知识点二
- 核心知识点三

Note: 可请一位学生总结今天所学内容。

---

# 课后作业

1. 作业一
2. 作业二
3. 作业三
```