# tools/deploy 速查

三条交付线与对应入口。选错线是部署问题的高频来源——先对表，再动手。

| 线 | 目录 / 入口 | 适用 | 目标机需要 |
|---|---|---|---|
| **形态 A · 容器化交付** | `delivery/` + `deploy-compose.sh`（Windows：`deploy-compose.ps1`） | 客户 / 交付环境 | 仅 Docker |
| **形态 B · 源码构建** | `deploy.sh` + `start-lead.sh` | 研发 / 内网自建 | JDK17 + Maven + Node |
| **纯 jar 交付线** | `delivery-lite/` | 指定版本适配（轻量客户） | 见该目录自身文档 |

## delivery/ 与 delivery-lite/ 的关系（别拿错）

- `delivery/` 是**容器线**：编排（`docker-compose.yml`）+ 镜像构建上下文 + 外置配置 + 种子。
  仓内是**模板**——`images/` 下只有 `Dockerfile`；`app.jar` / `static/` 等构建产物不入 git，
  由 `build-delivery-package.sh` 在构建机注入后整体拷给客户（客户机只需 Docker）。
- `delivery-lite/` 是**纯 jar 线**（指定版本适配）：不交付容器与前端、认证由客户提供，
  三方件按目标环境独立调整，口径以该目录自身 README 为准。
- 两线产物不互通：容器线的 jar 进镜像（`COPY`），lite 线的 jar 直接交付。

## 入口脚本

| 脚本 | 用途 |
|---|---|
| `deploy-compose.sh` / `deploy-compose.ps1` | 形态 A 一键部署：前置检查 → 交付包完整性 → `.env` 必填闸（含模型三项）→ build/up → 健康 → 灌种子 → 验收探针（含登录冒烟） |
| `build-delivery-package.sh` | 形态 A 产物组装：fat jar + 前端 dist + 配置/种子 → `delivery/images/`（含体积闸与 static 层级校验） |
| `deploy.sh` / `start-lead.sh` | 形态 B 裸机部署与进程管理（备份 / 回滚 / 健康检查） |
| `build-images.sh` / `build-images-local.sh` | 构建业务镜像；两棵树同构可跑（`-pl` 只列 reactor 在场模块） |
| `build-push-images.sh` | 增量构建并推送镜像（按模块在场性自动裁剪） |
| `install-sdk-jars.sh` | frc-sdk 单 jar 取件装配到 m2（坐标见 `sdk-release.conf`，占位符 fail-closed） |
| `deploy-docker.sh` + `docker-compose.test.yml` | 测试环境容器线（配 `env.test.example`） |
| `docker-compose.local.yml` | 本地开发编排 |

## 易踩的硬约定

- **static/ 层级**：管理面 dist → `static/` 根；用户面 dist → `static/user/`。手工摆产物漏了
  `user/` 这层，用户面直接 404。
- **构建产物不入 git**：从仓库直接 `docker compose build` 会停在「缺构建产物」——先跑
  `build-delivery-package.sh`（或在能构建的树上手工等价组装）。
- **种子账号密码**：固定为 `delivery/seed/user-rows.sql` 预置哈希（值与改密方式见
  `delivery/INIT.md` §5），与 `.env` 的 `JWT_DEFAULT_PASSWORD` 无关；重灌 SQL 会重置回预置密码。
