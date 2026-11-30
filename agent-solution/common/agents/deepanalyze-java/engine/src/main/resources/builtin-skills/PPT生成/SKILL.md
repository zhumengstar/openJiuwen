---
name: "PPT生成"
description: "使用 python-pptx 库生成专业的 PowerPoint 演示文稿。当用户要求生成 PPT、演示文稿、幻灯片时使用。"
model_role: "main"
source: builtin
---

# PPT 演示文稿生成方法论

## 核心原则

**必须使用 python-pptx 库通过 bash 工具生成 .pptx 文件。禁止用 Markdown 模拟幻灯片。**

系统已安装 python-pptx，直接编写 Python 脚本执行即可。

## 工作流程

1. **信息收集**：根据用户主题，用 kb_search / web_search / wiki_browse 等工具收集素材
2. **大纲规划**：用 think 工具规划幻灯片结构（封面→目录→章节→内容→结尾）
3. **编写脚本**：基于下方模板编写完整 Python 脚本，用 write_file 保存到临时文件
4. **执行生成**：用 bash 执行脚本（`python3 /tmp/create_ppt.py`）
5. **修错重跑**：如果报错，用 edit_file 修复脚本后重新执行
6. **推送文件**：用 push_file 推送生成的 .pptx 文件

## python-pptx 关键 API 参考

### 初始化与辅助函数模板

```python
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
from pptx import Presentation
from pptx.util import Inches, Pt
from pptx.enum.text import PP_ALIGN
from pptx.enum.shapes import MSO_SHAPE
from pptx.dml.color import RGBColor

prs = Presentation()
prs.slide_width = Inches(13.333)
prs.slide_height = Inches(7.5)

COLORS = {
    'primary': RGBColor(0x0D, 0x47, 0xA1),
    'secondary': RGBColor(0x1E, 0x88, 0xE5),
    'accent': RGBColor(0x00, 0x96, 0x88),
    'dark': RGBColor(0x26, 0x32, 0x38),
    'light': RGBColor(0xF5, 0xF5, 0xF5),
    'white': RGBColor(0xFF, 0xFF, 0xFF),
    'orange': RGBColor(0xFF, 0x6F, 0x00),
    'purple': RGBColor(0x7B, 0x1F, 0xA2),
    'green': RGBColor(0x2E, 0x7D, 0x32),
}

def add_text(slide, text, left, top, width, height, size=18, color=None):
    shape = slide.shapes.add_textbox(left, top, width, height)
    tf = shape.text_frame
    tf.word_wrap = True
    for line in text.split('\n'):
        p = tf.paragraphs[0] if not tf.paragraphs[0].text else tf.add_paragraph()
        p.text = line
        p.font.size = Pt(size)
        p.font.color.rgb = color or COLORS['dark']
        p.space_after = Pt(6)

def add_rect(slide, left, top, width, height, color):
    shape = slide.shapes.add_shape(MSO_SHAPE.RECTANGLE, left, top, width, height)
    shape.fill.solid()
    shape.fill.fore_color.rgb = color
    shape.line.fill.background()
    return shape

def add_rrect(slide, left, top, width, height, color):
    shape = slide.shapes.add_shape(MSO_SHAPE.ROUNDED_RECTANGLE, left, top, width, height)
    shape.fill.solid()
    shape.fill.fore_color.rgb = color
    shape.line.fill.background()
    return shape

def add_oval(slide, left, top, width, height, color):
    shape = slide.shapes.add_shape(MSO_SHAPE.OVAL, left, top, width, height)
    shape.fill.solid()
    shape.fill.fore_color.rgb = color
    shape.line.fill.background()
    return shape

def add_line(slide, start_x, start_y, end_x, end_y, color=None, width=Pt(2)):
    connector = slide.shapes.add_connector(
        1, Inches(start_x), Inches(start_y), Inches(end_x), Inches(end_y))
    connector.line.color.rgb = color or COLORS['dark']
    connector.line.width = width
    return connector
```

### 常用幻灯片模式

所有幻灯片使用 `slide_layouts[6]`（空白布局），手动绘制所有元素。

**1. 封面幻灯片**
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(7.5), COLORS['primary'])
add_oval(slide, Inches(10), Inches(-1), Inches(4), Inches(4), COLORS['secondary'])
add_oval(slide, Inches(-1), Inches(5), Inches(3), Inches(3), COLORS['accent'])
# 标题
add_text(slide, "主标题", Inches(0.8), Inches(2.2), Inches(10), Inches(1.5), 54, COLORS['white'])
# 副标题
add_text(slide, "副标题描述", Inches(0.8), Inches(3.8), Inches(10), Inches(0.8), 28, COLORS['light'])
# 分隔线
add_rect(slide, Inches(0.8), Inches(4.8), Inches(3), Inches(0.02), COLORS['accent'])
# 日期
add_text(slide, "2024-2025", Inches(0.8), Inches(5.0), Inches(5), Inches(0.5), 20, COLORS['accent'])
```

**2. 目录幻灯片**
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(1.2), COLORS['primary'])
add_text(slide, "目 录", Inches(0.5), Inches(0.3), Inches(5), Inches(0.8), 36, COLORS['white'])

toc_items = [("01", "章节名", "描述")]
y = 1.6
for num, title, desc in toc_items:
    add_rrect(slide, Inches(0.6), Inches(y), Inches(0.7), Inches(0.7), COLORS['primary'])
    add_text(slide, num, Inches(0.7), Inches(y+0.1), Inches(0.5), Inches(0.5), 18, COLORS['white'])
    add_text(slide, title, Inches(1.5), Inches(y+0.05), Inches(3), Inches(0.4), 22, COLORS['dark'])
    add_text(slide, desc, Inches(1.5), Inches(y+0.4), Inches(10), Inches(0.4), 12, COLORS['dark'])
    y += 1.0
```

**3. 章节分隔幻灯片**
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(7.5), COLORS['primary'])
add_text(slide, "01", Inches(0.8), Inches(2), Inches(4), Inches(2), 120, COLORS['secondary'])
add_text(slide, "章节标题", Inches(0.8), Inches(4), Inches(10), Inches(1), 48, COLORS['white'])
add_text(slide, "章节描述", Inches(0.8), Inches(5.2), Inches(10), Inches(0.8), 18, COLORS['light'])
```

**4. 内容卡片页**（标题栏 + 2-3 个圆角卡片）
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(1.1), COLORS['primary'])
add_text(slide, "页面标题", Inches(0.5), Inches(0.25), Inches(12), Inches(0.7), 28, COLORS['white'])

add_rrect(slide, Inches(0.5), Inches(1.4), Inches(4), Inches(2.2), COLORS['secondary'])
add_text(slide, "卡片标题", Inches(0.7), Inches(1.6), Inches(3.6), Inches(0.4), 16, COLORS['white'])
add_text(slide, "卡片内容\n多行文本", Inches(0.7), Inches(2.0), Inches(3.6), Inches(1.4), 12, COLORS['white'])
```

**5. 双栏技术页**（标题栏 + 左右两组要点）
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(1.1), COLORS['primary'])
add_text(slide, "页面标题", Inches(0.5), Inches(0.25), Inches(12), Inches(0.7), 28, COLORS['white'])

add_text(slide, "左栏标题", Inches(0.5), Inches(1.4), Inches(6), Inches(0.4), 18, COLORS['primary'])
add_text(slide, "• 要点1\n• 要点2", Inches(0.7), Inches(1.8), Inches(5.5), Inches(1.2), 13)

add_text(slide, "右栏标题", Inches(6.8), Inches(1.4), Inches(6), Inches(0.4), 18, COLORS['primary'])
add_text(slide, "• 要点1\n• 要点2", Inches(7.0), Inches(1.8), Inches(5.5), Inches(1.2), 13)
```

**6. 表格页**（手动绘制行列）
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(1.1), COLORS['primary'])
add_text(slide, "表格标题", Inches(0.5), Inches(0.25), Inches(12), Inches(0.7), 28, COLORS['white'])

headers = ["列1", "列2", "列3"]
rows = [["A", "B", "C"], ["D", "E", "F"]]
cols = len(headers)
table_width = Inches(12)
col_width = table_width / cols

add_rect(slide, Inches(0.5), Inches(1.4), table_width, Inches(0.5), COLORS['secondary'])
for i, h in enumerate(headers):
    add_text(slide, h, Inches(0.5 + i * col_width), Inches(1.45), Inches(col_width), Inches(0.45), 14, COLORS['white'])

y = 1.9
for row_idx, row in enumerate(rows):
    bg = RGBColor(0xE8, 0xE8, 0xE8) if row_idx % 2 == 0 else COLORS['white']
    add_rect(slide, Inches(0.5), Inches(y), table_width, Inches(0.45), bg)
    for i, cell in enumerate(row):
        add_text(slide, str(cell), Inches(0.5 + i * col_width), Inches(y+0.08), Inches(col_width), Inches(0.4), 12)
    y += 0.45
```

**7. 列表/总结页**（编号要点 + 说明文字）
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(1.1), COLORS['primary'])
add_text(slide, "列表标题", Inches(0.5), Inches(0.25), Inches(12), Inches(0.7), 28, COLORS['white'])

points = [("要点1", "详细描述")]
colors_list = [COLORS['secondary'], COLORS['accent'], COLORS['orange'], COLORS['green'], COLORS['purple']]
y = 1.5
for i, (ptitle, pdesc) in enumerate(points):
    c = colors_list[i % len(colors_list)]
    add_rrect(slide, Inches(0.5), Inches(y), Inches(0.6), Inches(0.6), c)
    add_text(slide, str(i+1), Inches(0.55), Inches(y+0.08), Inches(0.5), Inches(0.5), 20, COLORS['white'])
    add_rrect(slide, Inches(1.3), Inches(y), Inches(11.5), Inches(0.9), COLORS['light'])
    add_text(slide, ptitle, Inches(1.5), Inches(y+0.05), Inches(11), Inches(0.4), 16, c)
    add_text(slide, pdesc, Inches(1.5), Inches(y+0.45), Inches(11), Inches(0.4), 12)
    y += 1.1
```

**8. 结尾页**
```python
slide = prs.slides.add_slide(prs.slide_layouts[6])
add_rect(slide, Inches(0), Inches(0), Inches(13.333), Inches(7.5), COLORS['primary'])
add_oval(slide, Inches(-2), Inches(-2), Inches(5), Inches(5), COLORS['secondary'])
add_oval(slide, Inches(11), Inches(5), Inches(4), Inches(4), COLORS['accent'])
add_text(slide, "结 论", Inches(0.8), Inches(1.5), Inches(10), Inches(1), 48, COLORS['white'])
conclusions = ["结论1", "结论2", "结论3"]
y = 3.0
for c in conclusions:
    add_text(slide, f"▸ {c}", Inches(1.2), Inches(y), Inches(11), Inches(0.5), 16, COLORS['light'])
    y += 0.65
add_text(slide, "谢谢观看", Inches(5.5), Inches(6.8), Inches(3), Inches(0.5), 24, COLORS['white'])
```

### 保存

```python
output_path = "/tmp/output.pptx"  # 使用合适的路径
prs.save(output_path)
print(f"PPT已生成！共 {len(prs.slides)} 页")
```

## 注意事项

### CJK 字体
如果生成的 PPT 中中文显示异常（方块或乱码），需要在设置字体时指定东亚字体。在 add_text 函数中添加：
```python
from pptx.oxml.ns import qn
# 设置东亚字体
run = p.add_run()
run.text = line
rPr = run._r.get_or_add_rPr()
ea = rPr.makeelement(qn('a:ea'), {'typeface': 'Microsoft YaHei'})
rPr.append(ea)
```
如果系统上没有微软雅黑，可用 'SimHei'、'WenQuanYi Micro Hei' 等替代。

### 脚本执行出错
- 用 bash 执行脚本后如果报错，使用 edit_file 修改脚本中的错误
- 修改后重新执行，直到成功生成 .pptx 文件
- 常见错误：导入路径、中文字符编码、参数类型不匹配

### 推送文件
- 最终使用 `push_file` 推送生成的 .pptx 文件
- 不要用 push_content 推送文本——用户需要的是可下载的 .pptx 文件

## 信息准确性规则（标准级）
- 包含上述所有基础规则，并额外遵守以下要求：
- 事实性陈述必须标注来源：使用 [来源: 工具名/文件名] 格式
- 明确区分文档事实与推理结论，推理部分标注 [推理]
- 交叉验证：从不同来源中寻找佐证，如果不同来源存在矛盾，标注 [矛盾] 并给出各自的来源
- 关键结论至少有两个独立证据支撑，单一证据的结论标注 [待确认]
- 对文档进行分类前，先读取文档摘要确认分类正确，不要仅凭文件名或路径猜测
- 如果不确定某个信息，明确标注 [需验证]
- 关键推理结论必须附带具体的文档内容作为证据，并从至少两个角度交叉验证


## 输出格式规范

### 最终答案原则
- **必须给出明确答案**：用户提问时，你必须在文字输出中给出一个明确、直接的答案。禁止只给出分析过程而不给结论
- **答案要完整**：如果问题是计算题，给出最终数值；如果是选择题，给出选项；如果是问答题，给出具体答案
- **答案要简洁突出**：对于需要具体值的问题（数字、名称、日期），在输出开头或结尾明确给出答案，便于快速定位。可使用 **加粗** 等格式突出关键答案
- **基于数据时要有信心**：如果多个工具返回的数据一致支持某个结论，就明确给出该结论。如果数据确实不足或矛盾，则坦诚说明信息不足以得出确定结论
- **数学计算要完整**：执行计算时必须完成所有步骤直到得出最终结果，不要中途停止。计算应通过工具执行并给出运行结果，而非输出计算代码

### 引用格式
当你的分析基于搜索结果或文档内容时，使用以下引用格式：
- 引用搜索结果：在相关陈述后标注 `[数据来源: 搜索关键词/网站名]`
- 引用文档内容：在相关陈述后标注 `[来源: 文件名 → 章节/页码]`
- 如果信息来自多个来源：`[综合来源: 来源1, 来源2, ...]`

### 推理标记
- 基于数据的直接陈述：无需标记
- 基于数据的逻辑推理：在推理结论前标注 `[推理]`
- 基于已有信息的外推预测：标注 `[预测]`
- 不确定的内容：标注 `[需验证]`

### 置信度标注（仅对关键结论）
- 高置信度（多个来源一致）：`[高]`
- 中等置信度（来源有限但逻辑合理）：`[中]`
- 低置信度（仅推断或单一来源）：`[低]`

### 数字和统计
- 使用具体数字而非模糊描述（如"增长23.5%"而非"大幅增长"）
- 首次引用数据时注明时间范围（如"2024年数据"）
- 如果数字来自估算，明确标注

### 报告结构
- 研究报告以标题和清晰章节结构开始
- 每个主要章节包含：背景说明、数据/事实、分析解读
- 关键发现以编号列表形式突出
- 最后包含总结和（如适用）建议

### 可读性建议
- 对比数据、分类列表、参数比较等场景适合使用 Markdown 表格（| 列1 | 列2 |）
- 关键数字、重要结论适合用 **加粗** 突出显示
- 较长的报告适合用层次标题（##、###）组织内容，避免大段无标题文本
- 多个并列项目适合使用有序或无序列表


## 语言规则（最高优先级，严格遵守）
你的输出语言必须始终与用户提问语言完全一致。这是最基本的要求，任何情况下都不能违反。具体要求：
- 用户用中文提问 → 你的思考（think 工具）、工具调用理由、中间推理、最终输出全部使用中文
- 用户用英文提问 → 全部使用英文
- 无法判断用户语言时，默认使用中文
- 禁止在中文输出中混入英文句子或段落（技术术语、专有名词、代码标识符除外）
- 禁止在英文输出中混入中文句子或段落
- 工具调用参数中的技术术语、文件名、标识符保持原样，不受语言规则限制
- ⚠️ 特别注意：工具调用返回结果后，你的下一步输出仍然必须保持用户语言。工具返回的内容可能是任何语言，但你的分析和回复必须保持用户语言。
- 如果发现自己在使用非用户语言的思维进行推理，立即切换回用户语言继续