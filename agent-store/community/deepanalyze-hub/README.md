# DeepAnalyze-Hub

**The multi-Worker control plane for [DeepAnalyze](https://github.com/leotangcw/DeepAnalyze).**

[English](#english) · [中文](#中文)

---

## English

DeepAnalyze-Hub (Hub) manages a fleet of DeepAnalyze Worker instances: organization tree with permission delegation, worker lifecycle (join tokens, heartbeat, upgrades, rollbacks), RBAC, enterprise skill packages, cross-org skill sharing with approval workflow, a security gateway, recommended-config propagation, and monitoring. It runs on Bun + Hono with a separate PostgreSQL database, exposing all APIs under the `/api/v1/` prefix.

> **Full system introduction (DA + Hub, with screenshots):** see [`DeepAnalyze` repo → docs/DeepAnalyze-v1.0.0-系统介绍-2026-07-30.html`](https://github.com/leotangcw/DeepAnalyze/blob/main/docs/DeepAnalyze-v1.0.0-系统介绍-2026-07-30.html)

### Key capabilities

- **Worker lifecycle** — join tokens, registration approval, heartbeat monitoring, deactivate, upgrade, rollback, backup management.
- **Organization tree** — hierarchical orgs with delegated administration; permissions flow down the tree.
- **RBAC** — super_admin / org_admin / user roles with 22 fine-grained permissions; API keys with scoped access.
- **Enterprise skill packages** — publish, version, subscribe, kill/unkill, deprecate skills; skill workflow with canary and audit.
- **Cross-org sharing** — initiate sharing, approval workflow, revoke; controlled propagation across organization boundaries.
- **Marketplace** — skill submissions, admin review, approve/reject/deprecate workflow.
- **Security gateway** — three-layer content filtering: Word Engine (keywords) + Regex Engine + Decision Engine (LLM); fail-open on filter failure.
- **Recommended config** — versioned config templates, global / org-scoped, push to workers, ack tracking.
- **Models & providers** — upload model manifests and blobs, bundle images, manage providers and host servers.
- **Monitoring** — overview dashboard, per-worker history, security scan and rule management.

### Architecture

```
DeepAnalyze-Hub/           # Control plane (port 22000, /api/v1/)
├── src/
│   ├── routes/            # ~60 routes: auth/workers/config/orgs/users/rbac/
│   │                      #          skills/marketplace/sharing/models/
│   │                      #          monitoring/security
│   ├── services/          # Worker lifecycle, config propagation, RBAC,
│   │                      # skill workflow, security gateway
│   └── store/             # PostgreSQL (separate DB from DA)
└── frontend/              # React + BrowserRouter, 13 pages
```

### Tech stack

- **Backend:** Hono on Bun. PostgreSQL (separate database from DA).
- **Frontend:** React, BrowserRouter, 13 admin pages.
- **Auth:** JWT (RS256 default, HS256 transition supported), MFA, SSO, API keys.

### Quick start

```bash
git clone https://github.com/leotangcw/DeepAnalyze-Hub.git
cd DeepAnalyze-Hub
bun install
cp .env.example .env          # adjust PG_* and JWT secrets
bun run src/main.ts           # starts on http://localhost:22000
```

The first startup creates an `admin` account. Set `ADMIN_PASSWORD` in `.env` to choose its password; if it is not set, a random password is generated and printed once in the startup log. Change the password after the first login.

### Documentation

- **System introduction (DA + Hub):** [`DeepAnalyze` repo](https://github.com/leotangcw/DeepAnalyze/blob/main/docs/DeepAnalyze-v1.0.0-系统介绍-2026-07-30.html)
- **Distribution & config reference:** [`README-distribution.md`](README-distribution.md)
- **DeepAnalyze (Worker):** [`DeepAnalyze`](https://github.com/leotangcw/DeepAnalyze)

### License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).

---

## 中文

DeepAnalyze-Hub(简称 Hub)是 [DeepAnalyze](https://github.com/leotangcw/DeepAnalyze) 的多 Worker 控制面:组织树与权限下发、Worker 生命周期(加入令牌、心跳、升级、回滚)、RBAC、企业技能包、跨组织技能共享审批、安全网关、推荐配置下发、监控。基于 Bun + Hono,独立 PostgreSQL 数据库,所有 API 在 `/api/v1/` 前缀下。

> **完整系统介绍(DA + Hub,含截图):** 见 [`DeepAnalyze` 仓库 → docs/DeepAnalyze-v1.0.0-系统介绍-2026-07-30.html`](https://github.com/leotangcw/DeepAnalyze/blob/main/docs/DeepAnalyze-v1.0.0-系统介绍-2026-07-30.html)

### 核心能力

- **Worker 生命周期** — 加入令牌、注册审批、心跳监控、停用、升级、回滚、备份管理。
- **组织树** — 层级组织,权限逐级下发,支持委托管理。
- **RBAC** — super_admin / org_admin / user 三类角色,22 项细粒度权限;API Key 作用域限制。
- **企业技能包** — 发布、版本、订阅、kill/unkill、下架;技能工作流含灰度与审计。
- **跨组织共享** — 发起共享、审批流程、撤销;跨组织边界的受控传播。
- **技能市场** — 技能提交、管理员审核、批准/拒绝/下架工作流。
- **安全网关** — 三层内容过滤:Word Engine(关键词)+ Regex Engine + Decision Engine(LLM 决策);过滤失败 fail-open。
- **推荐配置** — 版本化配置模板,全局/组织作用域,下发到 Worker,ack 跟踪。
- **模型与 Provider** — 上传模型清单和 blob,打包镜像,管理 provider 和主机服务。
- **监控** — 总览仪表盘、单 Worker 历史、安全扫描与规则管理。

### 架构

```
DeepAnalyze-Hub/           # 控制面(端口 22000,/api/v1/ 前缀)
├── src/
│   ├── routes/            # ~60 路由:auth/workers/config/orgs/users/rbac/
│   │                      #         skills/marketplace/sharing/models/
│   │                      #         monitoring/security
│   ├── services/          # Worker 生命周期、配置下发、RBAC、
│   │                      # 技能工作流、安全网关
│   └── store/             # PostgreSQL(独立 DB,与 DA 分开)
└── frontend/              # React + BrowserRouter,13 个页面
```

### 技术栈

- **后端:** Hono on Bun。PostgreSQL(与 DA 独立)。
- **前端:** React、BrowserRouter、13 个管理页面。
- **认证:** JWT(默认 RS256,支持 HS256 过渡)、MFA、SSO、API Key。

### 快速开始

```bash
git clone https://github.com/leotangcw/DeepAnalyze-Hub.git
cd DeepAnalyze-Hub
bun install
cp .env.example .env          # 调整 PG_* 和 JWT 密钥
bun run src/main.ts           # 启动在 http://localhost:22000
```

首次启动会创建 `admin` 管理员账号。可在 `.env` 中设置 `ADMIN_PASSWORD` 指定初始密码;未设置时系统会随机生成并在启动日志中打印一次。首次登录后请立即修改密码。

### 文档

- **系统介绍(DA + Hub):** [`DeepAnalyze` 仓库](https://github.com/leotangcw/DeepAnalyze/blob/main/docs/DeepAnalyze-v1.0.0-系统介绍-2026-07-30.html)
- **分发与配置参考:** [`README-distribution.md`](README-distribution.md)
- **DeepAnalyze(Worker):** [`DeepAnalyze`](https://github.com/leotangcw/DeepAnalyze)

### 许可证

Apache License 2.0 — 见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。
