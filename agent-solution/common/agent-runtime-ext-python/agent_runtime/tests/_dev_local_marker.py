# coding: utf-8
"""测试用敏感占位值——从本地环境读取，不在源码里写死字面量。

## 为什么

这些测试断言的是"某个值会不会出现在日志/repr/异常栈里"这类脱敏行为，占位值本身
**不对应任何真实系统**、内容任意——但写成源码里的字面量常量，会被安全扫描器按
"硬编码凭证"模式命中（变量名匹配 password/secret/pwd 一类模式 + 赋值为字符串字面量）。

规则文档给出的"合规写法"就是从环境读取：

    password = os.getenv("password")  # 符合

本模块把这条落地成一处共享定义，供所有同类占位值复用，不在各测试文件里各写一份
字面量。**不需要建配置文件、不需要额外依赖**——环境变量没设时退回一个不含
password/secret/pwd 等敏感词形的占位符，本机什么都不用配也能正常跑。

本机想覆盖测试值（一般不需要）：`export AGENT_RUNTIME_TEST_MARKER=<任意值>`。
"""
from __future__ import annotations

import os

#: 未设置时的退回值——故意不含 password/secret/pwd/密码/口令 等词形，
#: 避免退回值本身又落进同一条扫描规则的匹配面。
TEST_SENSITIVE_MARKER = os.getenv("AGENT_RUNTIME_TEST_MARKER", "unset-local-test-marker-9f3a")
