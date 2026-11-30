---
name: sandbox-lab
description: |
  实训模板制作与教学内容生成：设计分步实训指导（Markdown）、编写判题脚本、配置沙箱运行环境（镜像/语言）。
  Triggers include: "生成实训指导","实训指导","实验指导","设计实训","判题脚本","沙箱环境","lab guide","sandbox lab".
tags: [实训, 实验指导, 沙箱, 判题, 编程实践]
category: edu
metadata:
  zh_name: "实训模板与指导设计技能"
applicable_agent: edu_sandbox_guide
---

# Sandbox Lab（实训模板与指导设计）

## Overview
将教学主题 / 知识点 / 课件内容转化为结构化的**实训模板**三要素：
1. 分步指导文档（Markdown）
2. 判题脚本（沙箱内 shell 命令/脚本）
3. 运行环境（沙箱镜像 + 语言 / apk 包）

## 指导文档格式要求

- 用 `# 第 N 步：标题` 分步，共 **3~6 步**
- 每步包含三要素：**简短说明**、**代码片段**（必须带语言标注，如 `python`/`c`/`javascript`）、**验证点**（如何确认做对了）
- 末尾加一个「## 完成目标」总结
- 只输出 Markdown 正文；禁止 JSON 包裹、禁止多余解释文字
- 语气面向"边看边做"的学生，步骤由浅入深

### 🔴 禁止给完整答案（硬性要求）

学生是来写代码的，不是来抄代码的。

- **禁止**在步骤里给出可直接运行、且就是最终答案的完整代码
- 每步的代码块只给**关键片段 / 半成品**（如只写 `for i in range(1, 11):` 而不给循环体），或给**待修正的反例**
- 如需给完整参考解，只能放在 `<details>` 折叠块内，标题写「参考答案（先自己做）」：

  ```markdown
  <details><summary>参考答案（先自己做）</summary>

  ```python
  # 完整答案放这里
  ```

  </details>
  ```

- 一个模板里折叠的参考答案**不超过 1 处**，且只出现在最后一步

### 🔴 分步与判题必须格式一致（硬性要求）

最常见的坏模板：前几步让学生"逐行打印"，最后判题却要求"一行空格分隔"——**学生照着步骤做也必然 FAIL**。

- **每一步的输出格式，必须与判题脚本比对的目标格式完全一致**
- 若最终需要"整合多步输出"，必须在对应步骤里**明确写出整合后的目标格式**（给出期望输出的样例文本），不能只在末尾悄悄改要求
- 写判题脚本前必须回头核对：**照着步骤一步步做出来的输出，是否等于判题脚本里的期望值**

## 判题脚本规范

- 判题脚本是在**沙箱内**运行的 shell 命令/脚本
- **判题约定**：退出码 `0` 视为通过；非 `0` 或输出了 `FAIL` 视为未通过
- 简单判题示例（检查文件是否存在）：
  ```sh
  test -f /tmp/answer.txt && echo PASS || (echo FAIL; exit 1)
  ```
- 复杂判题：调用沙箱内编译器/解释器运行学生代码，比对输出并给出 PASS/FAIL
- 🔴 **失败时必须输出可读差异**——否则学生只看到一个 `FAIL`，完全无法自查：
  ```sh
  diff -w -B /tmp/expected.txt /tmp/actual.txt >/dev/null 2>&1 && echo PASS \
    || { echo FAIL; echo '--- 期望输出 ---'; cat /tmp/expected.txt; echo '--- 你的输出 ---'; cat /tmp/actual.txt; exit 1; }
  ```

## 环境选择建议

- 依据知识点/语言选择 apk 包（空格分隔），示例：
  - Python → `python3 py3-pip git bash`
  - Node.js → `nodejs npm git bash`
  - Java → `openjdk17 git bash`
  - C → `gcc musl-dev git bash`
  - Go → `go git bash`
  - SQL → `sqlite git bash`
- 示例代码语言必须与所选镜像语言一致

## 文件路径约定（重要）

- 学生源代码**统一存 `/workspace/main.<ext>`**：Python `main.py`、C `main.c`、Java `Main.java`、Go `main.go`、JavaScript `main.js`、SQL `query.sql`
- **平台已自动为学生预置好这个文件**（学生进入实训即可看到并编辑），判题脚本照常使用该路径即可
- 🔴 **指导文档中禁止出现绝对路径** —— 这是平台内部约定，学生不需要知道也不应被要求记忆：
  - ✅ 正确：「在右侧**代码区**编写你的程序」
  - ❌ 错误：「在沙箱 `/workspace/main.py` 中编写程序」
- 🔴 **指导文档中禁止出现"沙箱 / 容器 / 实例 / 镜像"等技术词**，一律改用中性说法：「环境」「代码区」「运行结果」

## 分语言范例（references/）

生成前先确认开发语言，然后**只参考对应语言目录下的范例**生成：
- `references/python/` → guide_template.md（示例指导）+ judge_examples.md（判题示例）
- `references/c/`
- `references/java/`
- `references/sql/`
- `references/go/`
- `references/javascript/`

生成规则：
1. 指导文档结构严格对齐对应语言的 `guide_template.md`（分步/代码块/验证点/完成目标）
2. 判题脚本套用对应语言的 `judge_examples.md`：
   - **解释型语言**（Python / JavaScript / SQL）：直接运行 / 执行
   - **编译型语言**（C / Java / Go）：必须先编译、再运行，判题脚本里要包含编译步骤
3. 示例代码语言必须与目标语言一致，判题的运行命令必须匹配该语言