/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.config;

import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import io.minio.errors.MinioException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import javax.sql.DataSource;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 数据库配置 Controller（文件型）。
 * 
 * <p>读/写 {@code config/database.yml}（MySQL/MinIO/Redis 连接信息）+ 测试连通性。
 * <b>不注入任何 JPA Repository</b> → H2 模式 / DB 异常时本端点仍可用（系统设置→数据库配置
 * 是配 DB 的入口，必须在 DB 不可用时也能访问）。
 * 
 * <p>修改配置不运行时切换 datasource（EntityManagerFactory 启动时构建，不可热重建），
 * 需重启 lead-agent 生效。密码明文存文件（靠 OS 权限保护，同 application.yml/env 惯例），
 * GET 返回脱敏（{@code ****}），PUT 时遇 {@code ****} 保留原密码。
 * 
 * <ul>
 *   <li>{@code GET /admin/database-config} — 读配置（脱敏）+ 实时连接状态</li>
 *   <li>{@code PUT /admin/database-config} — 保存配置（写文件，重启生效）</li>
 *   <li>{@code POST /admin/database-config/test-mysql} — 测试 MySQL 连通</li>
 *   <li>{@code POST /admin/database-config/test-minio} — 测试 MinIO 连通</li>
 *   <li>{@code POST /admin/database-config/test-redis} — 测试 Redis 端口可达（TCP）</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/admin/database-config")
public class DatabaseConfigController {
    private static final Logger log = LoggerFactory.getLogger(DatabaseConfigController.class);
    private static final String MASK = "****";

    private final DataSource dataSource;
    private final String configFile;
    private final String dbMode;

    public DatabaseConfigController(DataSource dataSource,
                                    @Value("${DB_CONFIG_FILE:config/database.yml}") String configFile,
                                    @Value("${framework.db.mode:h2}") String dbMode) {
        this.dataSource = dataSource;
        this.configFile = configFile;
        this.dbMode = dbMode;
    }

    @PostConstruct
    void logMode() {
        log.info("DatabaseConfigController: current db mode = {}", dbMode);
    }

    /**
     * 读配置（脱敏）+ 实时状态。 
     *
     * @return 返回获取的结果。
     */
    @GetMapping
    public Map<String, Object> get() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("config", readFileMasked());
        resp.put("status", currentStatus());
        return resp;
    }

    /**
     * 保存配置（写文件，重启生效）。 
     *
     * @param body 请求体。
     * @return 返回保存的结果。
     */
    @PutMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> body) {
        try {
            writeFile(body);
            log.info("DatabaseConfig saved to {} (restart lead-agent to apply)", configFile);
            return Map.of("ok", true, "message", "配置已保存，重启 lead-agent 后生效");
        } catch (IOException | YAMLException e) {
            // 边界兜底：写配置文件（File 流 IOException + SnakeYAML 序列化 YAMLException）
            log.warn("DatabaseConfig save failed: {}", e.getMessage());
            return Map.of("ok", false, "message", "保存失败：" + e.getMessage());
        }
    }

    /**
     * 测试 MySQL 连通（5s 超时，独立线程防 DriverManager 卡死）。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/test-mysql")
    public Map<String, Object> testMysql(@RequestBody Map<String, Object> body) {
        String url = str(body.get("url"));
        String username = str(body.get("username"));
        String password = str(body.get("password"));
        return withTimeout(() -> {
            try (Connection c = DriverManager.getConnection(url, username, password)) {
                String product = c.getMetaData().getDatabaseProductName();
                String version = c.getMetaData().getDatabaseProductVersion();
                return Map.of("ok", true, "message", "连接成功：" + product + " " + version, "dbProduct", (Object) product);
            } catch (SQLException e) {
                // 边界兜底：跨进程 MySQL 连接测试（JDBC 异常族为 SQLException）
                return Map.of("ok", false, "message", "连接失败：" + rootMsg(e));
            }
        }, 5, "MySQL 连接超时（5s）");
    }

    /**
     * 测试 MinIO 连通（bucketExists）。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/test-minio")
    public Map<String, Object> testMinio(@RequestBody Map<String, Object> body) {
        String endpoint = str(body.get("endpoint"));
        String accessKey = str(body.get("accessKey"));
        String secretKey = str(body.get("secretKey"));
        String bucket = str(body.get("bucket"));
        try {
            MinioClient client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
            boolean isExists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            return Map.of("ok", true, "message", isExists ? "连接成功，bucket 已存在" : "连接成功，bucket 不存在（上传时自动创建）");
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException
                 | IllegalArgumentException e) {
            // 边界兜底：MinIO SDK bucketExists（MinioException 族 + IO + 鉴权/摘要算法）+ endpoint 非法入参
            return Map.of("ok", false, "message", "连接失败：" + rootMsg(e));
        }
    }

    /**
     * 测试 Redis 端口可达（TCP，redis autoconfig 未启，仅测连通；auth-ping 待补7-3）。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/test-redis")
    public Map<String, Object> testRedis(@RequestBody Map<String, Object> body) {
        String host = str(body.get("host"));
        int port = body.get("port") instanceof Number ? ((Number) body.get("port")).intValue() : 6379;
        return withTimeout(() -> {
            try (SocketChannel ch = SocketChannel.open()) {
                ch.socket().connect(new InetSocketAddress(host, port), 5000);
                return Map.of("ok", true, "message", "Redis 端口可达：" + host + ":" + port);
            } catch (IOException e) {
                // 边界兜底：跨进程 Redis 端口连接测试（TCP 连接异常族为 IOException）
                return Map.of("ok", false, "message", "连接失败：" + rootMsg(e));
            }
        }, 5, "Redis 连接超时（5s）");
    }

    // ── 内部 ──

    private Map<String, Object> currentStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        // mode 从活的数据源 URL 推导（mysql/h2），比 framework.db.mode 标记更准
        // （env DB_URL 或外部 application.yml 直接配 MySQL 时，标记可能未置 mysql）
        try (Connection c = dataSource.getConnection()) {
            String url = c.getMetaData().getURL();
            boolean isMysql = url != null && url.contains("mysql");
            status.put("mode", isMysql ? "mysql" : "h2");
            status.put("connected", true);
            status.put("url", url);
            status.put("dbProduct", c.getMetaData().getDatabaseProductName());
        } catch (SQLException e) {
            // 边界兜底：活数据源连接状态探测（JDBC 异常族为 SQLException）
            status.put("mode", dbMode);
            status.put("connected", false);
            status.put("error", rootMsg(e));
        }
        return status;
    }

    /**
     * 读 config/database.yml，密码字段脱敏。文件不存在返回默认空模板。 
     *
     * @return 返回处理结果。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> readFileMasked() {
        File file = new File(configFile);
        if (!file.exists()) {
            Map<String, Object> tmpl = new LinkedHashMap<>();
            tmpl.put("db", mapOf(Arrays.asList("enabled", false, "url", "", "username", "", "password", "")));
            tmpl.put("minio", mapOf(Arrays.asList("endpoint", "http://localhost:9010", "accessKey", "",
                    "secretKey", "", "bucket", "skills")));
            tmpl.put("redis", mapOf(Arrays.asList("enabled", false, "host", "localhost", "port", 6379,
                    "password", "")));
            return tmpl;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            Map<String, Object> m = new Yaml().load(in);
            if (m == null) {
                m = new LinkedHashMap<>();
            }
            // 脱敏密码字段
            maskField(asMap(m.get("db")), "password");
            maskField(asMap(m.get("minio")), "secretKey");
            maskField(asMap(m.get("redis")), "password");
            return m;
        } catch (IOException | YAMLException e) {
            // 边界兜底：读配置文件（File 流 IOException + SnakeYAML 解析 YAMLException）
            log.warn("read config failed: {}", e.getMessage());
            return Map.of("error", rootMsg(e));
        }
    }

    /**
     * 写 config/database.yml。遇 {@code ****} 保留原密码（避免脱敏值覆盖）。 
     *
     * @param body 请求体。
     * @throws IOException 读写配置文件失败。
     */
    @SuppressWarnings("unchecked")
    private void writeFile(Map<String, Object> body) throws IOException {
        File file = new File(configFile);
        Map<String, Object> existing = new LinkedHashMap<>();
        if (file.exists()) {
            try (FileInputStream in = new FileInputStream(file)) {
                Map<String, Object> loaded = new Yaml().load(in);
                if (loaded != null) {
                    existing = loaded;
                }
            }
        }
        Map<String, Object> db = mergeSection(asMap(body.get("db")), asMap(existing.get("db")), "password");
        Map<String, Object> minio = mergeSection(asMap(body.get("minio")), asMap(existing.get("minio")), "secretKey");
        Map<String, Object> redis = mergeSection(asMap(body.get("redis")), asMap(existing.get("redis")), "password");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("db", db);
        out.put("minio", minio);
        out.put("redis", redis);

        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (FileWriter w = new FileWriter(file)) {
            new Yaml().dump(out, w);
        }
    }

    /**
     * 合并：body 为准，但 secretKey 为 {@code ****} 时保留 existing 的原值。 
     *
     * @param body 请求体。
     * @param existing 现有。
     * @param secretField 密钥字段。
     * @return 返回合并章节的结果。
     */
    private Map<String, Object> mergeSection(Map<String, Object> body, Map<String, Object> existing,
            String secretField) {
        Map<String, Object> merged = new LinkedHashMap<>(body);
        Object secret = body.get(secretField);
        if (secret == null || MASK.equals(secret) || String.valueOf(secret).isBlank()) {
            // 未改密码 → 保留原值
            if (existing.get(secretField) != null) {
                merged.put(secretField, existing.get(secretField));
            }
        }
        return merged;
    }

    private void maskField(Map<String, Object> section, String field) {
        Object v = section.get(field);
        if (v != null && !String.valueOf(v).isEmpty()) {
            section.put(field, MASK);
        }
    }

    private Map<String, Object> mapOf(List<Object> kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.size(); i += 2) {
            m.put(String.valueOf(kv.get(i)), kv.get(i + 1));
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        if (o instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) o);
        }
        return new LinkedHashMap<>();
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private String rootMsg(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getMessage() == null ? e.getClass().getSimpleName() : c.getMessage();
    }

    private Map<String, Object> withTimeout(Callable<Map<String, Object>> task, int timeoutSec, String timeoutMsg) {
        ExecutorService ex = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "db-config-test");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, throwable) ->
                    log.error("DB config test thread {} terminated", thread.getName(), throwable));
            return t;
        });
        try {
            Future<Map<String, Object>> f = ex.submit(task);
            return f.get(timeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return Map.of("ok", false, "message", timeoutMsg);
        } catch (InterruptedException e) {
            return Map.of("ok", false, "message", "测试被中断：" + rootMsg(e));
        } catch (ExecutionException | RejectedExecutionException e) {
            // 边界兜底：异步任务提交失败或 Callable 内部抛异常（已包装为 ExecutionException）
            return Map.of("ok", false, "message", "测试异常：" + rootMsg(e));
        } finally {
            ex.shutdownNow();
        }
    }
}
