# IntentAgent Builder 0.1.1 发布检查清单

本清单只记录本次公开发布的可验证事实。`PASS`、`FAIL`、`BLOCKED`、`NOT_RUN` 与
`APPROVED EXCEPTION` 不互相替代；除已被 Maintainer 明确接受、且在本清单中限定范围和
有效期的例外外，任何 `FAIL` 或 `BLOCKED` 均阻断标签和发布。目标仓库的 CI/CD 已通过；
正式发布仍需在最终提交上创建注释标签并回填制品事实。

## 范围与事实

- [x] 版本范围已冻结为单标签、闭集 Intent 分类。
- [x] 发布决定已由 Maintainer 记录为 GO（限闭集范围）。
- [x] OOD / `NO_MATCH` 与其他非目标能力已明确延期至 `0.1.2`。
- [x] 包版本、元数据、README 和 Release Notes 均声明 `0.1.1`。

## 代码与制品

| 检查 | 状态 | 证据 |
| --- | --- | --- |
| WebUI 自动化测试 | PASS | `138 passed`，发布候选工作树执行 |
| Ruff | PASS | `ruff check src tests` 无问题 |
| 构建 wheel / sdist | PASS | `openjiuwen-finance-builder-base==0.1.0` 与 `openjiuwen-finance-intent-agent-builder==0.1.1` 均已构建成功 |
| 干净环境安装烟测 | PASS | 新建隔离环境从 wheel 安装；`pip check` 通过，六个正式模块及 WebUI 导入通过 |
| 离线 E2E 回归 | PASS | `tests/orchestrator/test_e2e_acceptance.py`：`5 passed, 1 skipped`；含断连取消级联回归 |
| 目标仓库全量回归 | NOT_RUN（交由 CI/CD） | 本地执行到约 5% 后主动停止；后续会进入创建临时环境并联网安装生成制品的外部依赖路径，最终全量质量门禁以目标仓库流水线结果为准 |

## 安全、许可证与隐私

| 检查 | 状态 | 要求 |
| --- | --- | --- |
| Secret 扫描 | PASS | 未发现真实凭据；命中的测试哨兵均为脱敏固定值且只用于泄露防护断言 |
| 隐私 / 专有数据扫描 | PASS | 未分发实验样本、原始运行记录或受控归档路径；测试中的虚构路径仅覆盖拒绝逻辑 |
| 依赖与许可证 | APPROVED EXCEPTION（CI/CD 复核） | 隔离环境 SBOM 183 组件；`pip-audit` 发现 4 个依赖共 13 项已知漏洞。Maintainer 已明确接受其仅限本次三包发布的临时风险；流水线须复核依赖、许可证与安全策略 |
| 制品内容检查 | PASS | wheel 205 文件；wheel / sdist 未含 `.env`、`.tmp`、日志或二进制实验产物 |

### 供应链临时风险例外

- **接受人和有效期**：Maintainer 于 2026-08-31 明确接受本次扫描到的全部 13 项
  依赖漏洞，且只适用于本次联合发布的 `openjiuwen-finance-builder-base==0.1.0`、
  `openjiuwen-finance-scheduling-agent-builder==0.1.0` 与
  `openjiuwen-finance-intent-agent-builder==0.1.1`。这不是漏洞修复，也不构成后续版本的
  先例。
- **扫描结果**：`aiomysql==0.2.0` 1 项、`fastmcp==2.14.7` 2 项、
  `starlette==0.46.2` 9 项、`diskcache==5.6.3` 1 项。`fastmcp` 的可用修复版本
  `3.2.0` 超出 `openjiuwen==0.1.16` 声明的 `<3.0` 兼容范围；其余修复同样需要在
  上游和运行时组合中完成兼容性验证。
- **能力边界**：Intent Builder 继续仅支持单标签、闭集 Intent 分类；不得启用 MCP
  OAuth Proxy、OpenAPI Provider，或接收用户可控的 MCP/OpenAPI 端点及配置。
- **后续要求**：任一后续发布、依赖升级、面向公网部署或扩大运行能力前，必须重新完成
  漏洞评估和兼容性验证。SBOM 和本地扫描输出为发布审计证据，不随源代码制品分发；目标
  仓库 CI/CD 将重新执行其配置的安全、许可证和质量扫描。

## 发布动作

- [x] 目标仓库 CI/CD 的质量、安全和许可证门禁通过。
- [ ] Release Manifest 填入制品名、SHA256 和发布提交。
- [ ] 创建并推送 `finance-intent-agent-builder-v0.1.1` 注释标签。
- [ ] 发布说明、制品和标签互相链接。
