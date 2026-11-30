# fin-mcp-server Dockerfile（通用 MCP 能力服务容器）
# 构建前需 mvn package 出 target/fin-mcp-server-0.2.0.jar（本地或 webhook 构建脚本 step_build_jars）
# context = tools/fin-mcp-server/（jar 在 target/）
FROM eclipse-temurin:17-jre
WORKDIR /app
# 凭证/默认源由运行时 env 注入（SEARCH_PROVIDER/PETAL_SEARCH_API_KEY/BOCHA_API_KEY），不入镜像
COPY target/fin-mcp-server-0.2.0.jar app.jar
EXPOSE 8085
ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-jar", "app.jar"]
