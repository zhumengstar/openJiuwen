# 凭证信息提取器 - 实现计划

## 概述

本计划基于 spec.md 规范，拆解为具体的开发步骤。

## 目录结构

```
credential-extractor/
├── src/
│   ├── credential_extractor/
│   │   ├── __init__.py
│   │   ├── core.py
│   │   ├── config_loader.py
│   │   ├── skill_registry.py
│   │   ├── vl_client.py
│   │   ├── mcp_server.py
│   │   ├── cli.py
│   │   └── models.py
│   └── prompts/
│       ├── default.yaml
│       └── 信用证.yaml
├── skills/
│   └── credit-letter/
│       ├── SKILL.yaml
│       └── extractor.py
├── tests/
│   ├── __init__.py
│   ├── test_core.py
│   ├── test_config_loader.py
│   ├── test_skill_registry.py
│   ├── test_vl_client.py
│   ├── test_mcp.py
│   └── test_cli.py
├── logs/
├── docs/
│   └── README.md
├── requirements.txt
├── pyproject.toml
└── proposal.md
└── spec.md
└── plan.md
```

## 开发阶段

### 阶段 1：基础设施搭建

| 序号 | 任务 | 文件 | 说明 |
|:----:|------|------|------|
| 1.1 | 创建项目配置 | `pyproject.toml`, `requirements.txt` | Python 项目配置 |
| 1.2 | 定义数据模型 | `src/credential_extractor/models.py` | Pydantic 模型定义 |
| 1.3 | 创建默认配置 | `src/prompts/default.yaml` | 默认保底 Prompt |
| 1.4 | 创建示例 Prompt | `src/prompts/信用证.yaml` | 信用证配置示例 |

### 阶段 2：核心框架实现

| 序号 | 任务 | 文件 | 说明 |
|:----:|------|------|------|
| 2.1 | 配置加载器 | `src/credential_extractor/config_loader.py` | YAML 配置加载和校验 |
| 2.2 | Skill 注册器 | `src/credential_extractor/skill_registry.py` | 目录扫描和 Skill 发现 |
| 2.3 | VL 客户端 | `src/credential_extractor/vl_client.py` | VL 模型 API 调用封装 |
| 2.4 | 核心框架 | `src/credential_extractor/core.py` | 主提取流程编排 |
| 2.5 | 入口模块 | `src/credential_extractor/__init__.py` | 包初始化和导出 |

### 阶段 3：调用接口实现

| 序号 | 任务 | 文件 | 说明 |
|:----:|------|------|------|
| 3.1 | CLI 实现 | `src/credential_extractor/cli.py` | 命令行工具 |
| 3.2 | MCP 服务 | `src/credential_extractor/mcp_server.py` | FastMCP 服务端 |

### 阘段 4：专用 Skill 示例

| 序号 | 任务 | 文件 | 说明 |
|:----:|------|------|------|
| 4.1 | Skill 配置 | `skills/credit-letter/SKILL.yaml` | 信用证 Skill 配置 |
| 4.2 | Skill 实现 | `skills/credit-letter/extractor.py` | 信用证提取实现 |

### 阘段 5：测试与文档

| 序号 | 任务 | 文件 | 说明 |
|:----:|------|------|------|
| 5.1 | 核心测试 | `tests/test_core.py` | 核心流程测试 |
| 5.2 | 配置测试 | `tests/test_config_loader.py` | 配置加载测试 |
| 5.3 | Skill 测试 | `tests/test_skill_registry.py` | Skill 注册测试 |
| 5.4 | VL 测试 | `tests/test_vl_client.py` | VL 客户端测试 |
| 5.5 | MCP 测试 | `tests/test_mcp.py` | MCP 服务测试 |
| 5.6 | CLI 测试 | `tests/test_cli.py` | CLI 测试 |
| 5.7 | 文档 | `docs/README.md` | 使用文档 |

## 详细任务清单

### 1.1 创建项目配置

**pyproject.toml:**
```toml
[project]
name = "credential-extractor"
version = "0.1.0"
description = "通用凭证图像信息提取框架"
requires-python = ">=3.10"

[project.scripts]
credential-extractor = "credential_extractor.cli:main"

[build-system]
requires = ["setuptools>=61.0"]
build-backend = "setuptools.build_meta"
```

**requirements.txt:**
```txt
pydantic>=2.0.0
pyyaml>=6.0
httpx>=0.24.0
fastmcp>=0.1.0
loguru>=0.7.0
click>=8.0.0
pytest>=7.0.0
```

### 1.2 定义数据模型

实现 `models.py`，包含：
- `VLConfig`: VL 模型配置
- `ExtractRequest`: 提取请求入参
- `MatchedStatus`: 匹配状态
- `ExtractResult`: 提取结果
- 错误码常量定义

### 1.3 创建默认配置

实现 `default.yaml`，包含：
- 默认 Prompt 内容
- 通用输出 Schema
- 元数据

### 2.1 配置加载器

功能：
- `load_prompt_config(credential_type)`: 加载指定类型的 Prompt 配置
- `load_default_config()`: 加载默认配置
- `validate_config(config)`: 校验配置格式

### 2.2 Skill 注册器

功能：
- `scan_skills_directory()`: 扫描 Skill 目录
- `find_skill(credential_type)`: 查找匹配的 Skill
- `load_skill_config(skill_path)`: 加载 Skill 配置
- `execute_skill(skill, images, vl_config)`: 执行 Skill

### 2.3 VL 客户端

功能：
- `call_vl_model(images, prompt, vl_config)`: 调用 VL 模型
- 错误处理和超时控制
- 响应解析

### 2.4 核心框架

功能：
- `extract(credential_type, images, vl_config)`: 主提取函数
- 三层处理流程编排
- 日志记录
- 错误码返回

### 3.1 CLI 实现

功能：
- `extract` 命令：执行提取
- `list-types` 命令：列出支持的凭证类型
- 参数解析和配置文件支持

### 3.2 MCP 服务

功能：
- 注册 `extract_credential_info` Tool
- 参数校验和调用
- 结果格式化返回

## 执行顺序

```
1.1 → 1.2 → 1.3 → 1.4 → 2.1 → 2.2 → 2.3 → 2.4 → 2.5 → 4.1 → 4.2 → 3.1 → 3.2 → 5.1 → 5.2 → 5.3 → 5.4 → 5.5 → 5.6 → 5.7
```

## 验收检查

完成后验证：
- [ ] `pytest tests/` 全部通过
- [ ] CLI 命令可执行
- [ ] MCP 服务可启动
- [ ] 使用真实 VL 配置测试提取功能