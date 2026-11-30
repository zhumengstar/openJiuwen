# IntentAgent Builder 0.1.1 发布验证报告

## 1. 结论

`0.1.1` 的公开发布范围为**单标签、闭集 Intent 分类**。发布候选已完成本地代码、
制品、离线回归、隐私和凭据检查，且目标仓库 CI/CD 的质量、安全和许可证门禁已通过。
本报告记录当前的 `ready-to-tag` 结论；只有在最终提交上创建
`finance-intent-agent-builder-v0.1.1` 注释标签并回填制品事实后，版本才成为正式发布。

本结论不扩大为 OOD / `NO_MATCH`、多机 Workspace Service、跨机器会话数据面或知识准备
管理能力的承诺。

## 2. 发布对象与证据

| 项目 | 事实 |
| --- | --- |
| Python 包 | `openjiuwen-finance-intent-agent-builder==0.1.1` |
| 联合公共依赖 | `openjiuwen-finance-builder-base==0.1.0` |
| 发布分支 | `codex/release-intent-agent-builder-v0.1.1` |
| 发布状态 | `ready-to-tag` |
| 发布标签 | `finance-intent-agent-builder-v0.1.1`（待创建） |
| 质量门禁记录 | 目标仓库 CI/CD 已通过；本地证据和标签待办见 [发布检查清单](../checklist.md) |
| 发布元数据 | [Release Manifest](../manifest.yml) |

## 3. 已验证范围

| 检查 | 结果 | 公开证据 |
| --- | --- | --- |
| WebUI 自动化测试 | PASS，`138 passed` | [发布检查清单](../checklist.md) |
| 静态检查 | PASS，`ruff check src tests` 无问题 | [发布检查清单](../checklist.md) |
| wheel / sdist 构建 | PASS | [发布检查清单](../checklist.md) |
| 干净环境安装烟测 | PASS，`pip check` 通过，六个正式模块和 WebUI 可导入 | [发布检查清单](../checklist.md) |
| 离线 E2E 回归 | PASS，`5 passed, 1 skipped`，含断连取消级联回归 | [发布检查清单](../checklist.md) |
| 目标仓库全量回归 | 由 CI/CD 执行；本地未完成全量联网依赖路径 | [发布检查清单](../checklist.md) |

## 4. 安全、隐私与风险边界

- Secret 扫描和隐私 / 专有数据扫描均为 PASS；公开仓库不分发实验样本、原始运行记录或
  受控归档路径。
- 本地隔离环境的依赖扫描发现 13 项已知漏洞。Maintainer 已接受该例外仅适用于本次联合
  发布，且目标仓库 CI/CD 已复核相应安全、许可证和质量门禁；这不构成后续版本的先例。
- 依赖例外的组件、有效期、能力限制和重新评估条件，以
  [发布检查清单](../checklist.md#供应链临时风险例外) 与
  [Release Manifest](../manifest.yml) 为唯一准则。

## 5. 标签前待办

1. 在最终提交创建并推送注释标签 `finance-intent-agent-builder-v0.1.1`；
2. 在 [Release Manifest](../manifest.yml) 回填最终提交、制品名和 SHA256；
3. 让 Release Notes、制品和标签相互链接。
