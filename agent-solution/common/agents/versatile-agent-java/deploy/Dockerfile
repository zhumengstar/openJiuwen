# adapter-versatile-agent-java 运行时镜像
#
# 构建前须先在构建机（Linux/Windows 均可）完成 Maven 打包，推荐在 Linux 直接：
#   bash deploy/build-jar.sh
# 或手工执行：
#   mvn -f common/agent-runtime-ext-java/pom.xml            clean install -DskipTests
#   mvn -f common/agents/versatile-agent-java/pom.xml        clean package -DskipTests
#
# 构建命令（在 common/agents/versatile-agent-java 目录，即以本项目为构建上下文）：
#   bash deploy/build-image.sh
# 等价于：
#   docker build -t adapter-versatile-agent-java:latest -f deploy/Dockerfile .
#
# 说明：不使用 apt-get（规避国内 ECS 构建常见的 GPG/慢速失败），
# 也不从外部镜像复制 curl（避免额外拉取镜像失败）。
# 健康检查改用基础镜像自带的 bash /dev/tcp 做端口探测，零外部依赖。

FROM eclipse-temurin:21-jre-jammy

WORKDIR /app
COPY target/adapter-versatile-agent-java-*-exec.jar app.jar

ENV VERSATILE_AGENT_PORT=8191
EXPOSE 8191

HEALTHCHECK --interval=10s --timeout=5s --retries=8 --start-period=90s \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8191' || exit 1

# -Dlogback.configurationFile：让 logback 自初始化阶段就直接采用本应用的配置（BUG 191 问题1）。
# application.yml 的 logging.config 只在 Spring Boot 启动到 LoggingApplicationListener 时才接管；
# 在那之前 logback 已经自初始化过一次，会扫到依赖链上 agent-core-java jar 根目录的 logback.xml，
# 从而先创建出 run/interface/performance 三个 0 字节日志文件（随后被 Spring Boot 重置但文件已留下）。
# 这个 JVM 参数把自初始化也指向 logback-versatile.xml，容器内彻底不产生日志文件。
ENTRYPOINT ["java", "-Dlogback.configurationFile=logback-versatile.xml", "-jar", "/app/app.jar"]
