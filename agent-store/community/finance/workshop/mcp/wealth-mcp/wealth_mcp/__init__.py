"""财富数据 MCP 服务器（Python 版）：客户 :3101 / 产品 :3102。

三种数据源（WEALTH_DATA_SOURCE）：
  rest     — 现有 Bank CRM REST（对齐 node 版行为，默认）
  excel    — 行内阶段一：Excel 数据源（openpyxl，mtime 热重载）
  bank-api — 行内阶段二：行内 API 适配（可配置端点 + 字段映射）
"""
