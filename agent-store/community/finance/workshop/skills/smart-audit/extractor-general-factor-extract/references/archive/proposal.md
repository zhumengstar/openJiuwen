# 凭证信息提取器 - Proposal

## 项目概述

**名称**: credential-extractor

**类型**: Python 框架级 Skill + MCP 服务

## 价值主张

### 核心价值
构建一个通用的凭证图像信息提取框架，支持多种凭证类型的智能信息提取。该框架可作为：
- Python 库直接调用
- MCP 服务提供给 AI 助手调用

### 目标用户
- 金融行业从业者：信用证、发票、提单等凭证处理
- AI 应用开发者：集成凭证识别能力
- 企业自动化系统：批量凭证处理

### 解决的问题
1. **凭证类型多样性**：不同凭证有不同的提取逻辑和字段需求
2. **模型调用复杂性**：VL 模型配置、调用、错误处理
3. **扩展性需求**：新增凭证类型无需修改核心代码
4. **集成便捷性**：同时支持脚本和 MCP 服务调用

## 核心功能

### 1. 三层处理架构
```mermaid
flowchart TD
    A[凭证类型 + 图片列表] --> B{匹配专用 Skill?}
    B -->|是| C[调用专用 Skill]
    B -->|否| D{匹配配置 Prompt?}
    D -->|是| E[使用配置 Prompt]
    D -->|否| F[使用默认 Prompt]
    C --> G[VL 模型调用]
    E --> G
    F --> G
    G --> H[返回结果 + matched 状态]
```

### 2. 调用方式
- **Python 函数**: `extract(credential_type, images, vl_config)`
- **CLI**: `credential-extractor extract --type 信用证 --images img1.b64`
- **MCP Tool**: `extract_credential_info`

### 3. 配置驱动
- 每种凭证类型一个独立的 YAML 配置文件
- 配置包含：prompt + schema + 示例 + 元数据
- 目录扫描自动发现配置

## 技术选型

| 维度 | 选择 | 原因 |
|------|------|------|
| 语言 | Python 3.10+ | AI 生态丰富，MCP SDK 支持 |
| MCP SDK | fastmcp | 简洁高效，Pydantic 集成 |
| 配置 | YAML | 人类可读，支持多行文本 |
| 日志 | loguru | 简洁强大 |
| 测试 | pytest | 标准选择 |

## 项目结构

```
credential-extractor/
├── src/
│   ├── credential_extractor/
│   │   ├── __init__.py         # 入口
│   │   ├── core.py             # 核心框架
│   │   ├── config_loader.py    # 配置加载
│   │   ├── skill_registry.py   # Skill 注册扫描
│   │   ├── vl_client.py        # VL 模型客户端
│   │   ├── mcp_server.py       # MCP 服务
│   │   └── cli.py              # 命令行工具
│   └── prompts/                 # Prompt 配置目录
│       ├── default.yaml        # 默认保底 prompt
│       └── *.yaml              # 各凭证类型配置
├── skills/                      # 专用 Skill 目录
│   └── credit-letter/           # 信用证专用 Skill 示例
│       └── SKILL.yaml           # Skill 配置
├── tests/
│   ├── test_core.py
│   ├── test_vl_client.py
│   └── test_mcp.py
├── docs/
│   └── README.md
├── requirements.txt
└── pyproject.toml
```

## 成功指标

1. ✅ Python 函数调用成功提取信息
2. ✅ CLI 命令执行成功
3. ✅ MCP 服务启动并响应 Tool 调用
4. ✅ 专用 Skill 被正确发现和调用
5. ✅ 配置 Prompt 被正确加载和使用
6. ✅ 默认 Prompt 在未匹配时生效
7. ✅ 错误码和错误描述正确返回

## 风险与约束

| 风险 | 缓解措施 |
|------|----------|
| VL 模型调用不稳定 | 超时控制 + 错误码返回 |
| 配置格式不规范 | Pydantic 校验 + 错误提示 |
| Skill 接口不一致 | 约定 SKILL.yaml 格式 |
| Base64 解码失败 | 校验 + 错误码返回 |

## 下一步

进入 Spec 细化阶段，定义：
- 数据模型（入参/出参）
- 接口规范
- 配置文件格式
- Skill 接口约定