# fin-mcp-server 交付镜像 Dockerfile（构建上下文 = 本目录）
# 构建产物由交付包提供（app.jar），客户侧无需 JDK / Maven
FROM eclipse-temurin:17-jre
WORKDIR /app
# 凭证/默认源由运行时 env 注入（SEARCH_PROVIDER/PETAL_SEARCH_API_KEY/BOCHA_API_KEY），不入镜像
COPY app.jar /app/app.jar
EXPOSE 8085
ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-jar", "app.jar"]
