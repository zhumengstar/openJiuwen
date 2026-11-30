/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 数据库配置后处理器 — 在自动配置前读 {@code config/database.yml}，把 MySQL/MinIO/Redis
 * 连接信息注入 Environment（优先级：环境变量 > 本文件 > application.yml 的 H2 默认）。
 * 
 * <p><b>未配 DB</b>（无文件 / {@code db.enabled=false}）时不注入 → datasource 走 application.yml
 * 的 H2 内存默认 → 框架总能启动（不连 MySQL、不初始化 MySQL 表）。
 * <b>配好 MySQL</b>（系统设置→数据库配置 生成 config/database.yml）→ 重启 → 切 MySQL 持久化，
 * ddl-auto:update 自动建表。
 * 
 * <p><b>注入 placeholder 变量而非直接 spring.datasource.*</b>：application.yml 里
 * {@code spring.datasource.url=${DB_URL:h2默认}}，本处理器注入 {@code DB_URL} 等变量，
 * 占位符解析时 env > 文件 > 默认 —— 保证 docker 的 env {@code DB_URL} 仍最高优先级。
 * 
 * <p>注册：{@code META-INF/spring/org.springframework.boot.env.EnvironmentPostProcessor.imports}。
 *
 * @since v1.0.0
 */
public class DatabaseConfigPostProcessor implements EnvironmentPostProcessor {
    private static final Logger log = LoggerFactory.getLogger(DatabaseConfigPostProcessor.class);

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String configFile = environment.getProperty("DB_CONFIG_FILE", "config/database.yml");
        File file = new File(configFile);
        if (!file.exists()) {
            log.info("DatabaseConfig: no config file at {} → using H2 in-memory default (app will start without MySQL)",
                    configFile);
            return;
        }
        Map<String, Object> props = new LinkedHashMap<>();
        try (FileInputStream in = new FileInputStream(file)) {
            Map<String, Object> root = new Yaml().load(in);
            if (root == null) {
                root = Map.of();
            }
            applyDb(root, props, configFile);
            applyMinio(root, props);
            applyRedis(root, props);
        } catch (IOException | YAMLException e) {
            // 边界兜底：文件读取 IOException + SnakeYAML 解析 YAMLException，配置加载失败回落 H2 默认
            log.warn("DatabaseConfig: failed to load {} → falling back to H2 default: {}", configFile, e.getMessage());
            return;
        }
        applyPropertySource(environment, props);
    }

    /**
     * 注入数据库连接变量：db.enabled=true 且有 url 时切 mysql，否则保持 H2 默认。
     *
     * @param root 配置文件根节点
     * @param props 待注入变量表
     * @param configFile 配置文件路径（仅日志）
     */
    private void applyDb(Map<String, Object> root, Map<String, Object> props, String configFile) {
        Map<String, Object> db = asMap(root.get("db"));
        boolean isEnabled = Boolean.TRUE.equals(db.get("enabled"));
        if (isEnabled && db.get("url") != null && !String.valueOf(db.get("url")).isBlank()) {
            props.put("DB_URL", String.valueOf(db.get("url")));
            putIfPresent(props, "DB_USERNAME", db.get("username"));
            putIfPresent(props, "DB_PASSWORD", db.get("password"));
            props.put("framework.db.mode", "mysql");
            log.info("DatabaseConfig: MySQL config loaded from {} → mode=mysql (restart applies)", configFile);
            return;
        }
        log.info("DatabaseConfig: db.enabled={} → staying on H2 in-memory default", isEnabled);
    }

    /**
     * 注入 MinIO 变量：application.yml 的 minio.* 用 ${MINIO_*:默认} 占位符；
     * 文件用 camelCase（accessKey/secretKey），与前端/Controller 一致。
     *
     * @param root 配置文件根节点
     * @param props 待注入变量表
     */
    private void applyMinio(Map<String, Object> root, Map<String, Object> props) {
        Map<String, Object> minio = asMap(root.get("minio"));
        putIfPresent(props, "MINIO_ENDPOINT", minio.get("endpoint"));
        putIfPresent(props, "MINIO_ACCESS_KEY", minio.get("accessKey"));
        putIfPresent(props, "MINIO_SECRET_KEY", minio.get("secretKey"));
        putIfPresent(props, "MINIO_BUCKET", minio.get("bucket"));
    }

    /**
     * 注入 Redis 变量（补7-3 预留，当前 redis autoconfig exclude，注入无副作用）。
     *
     * @param root 配置文件根节点
     * @param props 待注入变量表
     */
    private void applyRedis(Map<String, Object> root, Map<String, Object> props) {
        Map<String, Object> redis = asMap(root.get("redis"));
        putIfPresent(props, "spring.data.redis.host", redis.get("host"));
        putIfPresent(props, "spring.data.redis.port", redis.get("port"));
        Object redisPwd = redis.get("password");
        if (redisPwd != null && !String.valueOf(redisPwd).isEmpty()) {
            props.put("spring.data.redis.password", String.valueOf(redisPwd));
        }
    }

    /**
     * 非空才注入（值为 null 不写入，保持原「有才注入」语义）。
     *
     * @param props 待注入变量表
     * @param key 变量名
     * @param value 变量值（null 时跳过）
     */
    private static void putIfPresent(Map<String, Object> props, String key, Object value) {
        if (value != null) {
            props.put(key, String.valueOf(value));
        }
    }

    /**
     * 把文件配置插到 systemEnvironment 之后：env 变量仍最高优先级（docker DB_URL 不受影响），
     * 文件高于 yaml 默认。
     *
     * @param environment 环境
     * @param props 已收集的变量表（空则不注入）
     */
    private static void applyPropertySource(ConfigurableEnvironment environment, Map<String, Object> props) {
        if (props.isEmpty()) {
            return;
        }
        MapPropertySource source = new MapPropertySource("databaseConfigFile", props);
        PropertySource<?> sysEnv = environment.getPropertySources().get("systemEnvironment");
        if (sysEnv != null) {
            environment.getPropertySources().addAfter("systemEnvironment", source);
        } else {
            environment.getPropertySources().addFirst(source);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        if (o instanceof Map) {
            return (Map<String, Object>) o;
        }
        return Map.of();
    }
}
