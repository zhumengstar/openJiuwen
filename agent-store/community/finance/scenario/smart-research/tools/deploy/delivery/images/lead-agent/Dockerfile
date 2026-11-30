# lead-agent 交付镜像 Dockerfile（构建上下文 = 本目录）
# 构建产物由交付包提供（app.jar + static/），客户侧无需 JDK / Maven / Node
# 与开发仓 agents/lead-agent/Dockerfile 的唯一差异：jar 从 app.jar 拷入（不再依赖 target/）
FROM eclipse-temurin:17-jre
WORKDIR /app
# pandoc（报告 docx 导出依赖，md→docx 外部进程）
# 全走清华源：apt 源（deb822 ubuntu.sources）+ pypi pypandoc-binary（含 pandoc 3.9 静态二进制）
# 基础镜像 eclipse-temurin:17-jre = Ubuntu 26.04(resolute)，python3.14
RUN sed -i 's|http://archive.ubuntu.com/ubuntu/|https://mirrors.tuna.tsinghua.edu.cn/ubuntu/|g; s|http://security.ubuntu.com/ubuntu/|https://mirrors.tuna.tsinghua.edu.cn/ubuntu/|g' /etc/apt/sources.list.d/ubuntu.sources \
 && apt-get update \
 && apt-get install -y --no-install-recommends python3-pip \
 && pip3 install --break-system-packages --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple pypandoc-binary \
 && P=$(find /usr/local/lib -name pandoc -type f | head -1) \
 && cp "$P" /usr/local/bin/pandoc && chmod +x /usr/local/bin/pandoc \
 && pip3 uninstall -y pypandoc-binary >/dev/null 2>&1 || true \
 && rm -rf /usr/local/lib/python3*/dist-packages/pypandoc* \
 && apt-get purge -y python3-pip >/dev/null 2>&1 || true \
 && apt-get autoremove -y >/dev/null 2>&1 || true \
 && rm -rf /var/lib/apt/lists/* \
 && pandoc --version | head -1
COPY app.jar /app/app.jar
COPY static /app/static
# 写作引擎配置（并行写作/取材分离/工具白名单/联网检索默认值；密钥由运行期外部配置覆盖 __YOUR_API_KEY__ / __YOUR_BASE_URL__）
COPY mvp-config.yaml /app/mvp-config.yaml
# 已发布子智能体模板种子（构建期准备的示例模板），启动时 @PostConstruct 导入
COPY seed/ /app/seed/
EXPOSE 8080
ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-jar", "app.jar"]
