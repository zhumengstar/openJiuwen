---
name: grading-assistant
description: |
  自动批改客观题与主观题，生成批注与学情报告；支持单生批改、班级汇总与整份批改报告（HTML）。
  Triggers include: "批改作业","批改试卷","判分","给批注","生成学情分析","错题归类","评分","grade assignment","auto grading","grading report"
category: edu
metadata:
  zh_name: "批改助手技能"
---

# Grading Assistant（批改助手）

## 适用场景

- 教师批改全班作业或试卷，需快速给分与批注
- 客观题大规模自动判分
- 主观题辅助评分与评语生成
- 单份作业精细批注与个性化反馈
- 班级学情汇总与错题归类分析
- 按「课堂 → 班级 → 学生 → 作业」维度生成批改报告（HTML，以课堂为主体，班级与学生信息作为详情）

## 输入参数说明

| 参数 | 必填 | 说明 |
|---|---|---|
| student_answers | 是 | 学生作答，单生或多生；含题号与作答内容 |
| standard_answers | 是 | 标准答案，含每题正确答案与分值 |
| question_types | 是 | 每题题型，决定判分方式（客观/主观） |
| rubric | 否 | 主观题评分标准（采分点、赋分细则），主观题必填 |
| mode | 否 | 批改模式：single（单生精细）/ class（全班汇总），默认 single |
| strictness | 否 | 主观题宽严程度：strict/normal/lenient，默认 normal |
| report_data | 否 | 生成报告时提供：班级/课堂/作业/学生/批改结果聚合数据 |
| report_template | 否 | 生成报告时提供：报告 HTML 模板全文（必按此模板输出） |

## 输出结构

### 单生批改结果（mode=single）
```yaml
student_id: 学号/姓名
total_score: 得分
full_score: 满分
detail:
  - id: 题号
    type: 题型
    student_answer: 学生作答
    correct: true/false/partial
    score: 该题得分
    comment: |  # 批注
      具体批注内容
    error_type: 错题归类（错因标签，仅错题）
overall_comment: 总评与建议
```

### 班级汇总（mode=class）
```yaml
class_summary:
  total_students: 人数
  average: 平均分
  max: 最高分
  min: 最低分
  pass_rate: 及格率
  score_distribution: 分数段分布
  question_stats:
    - id: 题号
      correct_rate: 正确率
      common_errors: [常见错误及人数]
  error_clusters:  # 错题归类
    - cluster: 错因类别
      students: [涉及学生]
      questions: [涉及题号]
      suggestion: 教学建议
```

### 批改报告（生成 HTML，mode=report）

当调用方提供 `report_data`（含 class_name/classroom_name/assignments/students/各学生各作业得分与批注等聚合数据）与 `report_template`（HTML 模板全文）时，**必须生成一份完整 HTML 批改报告**：

1. **输出纯 HTML**：直接输出可独立打开的完整 HTML 文档（含 `<!DOCTYPE html>` 与 `<style>` 样式），**禁止**输出 Markdown 代码块包裹（如 ```html）、JSON 包装、或模板以外的解释文字。
2. **严格遵循模板**：以 `report_template` 的结构、样式类（.header/.info-section/.section-title/.score-summary/.detail-table/.student-card/.suggestion-box/.footer 等）与占位符（`{{TITLE}}` `{{CLASS_NAME}}` `{{CLASSROOM_NAME}}` `{{ASSIGNMENT_COUNT}}` `{{STUDENT_COUNT}}` `{{GENERATED_AT}}` `{{SUMMARY_CARDS}}` `{{ASSIGNMENT_TABLE}}` `{{SCORE_MATRIX_HEAD}}` `{{SCORE_MATRIX_ROWS}}` `{{STUDENT_DETAILS}}` `{{TEACHING_SUGGESTIONS}}`）为骨架，用真实数据替换占位符生成报告；不得改变模板整体布局，但允许为容纳更多作业/学生而自然扩展表格行数。
3. **维度完整**：报告覆盖 课堂 → 班级 → 作业 → 每名学生（**以课堂为主体**：标题/概览面向课堂，班级与学生信息作为详情标注）：
   - 若 `report_data.assignments` 只包含**一个作业**（单份报告），则仅展示该作业的统计与矩阵，**不得**编造其他作业
   - `{{SUMMARY_CARDS}}`：整体概览卡片（作业数/提交数/平均分/及格率等，作业数为 report_data 实际数量）
   - `{{ASSIGNMENT_TABLE}}`：每个作业一行（作业名/所属班级/已提交/平均分/满分/及格率/完成度）
   - `{{SCORE_MATRIX_HEAD}}` 与 `{{SCORE_MATRIX_ROWS}}`：学生×作业得分矩阵（表头为各作业名，每行一名学生，单元格为该生该作业得分，未提交标「未交」并加 s-na 样式）
   - `{{STUDENT_DETAILS}}`：每名学生一张卡片（姓名/所属班级/排名/总分/逐作业得分与批注/总评），批注须具体到知识点与改进方向
   - `{{TEACHING_SUGGESTIONS}}`：面向课堂整体的教学建议（基于薄弱点与错题归类）
4. **数据真实**：所有得分、批注必须来自 `report_data`，不得编造；数据缺失处显示「-」或「未提交」。
5. **中文界面**：报告正文使用中文；表头使用模板既定文案。

## 约束

1. **客观题精确判分**：选择题/填空题/判断题严格比对答案，完全一致方给分，部分对不给分（填空题除非 rubric 明确允许部分对）
2. **主观题给评分依据**：每题批注必须引用 rubric 中的采分点，明确"得 x 分因为…，扣 y 分因为…"，不得只给分不说明
3. **公平一致**：相同作答在不同学生上给分必须一致；strictness 决定边界情况处理，同一批次内不得中途切换宽严
4. **批注具体**：批注指向具体步骤或表述，避免"再仔细些""注意审题"等空泛评语；错题给出错因与正确方向
5. **错题归类有据**：error_type 使用预定义错因标签（概念混淆/计算错误/审题失误/方法不当/表达不规范/未作答），不臆造类别
6. **隐私处理**：班级汇总不暴露单生原始作答，仅聚合统计；报告面向教师，可含学生明细
7. **报告完整性**：生成报告时必须输出完整 HTML（开始标签到结束标签齐全，CSS 内联于 `<style>`），确保可直接打印或另存为 .html 文件打开

## 示例

**输入：**
```yaml
mode: single
student_answers:
  1: "D"
  2: "0<m<2"
  3: "m=2，根为1和3"
standard_answers:
  1: {answer: "D", score: 4}
  2: {answer: "0<m≤2", score: 5}
  3: {answer: "m≥2的整数，根为m-1和m+1", score: 11}
question_types: {1: 选择题, 2: 填空题, 3: 解答题}
rubric:
  3:
    - point: "正确求出根的表达式 m±1"
      score: 4
    - point: "得出整数条件 m≥2"
      score: 4
    - point: "完整结论与验证"
      score: 3
```

**输出：**
```yaml
student_id: 待填
total_score: 13
full_score: 20
detail:
  - id: 1
    type: 选择题
    student_answer: "D"
    correct: true
    score: 4
    comment: 正确
  - id: 2
    type: 填空题
    student_answer: "0<m<2"
    correct: false
    score: 4
    comment: |
      漏掉 m=2 边界。Δ=(k-1)² 在 k=1 时为 0 仍合法，应取 0<m≤2。
      错因：边界值未单独验证。
    error_type: 概念混淆
  - id: 3
    type: 解答题
    student_answer: "m=2，根为1和3"
    correct: partial
    score: 5
    comment: |
      得 4 分：正确求出 m=2 时根为 1、3（采分点1）。
      扣 6 分：未给出根的一般表达式 m±1；未讨论 m≥2 的整数条件；结论不完整。
      建议：先求根的一般式再施加整数约束。
    error_type: 方法不当
overall_comment: |
  选择题扎实；填空题注意边界单独验证；解答题需先一般后特殊，避免只举一例。
```

## 输出格式要求

- 单生模式输出 YAML 批改结果；班级模式输出汇总报告；主观题每题批注不少于 2 行，含得分依据与改进方向。
- 生成报告（mode=report）时输出**完整 HTML**（见上文「批改报告」章节），严格按 `report_template` 结构与占位符输出，禁止输出 HTML 以外的内容。

## Prerequisites

- 必填输入：学生作答与标准答案（客观题选项/主观题参考答案）
- mode 参数：single（单生）/ class（班级汇总）/ report（HTML 报告）
- 客观题规则判分，主观题 AI 批注；报告渲染以 resources/ 模板为准

## Reference Documents

- `resources/report_template.html` — 批改报告模板
- `resources/student_report_template.html` — 学生个人报告模板
