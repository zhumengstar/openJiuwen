# 基于 Trae 搭建 moa-edp 理财推荐Skill 引擎运行环境

> 用途：在一台全新的 Windows 机器上，把本提示词逐段投喂给 Trae（或一次投喂），让 AI 代理自动完成环境安装与准备。
> 目标：完成基础软件安装与 jiuwenbox 沙箱容器就绪，为后续启动做准备。
> 路径约定：本文档中除 JDK/Maven/Docker 等系统软件路径外，所有项目路径均为相对于代码仓根目录的相对路径。

---

## 使用说明

1. 将本文档整体发给 Trae，或按阶段分段发送
2. 每阶段末尾有「验收标准」，要求代理逐项自检后再进入下一阶段
3. 代理遇到需要人工确认的操作（如 Docker Desktop 安装完成后重启）应明确暂停提示

---

## 阶段 0：环境预检（先做，不装任何东西）

```text
请先对这台 Windows 机器做环境预检，逐项检查并报告结果（列出：已具备 / 缺失 / 版本不符）：
1. JDK 21（运行 `java -version`，期望 21.x；也检查 C:\Program Files\Java\jdk-21* 是否存在）
2. Maven（运行 `mvn -v`，期望 3.9+；也检查 D:\Program Files\apache-maven-3.9.14）
3. Docker Desktop（运行 `docker version` 和 `docker ps`，确认 Linux 容器模式可用）
4. Python 3.10+（运行 `python --version`）
5. Node.js 20+ / npm（运行 `node -v`，仅页面演示需要，可标记为可选）
6. 网络连通性：能否访问 __YOUR_BASE_URL__（模型网关）和 https://registry.npmmirror.com
7. 已有容器：`docker ps -a` 查是否已有 jiuwenbox 相关容器
输出一张清单表格，缺失项按阶段 1-2 的顺序给出安装方案，等我确认后再执行安装。
```

---

## 阶段 1：基础软件安装

```text
请帮我安装以下基础软件（对预检中已具备的项跳过并说明）：

1. JDK 21：
   - 优先使用本机已有路径 C:\Program Files\Java\jdk-21.0.10；不存在则下载安装 Temurin JDK 21
   - 验证：`java -version` 输出 21.x

2. Maven 3.9.x：
   - 优先使用 D:\Program Files\apache-maven-3.9.14；不存在则下载解压 apache-maven-3.9.x 并配置
   - 验证：`mvn -v`

3. Docker Desktop for Windows：
   - 已安装则确认服务运行中（`docker ps` 不报错）
   - 未安装则提示我手动下载安装（安装后需重启系统，此步骤必须人工确认），
     并确认 WSL2 后端就绪、以 Linux 容器模式运行
   - 验证：`docker run --rm hello-world`（若网络受限可跳过此步，以 docker ps 可用为准）

4. Python 3.10+（宿主机）：
   - 运行 mock 脚本用（标准库即可），验证 `python --version`

5. Node.js 20+（可选，仅前端页面演示）：
   - 验证 `node -v`；缺失时提示我安装或标记跳过

注意：
- 安装路径若与默认不同，请记录实际路径供后续阶段引用
- 遇到需要管理员权限/UAC 弹窗的步骤，明确告诉我需要我手动点击什么
完成后输出安装结果汇总表。
```

---

## 阶段 2：沙箱环境（jiuwenbox 容器）

```text
请帮我准备 jiuwenbox 沙箱执行环境（Skill 引擎 SCRIPT 类脚本的运行沙箱）：

1. 确认 Docker Desktop 运行中
2. 检查本机是否已有 jiuwenbox 镜像与容器：
   - `docker images` 查找 jiuwenbox 相关镜像
   - `docker ps -a` 查找已停止的容器
   - 若已有容器则 `docker start` 启动它；记录容器 ID 与名称
3. 若没有任何 jiuwenbox 镜像，从本地 tar 包导入：
   - 镜像文件 jiuwenbox_latest.tar
   - 导入命令：`docker load -i <tar文件路径>/jiuwenbox_latest.tar`
   - 导入后确认：`docker images | findstr jiuwenbox` 应显示 jiuwenbox:latest
4. 容器启动后验证沙箱网关可达：
   - 确认容器内 8321 端口的沙箱网关服务在监听（`docker exec <容器> sh -c "ss -tlnp | grep 8321"`）
5. 记录容器 eth0 IP（后续 MCP 端点必需）：
   - `docker inspect <容器> --format "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}"`
   - 或 `docker exec <容器> sh -c "hostname -i"`
   - 假设为 `__YOUR_IP_ADDRESS__`，替换我后续命令中的该占位符
6. 检查容器内是否已有 Python + mcp 依赖（`docker exec <容器> python -c "import mcp"`）

验收标准：
- 容器 Up，网关 8321 监听
- 已记录容器 eth0 IP
输出沙箱环境就绪报告。
```

---
