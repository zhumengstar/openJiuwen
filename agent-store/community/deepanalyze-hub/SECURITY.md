# 安全策略

## 支持的版本

DeepAnalyze Hub 目前处于快速迭代阶段，仅对**最新稳定版本**提供安全更新支持。

| 版本 | 支持状态 |
|------|----------|
| 最新 release（见 [Releases](https://github.com/leotangcw/DeepAnalyze-Hub/releases)） | ✓ 接收安全修复 |
| 旧 release | ✗ 请升级至最新版本 |
| main 分支 | 开发用，不建议生产部署 |

## 上报漏洞

**请不要通过公开 Issue 上报安全漏洞。**

请通过以下渠道私密上报：

- **邮箱**：tangchengwen@163.com
- **GitHub Security Advisory**：仓库 Security 标签页的 [ privately report a vulnerability ] 功能

上报时请包含：

1. **问题描述**：漏洞类型（鉴权绕过 / SQL 注入 / JWT 伪造 / 信息泄露等）
2. **影响范围**：Hub 哪个子系统（认证 / Worker 管理 / 配置下发 / Skill marketplace / 模型仓库 / SSH 部署）
3. **复现步骤**：API 调用序列，需要的最低权限
4. **PoC**：可附在邮件中（请勿公开发布）
5. **环境影响**：默认部署是否受影响

## 响应时间

| 阶段 | 时长 |
|------|------|
| 确认收到上报 | 48 小时内 |
| 初步评估 | 5 个工作日内 |
| 修复发布 | 严重漏洞（鉴权绕过 / RCE / SSH 私钥泄露）14 天内，普通漏洞下一版本 |

修复完成后会在 [Releases](https://github.com/leotangcw/DeepAnalyze-Hub/releases) 中致谢上报人（除非你希望匿名）。

## 漏洞范围

**接受上报**：

- Hub API 鉴权 / 授权漏洞（任意端点缺少 jwtAuth、跨租户越权）
- JWT 签发 / 验证缺陷（RS256 实现错误、kid 混淆等）
- Worker 加入令牌（join_token）弱点
- SSH 私钥存储 / 使用中的泄露风险（`ssh_key_encrypted` 列）
- 配置下发（config_versions）的数据完整性问题
- Skill marketplace 审批 / 分发的注入漏洞
- 模型仓库上传的路径遍历 / 任意文件写入
- 数据库迁移导致的权限提升

**不在范围内**：

- 默认配置外的自定义部署引入的漏洞
- 第三方上游组件的漏洞（bcrypt、Hono、pgvector 等，请直接上报至上游项目）
- Hub 镜像构建时的供应链漏洞（请上报至 GitHub Actions 或 Docker Hub）

## 安全配置建议

生产部署参见 [`README-distribution.md`](README-distribution.md)，重点：

- **RS256 必配**：生产环境必须设置 `HUB_JWT_PUBLIC_KEY_PATH` / `HUB_JWT_PRIVATE_KEY_PATH`
- **HS256 过渡**：升级时设置 `HUB_HS256_TRANSITION_UNTIL` 为升级日 + 30 天，过期后置空
- **`HUB_DATA_KEY`**：生产环境必须设置独立高熵字符串，不要复用 `JWT_SECRET`
- **`JWT_SECRET` / `JWT_REFRESH_SECRET`**：必须使用强随机值（`openssl rand -hex 32`）
- **PostgreSQL**：使用专用网络，不暴露公网；启用 TLS 连接
- **SSH 部署**：限定 Hub 出站 SSH 到 Worker 主机网络，使用专用 keypair
- **首启**：立即修改默认 admin 密码（控制台输出会提示生成的随机密码）
