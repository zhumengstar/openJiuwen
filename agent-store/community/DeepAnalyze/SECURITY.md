# 安全策略

## 支持的版本

DeepAnalyze 目前处于快速迭代阶段，仅对**最新稳定版本**提供安全更新支持。

| 版本 | 支持状态 |
|------|----------|
| 最新 release（见 [Releases](https://github.com/leotangcw/DeepAnalyze/releases)） | ✓ 接收安全修复 |
| 旧 release | ✗ 请升级至最新版本 |
| main 分支 | 开发用，不建议生产部署 |

## 上报漏洞

**请不要通过公开 Issue 上报安全漏洞。**

请通过以下渠道私密上报：

- **邮箱**：tangchengwen@163.com
- **GitHub Security Advisory**：使用 GitHub 的 [ privately report a vulnerability ] 功能（仓库 Security 标签页）

上报时请包含：

1. **问题描述**：漏洞类型（SQL 注入 / XSS / RCE / 鉴权绕过等）
2. **影响范围**：受影响的组件（DA 后端 / 前端 / Hub / Worker）
3. **复现步骤**：从认证前/认证后分别说明
4. **PoC**：可附在邮件中（请勿公开发布）
5. **环境影响**：默认部署是否受影响，还是需要特定配置

## 响应时间

| 阶段 | 时长 |
|------|------|
| 确认收到上报 | 48 小时内 |
| 初步评估 | 5 个工作日内 |
| 修复发布 | 严重漏洞 14 天内，普通漏洞下一版本 |

修复完成后会在 [Releases](https://github.com/leotangcw/DeepAnalyze/releases) 中致谢上报人（除非你希望匿名）。

## 漏洞范围

**接受上报**：

- DA 后端 API 鉴权 / 授权漏洞
- 知识库隔离绕过（租户越权）
- LLM 提示注入导致的远程命令执行
- 文件上传 / 路径遍历
- Hub 的 JWT 签发 / 验证缺陷
- Worker 加入令牌 / SSH 私钥管理缺陷

**不在范围内**：

- 默认配置外的自定义部署引入的漏洞
- LLM 输出本身的「幻觉」（非安全问题）
- 第三方上游组件的漏洞（请直接上报至上游项目）
- 拒绝服务（DoS）需要特殊网络条件的非通用攻击

## 安全配置建议

生产部署请参见 [`README.md`](README.md) 与 [`docs/`](docs/) 中的部署章节，重点：

- `JWT_SECRET` / `JWT_REFRESH_SECRET` 必须使用强随机值
- Hub 生产部署必须配置 RS256 keypair（参见 [README-distribution.md](../DeepAnalyze-Hub/README-distribution.md)）
- 首次启动后立即修改默认 admin 密码
- 反向代理启用 HTTPS / TLS
- 数据库连接走专用网络，不暴露公网
