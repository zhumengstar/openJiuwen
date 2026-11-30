# 部署脚本说明

## 文件结构

```
dryrun/scripts/
├── deploy.sh              # 主部署脚本（在仓库内，随代码版本控制）
├── webhook-handler.sh     # WebHook 引导脚本
├── nginx/
│   └── smart-research.conf  # Nginx 配置模板
└── README.md
```

## 前置依赖

- **Docker**：用于在容器内构建前端（Node.js 18-alpine 镜像）
- **Nginx**：提供静态文件服务
- **Git**：拉取代码
- **JDK 17**：`/path/to/jdk-17`（lead-agent jar 构建 + 运行）
- **Maven 3.9.x**：`/path/to/maven`（部署脚本首次自动下载安装，或手动安装）
- **~/.m2 上游制品**：agent-core-java(0.1.14)/agent-runtime-java(0.1.1)系列 + a2a-sdk，需首次人工 rsync 同步（见 auto-deploy.md §bootstrap）

## 部署链路概述

部署采用「引导脚本 + 部署脚本」协同的自动化模式，脚本随仓库版本管理。

具体接入信息（部署机地址、部署分支、WebHook 配置、监听端口等）请联系运维获取。

## 部署脚本能力

- **增量判定**：对比上次部署 commit，按改动路径决定需构建哪些组件。
- **前端构建**：Docker 容器内构建 admin / user / Vue 前端，产出后同步到静态资源目录（前端不重启 lead）。
- **后端构建与部署**：Java 改动时 Maven 构建 lead-agent jar，覆盖部署目录后调用启动脚本重启，并做健康检查，失败自动回滚备份 jar。
- **Nginx 更新**：同步 Nginx 配置并重载。
- **按目录隔离增量**：改动按目录隔离，改一个组件不触发其他；新增子 agent 按同一模式扩展「构建 + 部署」两步。

## 手动部署

```bash
bash /path/to/project/webhook-handler.sh
```

## 日志

```bash
tail -f /path/to/project/logs/smart-research-deploy.log
```
