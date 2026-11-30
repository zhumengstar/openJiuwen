/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * MCP 服务管理 Controller（批次B）。/registry/mcp-services CRUD + enabled 切换。
 * headers/env 敏感值 AES 加密入库，列表/详情脱敏返回。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/registry/mcp-services")
public class McpServiceController {
    private static final Logger log = LoggerFactory.getLogger(McpServiceController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final McpServiceEntityRepository repo;
    private final AesUtil aes;
    private final McpServiceRegistry registry;

    public McpServiceController(McpServiceEntityRepository repo, AesUtil aes, McpServiceRegistry registry) {
        this.repo = repo;
        this.aes = aes;
        this.registry = registry;
    }

    /**
     * 列表（headers/env 脱敏）。 
     *
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list() {
        return repo.findAll().stream().map(this::toView).toList();
    }

    /**
     * 创建。
     *
     * @param body 请求体。
     * @return 返回创建的结果。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        McpServiceEntity entity = fromBody(body, new McpServiceEntity());
        repo.save(entity);
        registry.reloadFromDb();
        log.info("MCP created: {}", entity.getName());
        return toView(entity);
    }

    /**
     * 更新。
     *
     * @param name 名称。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/{name}")
    public Map<String, Object> update(@PathVariable String name, @RequestBody Map<String, Object> body) {
        McpServiceEntity entity = repo.findById(name).orElseThrow();
        fromBody(body, entity);
        repo.save(entity);
        registry.reloadFromDb();
        return toView(entity);
    }

    /**
     * 删除。
     *
     * @param name 名称。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{name}")
    public Map<String, Object> delete(@PathVariable String name) {
        repo.deleteById(name);
        registry.reloadFromDb();
        return Map.of("ok", true);
    }

    /**
     * enabled 切换。 
     *
     * @param name 名称。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PutMapping("/{name}/enabled")
    public Map<String, Object> toggleEnabled(@PathVariable String name, @RequestBody Map<String, Object> body) {
        McpServiceEntity entity = repo.findById(name).orElseThrow();
        entity.setEnabled(Boolean.TRUE.equals(body.get("enabled")));
        repo.save(entity);
        registry.reloadFromDb();
        return Map.of("ok", true, "enabled", entity.isEnabled());
    }

    /**
     * 测试连通 + 鉴权：HTTP 系按 MCP 协议发 initialize POST（带鉴权头），验证 token 真实有效。 
     *
     * @param name 名称。
     * @return 返回处理结果。
     */
    @PostMapping("/{name}/test")
    public Map<String, Object> test(@PathVariable String name) {
        McpServiceEntity entity = repo.findById(name).orElseThrow();
        try {
            return "stdio".equals(entity.getTransport()) ? testStdio(entity) : testHttp(entity);
        } catch (java.net.ConnectException e) {
            return Map.of("ok", false, "message", "连接失败：无法连到 " + entity.getUrl());
        } catch (IllegalArgumentException | java.io.IOException e) {
            // 边界兜底：MCP 测试（URL 非法 / HTTP 调用失败 / 响应体不可读），统一返回失败提示
            return Map.of("ok", false, "message", "测试失败：" + e.getMessage());
        } catch (InterruptedException e) {
            return Map.of("ok", false, "message", "测试失败：请求被中断");
        }
    }

    /**
     * stdio 传输测试：只校验命令存在（纯文件系统探测，不启动子进程）。
     *
     * @param entity MCP 服务配置
     * @return 测试结果视图
     */
    private Map<String, Object> testStdio(McpServiceEntity entity) {
        String cmd = entity.getCommand();
        if (cmd == null || cmd.isBlank()) {
            return Map.of("ok", false, "message", "未配置 command");
        }
        boolean isAvailable = isCommandAvailable(cmd);
        return Map.of("ok", isAvailable, "message", isAvailable ? "命令存在，可启动" : "命令不在 PATH：" + cmd);
    }

    /**
     * HTTP 传输测试：按 MCP 协议发 initialize POST（带鉴权头），真正验证 token。
     *
     * @param entity MCP 服务配置
     * @return 测试结果视图
     * @throws java.io.IOException 网络/响应体读取失败
     * @throws InterruptedException 请求被中断
     */
    private Map<String, Object> testHttp(McpServiceEntity entity) throws java.io.IOException, InterruptedException {
        String url = entity.getUrl();
        if (url == null || url.isBlank()) {
            return Map.of("ok", false, "message", "未配置 url");
        }
        HttpProbe probe = buildInitRequest(entity);
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(5)).build();
        java.net.http.HttpResponse<String> resp = client.send(probe.request(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        int code = resp.statusCode();
        if (code == 401 || code == 403) {
            return Map.of("ok", false, "message", "鉴权失败（HTTP " + code + "），token/apiKey 无效或过期");
        }
        // 检查响应是否 JSON-RPC（MCP 协议响应）
        String body = resp.body();
        if (body != null && body.contains("jsonrpc")) {
            return Map.of("ok", true, "message", "连通正常，鉴权有效（MCP initialize 成功）");
        }
        // 非 JSON-RPC 响应但连接成功（200/404 等）
        return Map.of("ok", true, "message", "连通正常" + (probe.hasAuth() ? "（鉴权头已带）" : "") + "，HTTP " + code);
    }

    /**
     * 构造 MCP initialize 探测请求（JSON-RPC POST，带解密后的鉴权头）。
     *
     * @param entity MCP 服务配置
     * @return 请求 + 是否带了鉴权头
     */
    private HttpProbe buildInitRequest(McpServiceEntity entity) {
        // MCP initialize 请求体（JSON-RPC）
        String initPayload = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"framework-test\",\"version\":\"1.0\"}}}";
        java.net.http.HttpRequest.Builder reqBuilder = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(entity.getUrl())).timeout(java.time.Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                // Streamable HTTP 规范要求 Accept 同时接受 application/json 和 text/event-stream，
                // 否则 STATELESS/Streamable HTTP server（如示例 MCP 服务）返回 400（对齐 McpProbeUtil）
                .header("Accept", "application/json, text/event-stream")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(initPayload));
        // 带解密后的鉴权头
        boolean hasAuth = applyAuthHeaders(reqBuilder, aes.decrypt(entity.getHeaders()));
        return new HttpProbe(reqBuilder.build(), hasAuth);
    }

    /**
     * 把解密后的鉴权头写入请求；非 JSON 对象或解析失败时不写。
     *
     * @param reqBuilder 请求构造器
     * @param headersJson 鉴权头 JSON（可为 null/空白）
     * @return 是否至少写入了一个头
     */
    private static boolean applyAuthHeaders(java.net.http.HttpRequest.Builder reqBuilder, String headersJson) {
        if (headersJson == null || headersJson.isBlank()) {
            return false;
        }
        try {
            JsonNode headers = MAPPER.readTree(headersJson);
            if (headers.isObject()) {
                headers.fields().forEachRemaining(entry ->
                        reqBuilder.header(entry.getKey(), entry.getValue().asText()));
                return true;
            }
        } catch (JsonProcessingException ignored) {
            // 边界兜底：鉴权头 JSON 损坏时不带头继续探测（hasAuth=false）
        }
        return false;
    }

    /**
     * initialize 探测请求及其鉴权头状态。
     *
     * @param request 已构造的 HTTP 请求
     * @param hasAuth 是否带了解密后的鉴权头
     */
    private record HttpProbe(java.net.http.HttpRequest request, boolean hasAuth) {
    }

    /**
     * 判断命令是否可执行：含路径分隔符时按路径校验可执行位，否则在 PATH 各目录查找。
     * <p>纯文件系统探测，不启动子进程——避免由 CRUD 可写字段（command）驱动的进程执行。
     *
     * @param cmd 命令。
     * @return 返回布尔结果。
     */
    private static boolean isCommandAvailable(String cmd) {
        String c = cmd.trim();
        if (c.isEmpty()) {
            return false;
        }
        if (c.contains("/") || c.contains("\\")) {
            return java.nio.file.Files.isExecutable(java.nio.file.Paths.get(c));
        }
        List<String> exts = new java.util.ArrayList<>();
        exts.add("");
        String pathExt = System.getenv("PATHEXT");
        if (pathExt != null) {
            for (String e : pathExt.split(";")) {
                if (!e.isBlank()) {
                    exts.add(e.toLowerCase(Locale.ROOT));
                }
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) {
            return false;
        }
        for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String ext : exts) {
                if (java.nio.file.Files.isExecutable(java.nio.file.Paths.get(dir, c + ext))) {
                    return true;
                }
            }
        }
        return false;
    }

    // --- 转换 ---
    private Map<String, Object> toView(McpServiceEntity e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", e.getName());
        v.put("transport", e.getTransport());
        v.put("url", e.getUrl());
        v.put("command", e.getCommand());
        v.put("args", e.getArgs());
        v.put("cwd", e.getCwd());
        // 先解密再脱敏（库里存的是 AES 密文）
        v.put("env", maskJson(aes.decrypt(e.getEnv())));
        v.put("headers", maskJson(aes.decrypt(e.getHeaders())));
        v.put("timeoutS", e.getTimeoutS());
        v.put("roles", e.getRoles());
        v.put("shared", e.isShared());
        v.put("enabled", e.isEnabled());
        v.put("description", e.getDescription());
        return v;
    }

    /**
     * 从请求体填充 Entity（headers/env 加密）。 
     *
     * @param body 请求体。
     * @param entity 实体。
     * @return 返回源请求体的结果。
     */
    private McpServiceEntity fromBody(Map<String, Object> body, McpServiceEntity entity) {
        if (body.get("name") instanceof String name) {
            entity.setName(name);
        }
        if (body.get("transport") instanceof String transport) {
            entity.setTransport(transport);
        }
        if (body.get("url") instanceof String url) {
            entity.setUrl(url);
        }
        if (body.get("command") instanceof String command) {
            entity.setCommand(command);
        }
        if (body.get("args") != null) {
            entity.setArgs(body.get("args") instanceof String ? (String) body.get("args") : toJson(body.get("args"))
                    .orElse(null));
        }
        if (body.get("cwd") instanceof String cwd) {
            entity.setCwd(cwd);
        }
        // headers/env：JSON 字符串加密存
        if (body.get("headers") != null) {
            entity.setHeaders(encryptJson(body.get("headers")));
        }
        if (body.get("env") != null) {
            entity.setEnv(encryptJson(body.get("env")));
        }
        if (body.get("timeoutS") != null) {
            entity.setTimeoutS(toInt(body.get("timeoutS")));
        }
        if (body.get("roles") != null) {
            entity.setRoles(body.get("roles") instanceof String ? (String) body.get("roles") : toJson(body.get(
                    "roles")).orElse(null));
        }
        if (body.get("shared") != null) {
            entity.setShared(Boolean.TRUE.equals(body.get("shared")));
        }
        if (body.get("enabled") != null) {
            entity.setEnabled(Boolean.TRUE.equals(body.get("enabled")));
        }
        if (body.get("description") instanceof String description) {
            entity.setDescription(description);
        }
        return entity;
    }

    /**
     * JSON 对象脱敏：值含 token/key/secret 的掩码。 
     *
     * @param json JSON。
     * @return 返回脱敏JSON的结果。
     */
    private String maskJson(String json) {
        if (json == null || json.isBlank()) {
            return json;
        }
        try {
            JsonNode node = MAPPER.readTree(json);
            if (!node.isObject()) {
                return json;
            }
            Map<String, Object> masked = new LinkedHashMap<>();
            node.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                String val = entry.getValue().asText();
                if (key.toLowerCase(Locale.ROOT).matches(".*(token|key|secret|authorization).*") || val.length() > 12) {
                    masked.put(key, val.substring(0, Math.min(4, val.length())) + "****");
                } else {
                    masked.put(key, val);
                }
            });
            return toJson(masked).orElse(null);
        } catch (JsonProcessingException e) {
            return json;
        }
    }

    /**
     * JSON 值加密（整体加密，简单）。 
     *
     * @param obj 对象。
     * @return 返回加密JSON的结果。
     */
    private String encryptJson(Object obj) {
        String json = obj instanceof String ? (String) obj : toJson(obj).orElse(null);
        return aes.encrypt(json);
    }

    private Optional<String> toJson(Object obj) {
        try {
            return Optional.of(MAPPER.writeValueAsString(obj));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /**
     * 超时字段宽容解析：前端 InputNumber 送数字，旧客户端可能送字符串，都收。非法值回落 0。 
     *
     * @param v 参数 v。
     * @return 返回处理结果。
     */
    private static int toInt(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
