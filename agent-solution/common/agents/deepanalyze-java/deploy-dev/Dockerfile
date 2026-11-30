# deepanalyze-java 开发分支运行时镜像
#
# 构建前按 core(develop) -> runtime(develop) -> solution(common) 的顺序完成源码构建：
#   mvn -f agent-core-java/pom.xml clean install -Dmaven.test.skip=true
#   mvn -f agent-runtime-java/pom.xml clean install -DskipTests
#   mvn -f agent-solution/common/agent-core-ext-java/pom.xml clean install -DskipTests
#   mvn -f agent-solution/common/agent-runtime-ext-java/pom.xml clean install -DskipTests
#   mvn -f agent-solution/common/agents/deepanalyze-java/pom.xml clean package -DskipTests
#
# 构建命令（在 common/agents/deepanalyze-java 目录，即以本项目为构建上下文）：
#   docker build -t deepanalyze-java:dev -f deploy-dev/Dockerfile .
#
# 镜像组合策略（对齐 edp 先例）：python:3.11-slim 基座 + 复制 Temurin 自包含 JRE 与 Node 运行时，
# 全程不使用 apt-get（规避国内 ECS 构建常见的 GPG/慢速失败）。

FROM eclipse-temurin:21-jre-jammy AS jdk
FROM node:22-bookworm-slim AS nodejs

FROM python:3.11-slim

WORKDIR /app

# 自包含 JRE 随镜像携带，无需 apt 安装 java
COPY --from=jdk /opt/java/openjdk /opt/java/openjdk
# 插件 JS 工具运行时；仅复制可执行文件，不安装 npm 或插件依赖
COPY --from=nodejs /usr/local/bin/node /usr/local/bin/node
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"

# 数据分析常用的 Python 库（bash / python3 -c 读表格、算统计时用；10-20 实测 M23：镜像里没有，模型改走笨办法）。
# PIP_INDEX_URL 可在构建时换成内网或国内镜像源，例如 --build-arg PIP_INDEX_URL=https://repo.huaweicloud.com/repository/pypi/simple
ARG PIP_INDEX_URL=
RUN pip install --no-cache-dir ${PIP_INDEX_URL:+--index-url $PIP_INDEX_URL} pandas openpyxl

COPY engine/target/deepanalyze-engine-*-exec.jar app.jar
# 场景级 governance 覆盖目录（DaGuardrailAssembler 从 WORKDIR 的 scenarios/ 扫描合并取严）
COPY scenarios/ /app/scenarios/

# 非 root 运行（评审整改：降低容器逃逸/文件误写影响面）；
# 工作目录与技能本地目录归 da 用户（容器内可写路径均以 /app 与 /tmp 为界）
RUN groupadd --system da && useradd --system --gid da --home /app da \
  && mkdir -p /app/data /app/skills && chown -R da:da /app
# 构建期自检：单文件复制的 node 若缺库或 glibc 漂移在此立即暴露，避免运行期静默降级为无插件工具
RUN node --version
USER da

ENV SERVER_PORT=8192

EXPOSE 8192

# 健康检查打 Agent Card 端点（edp 先例）；Python 为原生基础，无需 curl
HEALTHCHECK --interval=10s --timeout=5s --retries=8 --start-period=90s \
  CMD python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8192/.well-known/agent-card.json', timeout=3)"

# -Dlogback.configurationFile：让 logback 自初始化阶段就直接采用本应用配置，
# 避免扫到 agent-core-java jar 根目录的 logback.xml 而落 run/interface/performance 日志文件。
ENTRYPOINT ["java", "-Dlogback.configurationFile=classpath:logback-da.xml", "-jar", "/app/app.jar"]
