# WealthPilot-java All-in-One 镜像（后端 + 两台 MCP + 前端 SPA，单容器）
#
# 目标环境：银行内网 linux/arm64 + Docker 18.09（老版本）
#  - 运行层 python:3.12-slim-bookworm（arm64），apt 装 OpenJDK 17 / supervisor / tzdata / curl；
#  - fat jar 由本机 mvn package 产出后 COPY 进镜像（openjiuwen SDK 等全部依赖已打进
#    BOOT-INF/lib，镜像内零 Maven、目标机零安装）；
#  - 前端在 node:20-alpine 段构建，VITE_API_TOKEN 构建期烧入（与 WEALTHPILOT_API_TOKEN 一致）；
#  - 依赖源全部走国内镜像（debian 清华 / pip 清华 / npm npmmirror）。
#
# 构建上下文由 deploy/build-image-remote.sh 组装成干净目录（app/ frontend/ mcp/ skills/ deploy/），
# 无需 .dockerignore；本文件位于 deploy/Dockerfile，构建命令：
#   docker build --platform linux/arm64 --build-arg VITE_API_TOKEN=... -f deploy/Dockerfile .

# ---------- 阶段 1：前端 ----------
FROM node:20-alpine AS frontend-builder
WORKDIR /build
RUN npm config set registry https://registry.npmmirror.com
COPY frontend/package.json frontend/package-lock.json ./
# npm ci 按 lockfile 精确安装；lockfile 与 package.json 不同步时回退 npm install
RUN npm ci --no-audit --no-fund || npm install --no-audit --no-fund
COPY frontend/ ./
# 前端 token 构建期烧入（frontend/src/api.ts 读 import.meta.env.VITE_API_TOKEN，
# 无 UI 输入/存储路径——必须与运行时 WEALTHPILOT_API_TOKEN 保持一致）
ARG VITE_API_TOKEN=change-me-in-env
ENV VITE_API_TOKEN=${VITE_API_TOKEN}
RUN npm run build

# ---------- 阶段 2：运行层 ----------
FROM python:3.12-slim-bookworm
LABEL org.opencontainers.image.title="wealthpilot-java" \
      org.opencontainers.image.description="WealthPilot all-in-one: Spring Boot backend + wealth-mcp (customer/product) + SPA, managed by supervisord"

# apt 换清华源（bookworm deb822 格式；兼容旧 sources.list）
RUN if [ -f /etc/apt/sources.list.d/debian.sources ]; then \
      sed -i 's|deb.debian.org|mirrors.tuna.tsinghua.edu.cn|g; s|security.debian.org|mirrors.tuna.tsinghua.edu.cn|g' /etc/apt/sources.list.d/debian.sources; \
    elif [ -f /etc/apt/sources.list ]; then \
      sed -i 's|deb.debian.org|mirrors.tuna.tsinghua.edu.cn|g; s|security.debian.org|mirrors.tuna.tsinghua.edu.cn|g' /etc/apt/sources.list; \
    fi
# OpenJDK 17（跑 fat jar）/ supervisor（三进程管理）/ tzdata（Asia/Shanghai）/ curl（HEALTHCHECK 与诊断）
RUN apt-get update && apt-get install -y --no-install-recommends \
      openjdk-17-jre-headless supervisor tzdata curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# Python 依赖（构建期装好，目标机离线可用；全部为 pure-python 或有 arm64 wheel）
ARG PYPI_INDEX=https://pypi.tuna.tsinghua.edu.cn/simple
COPY mcp/wealth-mcp/requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir -i ${PYPI_INDEX} -r /tmp/requirements.txt && rm /tmp/requirements.txt

# 应用资产（构建上下文由 build-image-remote.sh stage，路径即 stage 后布局）
COPY app/wealthpilot-boot.jar /app/wealthpilot-boot.jar
COPY mcp/wealth-mcp /app/mcp/wealth-mcp
COPY --from=frontend-builder /build/dist /app/frontend/dist
COPY skills /app/skills

# 进程管理与诊断
COPY deploy/supervisord.conf /etc/supervisor/conf.d/supervisord.conf
COPY deploy/entrypoint.sh deploy/diagnose.sh /app/
RUN chmod +x /app/entrypoint.sh /app/diagnose.sh

# 卷挂载点（run.sh 挂宿主目录；data 未挂载时 entrypoint 播种镜像内置样例）
RUN mkdir -p /app/data /app/db /app/logs

# 运行时默认值（全部可被 --env-file 覆盖）
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    PYTHONIOENCODING=utf-8 \
    WEALTH_DATA_SOURCE=excel \
    WEALTH_EXCEL_PATH=/app/data/wealth_profile.xlsx \
    WEALTHPILOT_DB_PATH=/app/db/wealthpilot-java.db \
    WEALTHPILOT_SKILLS_DIR=/app/skills \
    WEALTHPILOT_FRONTEND_DIST=/app/frontend/dist \
    MCP_CUSTOMER_URL=http://localhost:3101/mcp \
    MCP_PRODUCT_URL=http://localhost:3102/mcp \
    WEALTHPILOT_ACCESS_LOG=true \
    WEALTHPILOT_LOG_DIR=/app/logs \
    WEALTHPILOT_LOG_FILE=/app/logs/backend-app.log \
    WEALTH_MCP_LOG_LEVEL=info

EXPOSE 8000
# 后端容器内 JVM 启动 ~30-60s，start-period 放宽到 120s
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
  CMD curl -sf http://127.0.0.1:8000/api/health || exit 1

ENTRYPOINT ["/app/entrypoint.sh"]
