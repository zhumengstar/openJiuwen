# doc/ — 交付文档索引

本目录为 FRC（Finance Report Creator）对外交付文档，HTML 格式，浏览器直接打开即可阅读。文中的环境地址、密钥均以占位符表示，实际值由交付方单独提供，不入仓。

## 文档导航

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [product-introduction.html](product-introduction.html) | 客户 / 决策层 | 产品定位、四大技术范式、核心闭环（取·写·验·留）、报告范围说明、系统架构、合作与落地 |
| [product-user-manual.html](product-user-manual.html) | 业务人员 / 管理员 | 角色与入口、报告生成全流程、智能体创建、Skill 生成、管理后台配置、常见问题 |
| [deployment-guide.html](deployment-guide.html) | 交付 / 运维 / 集成方 | 环境要求、两种部署形态（容器化 / 源码构建）步骤、**SDK 加固 jar 取件与装配（3.4）**、配置说明、验收清单、运维与回滚、离线环境、安全基线 |
| [sdk-api-reference.html](sdk-api-reference.html) | 客户研发 / 集成方 | SDK 七个 jar（`0.2.0`）的对外接口参考：依赖坐标、模块依赖图、按 jar 索引的类型清单、每个类型的签名与说明 |

## 部署脚本

部署脚本已迁至 [../tools/deploy/](../tools/deploy/)（不在本目录）：

| 脚本 | 用途 |
| --- | --- |
| [../tools/deploy/deploy-compose.sh](../tools/deploy/deploy-compose.sh) | 形态 A · 容器化部署（客户交付）：前置检查 → 配置校验 → 拉镜像 → 启动 → 灌种子 → 验收探针，幂等可重复执行 |
| [../tools/deploy/deploy-compose.ps1](../tools/deploy/deploy-compose.ps1) | 形态 A · Windows（Docker Desktop）版，与 Linux 流程七步对齐 |
| [../tools/deploy/deploy.sh](../tools/deploy/deploy.sh) | 形态 B · 源码构建部署（研发自建）：构建 lead jar 与前端 → 备份 → 覆盖 → 健康检查 + 自动回滚 |

> 脚本与 [deployment-guide.html](deployment-guide.html) 第三节一一对应，改动脚本需同步刷新该文档。

## 相关内容（不在本目录）

- 顶层概览与快速开始：[../README.md](../README.md)
- 部署编排与镜像构建：[../tools/deploy/](../tools/deploy/)
