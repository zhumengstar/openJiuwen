# 贡献说明

感谢你对本项目的关注。本场景主要面向中文用户和中文业务场景，文档、注释和提交信息建议使用中文。

## 目录结构

- `metadata.json`：Agent 元数据
- `agent/core/`：核心评估引擎与数据合并器
- `agent/mcp/`：MCP 数据采集适配层
- `agent/config/`：YAML 规则与评分配置
- `agent/data/`：字段字典
- `dataset/`：脱敏 mock 样例与样例报告
- `dryrun/`：本地验证脚本
- `skills/`：Skill 引用（`.ref.yaml` → `community/finance/workshop/skills`）
- `doc/`：补充文档

## 提交 PR 前

1. 保持命名一致：
   - Agent 版本统一使用 `post-loan-risk-eval-agent`
2. 如果修改了阈值、权重、规则或报告结构，请同步检查相关文档是否一致。
3. 如果修改了报告结构或字段定义，请同步检查 `README.md` 和 `agent/data/field_dictionary.json`。
4. mock 数据必须脱敏，不要提交真实客户数据、真实银行接口或密钥。

## 本地验证

提交前请运行 demo 验证：

```bash
python dryrun/run_demo.py
```

如果修改了引擎或 YAML 配置，请额外测试单个文件评估：

```bash
python agent/core/engine.py dataset/demo_doubtful.json
```

## 风格建议

- 优先通过 `agent/config/*.yaml` 调整规则，避免在 Python 代码或 Skill 文本中硬编码阈值。
- 保持“一票否决优先”的评估顺序。
- 不要让大模型文案改动影响运行时引擎的确定性评分结果。
- 文档保持简洁，路径和文件名需与仓库实际结构一致。

## 安全与敏感信息

- 不要提交 `.env`、`.env.*`、`*.secret`、凭据文件。
- 所有示例企业和标识符必须脱敏处理。
