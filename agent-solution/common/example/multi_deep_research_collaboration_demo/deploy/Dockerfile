FROM eclipse-temurin:17-jre

WORKDIR /app

RUN groupadd --system --gid 10001 agent \
    && useradd --system --uid 10001 --gid agent --home-dir /app --shell /usr/sbin/nologin agent \
    && mkdir -p /app/config /app/target/research-collaboration-workspaces /app/logs \
    && chown -R 10001:10001 /app

COPY --chown=10001:10001 app.jar /app/app.jar

EXPOSE 18098
USER 10001:10001

ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-jar", "/app/app.jar"]
CMD ["--spring.profiles.active=redis-checkpointer", "--spring.config.additional-location=optional:file:/app/config/"]
