/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.foundation.tool.mcp.client.OpenApiClient;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Header 感知的 OpenAPI 工具客户端（宿主侧，client-type: openapi-da）。
 *
 * <p>存在理由（core 缺口，详见技术文档《core OpenApiClient 问题与修复建议》）：
 * core 的 OpenApiClient ①不消费 McpServerConfig.authHeaders（静态头配置直接
 * 丢失）；②spec 声明的 in:header 参数在发送时不写 HTTP Header（POST 被错放进
 * JSON body）；③没有请求级动态头注入点。工具平台按 RFC-002 要求每次请求携带
 * X-Session-Id/X-Tenant-Id/X-Kb-Scope/X-Request-Id，三者缺一即 400。本类在
 * 工具执行窗口内从 {@link DaToolContextHolder} 取动态上下文写头；core 修复
 * 落地后本类可退役回 client-type: openapi。</p>
 *
 * <p>工具注册（spec 解析、工具卡、listTools）完全复用父类；本类只在 connect
 * 时额外建立发送侧操作索引（方法/路径/baseUrl/path 参数/header 参数，工具名
 * 推导算法与父类逐行对齐），callTool 按索引发请求。</p>
 *
 * @since 0.1.1
 */
public class DaOpenApiClient extends OpenApiClient {
    /**
     * 工具平台四必需头之会话头（RFC-002）。
     */
    public static final String HEADER_SESSION_ID = "X-Session-Id";

    /**
     * 工具平台四必需头之租户头（RFC-002）。
     */
    public static final String HEADER_TENANT_ID = "X-Tenant-Id";

    /**
     * 工具平台四必需头之 KB 作用域头（RFC-002）。
     */
    public static final String HEADER_KB_SCOPE = "X-Kb-Scope";

    /**
     * 工具平台四必需头之请求头（RFC-002）。
     */
    public static final String HEADER_REQUEST_ID = "X-Request-Id";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_TOOL_NAME_LENGTH = 64;

    private final McpServerConfig config;
    private final HttpClient httpClient = DaHttpClients.shared();
    private final Map<String, OperationSpec> operationIndex = new HashMap<>();

    /**
     * 以服务器配置构造客户端。
     *
     * @param config MCP 服务器配置（serverPath 为 OpenAPI 本地文件路径）
     */
    public DaOpenApiClient(McpServerConfig config) {
        super(config);
        this.config = config;
    }

    /**
     * 连接：父类完成工具注册后，自建发送侧操作索引。
     *
     * @param retryTimes retryTimes
     * @param timeout timeout
     * @return the result
     */
    @Override
    public boolean connect(int retryTimes, float timeout) {
        boolean isConnected = super.connect(retryTimes, timeout);
        operationIndex.clear();
        Map<String, Integer> usedNames = new HashMap<>();
        for (String rawPath : config.getServerPath().split(",")) {
            Map<String, Object> spec = loadConf(rawPath.trim());
            indexSpec(spec, rawPath.trim(), usedNames);
        }
        return isConnected;
    }

    /**
     * 断连：清空操作索引。
     *
     * @param timeout timeout
     * @return the result
     */
    @Override
    public boolean disconnect(float timeout) {
        operationIndex.clear();
        return super.disconnect(timeout);
    }

    /**
     * 调用工具：path 参数进 URL、spec 声明的 header 参数进 HTTP Header、
     * 静态 authHeaders 与动态上下文头随请求发出，其余参数按 core 同款语义
     * 进 query（GET）或 JSON body（非 GET）。
     *
     * @param toolName toolName
     * @param arguments arguments
     * @param timeout timeout in seconds（非正数禁用超时，与 core 基线一致）
     * @return the result
     * @throws Exception Exception
     */
    @Override
    public Object callTool(String toolName, Map<String, Object> arguments, float timeout) throws Exception {
        return send(toolName, arguments, timeout).body();
    }

    /**
     * 调用工具并保留 HTTP 状态（服务化工具据此区分成功与平台错误体）。
     *
     * @param toolName toolName
     * @param arguments arguments
     * @param timeout timeout in seconds（非正数禁用超时）
     * @return 状态码与响应体
     * @throws Exception Exception
     */
    public ServiceResponse send(String toolName, Map<String, Object> arguments, float timeout) throws Exception {
        OperationSpec operation = operationIndex.get(toolName);
        if (operation == null) {
            throw new IllegalArgumentException("OpenAPI tool not found: " + toolName);
        }
        Map<String, Object> args = arguments == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(arguments);
        String url = operation.substitutePathParams(args);
        Map<String, String> headerArgs = operation.extractHeaderArgs(args);
        HttpRequest.Builder builder =
                HttpRequest.newBuilder().uri(URI.create(url)).header("Content-Type", "application/json");
        if (Float.compare(timeout, McpServerConfig.NO_TIMEOUT) != 0 && timeout > 0) {
            builder.timeout(Duration.ofMillis(
                        BigDecimal.valueOf(timeout).multiply(BigDecimal.valueOf(1000)).longValue()));
        }
        config.getAuthHeaders().forEach(builder::header);
        headerArgs.forEach(builder::header);
        applyContextHeaders(builder);
        if ("GET".equals(operation.method())) {
            builder.uri(URI.create(appendQuery(url, args)));
            builder.GET();
        } else {
            builder.method(operation.method(),
                    HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(args), StandardCharsets.UTF_8));
        }
        HttpResponse<String> response =
                httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new ServiceResponse(response.statusCode(), response.body());
    }

    private void applyContextHeaders(HttpRequest.Builder builder) {
        DaToolContextHolder.get().ifPresent(context -> {
            builder.header(HEADER_SESSION_ID, context.sessionId());
            builder.header(HEADER_TENANT_ID, context.tenantId());
            builder.header(HEADER_KB_SCOPE, String.join(",", context.kbScope()));
            builder.header(HEADER_REQUEST_ID, UUID.randomUUID().toString());
        });
    }

    private void indexSpec(Map<String, Object> spec, String sourcePath, Map<String, Integer> usedNames) {
        String baseUrl = extractBaseUrl(spec);
        Map<String, Object> componentParams = extractComponentParams(spec);
        if (!(spec.get("paths") instanceof Map<?, ?> paths)) {
            return;
        }
        for (Map.Entry<String, ?> pathEntry : castMap(paths).entrySet()) {
            if (!(pathEntry.getValue() instanceof Map<?, ?> methods)) {
                continue;
            }
            indexOperations(castMap(methods), pathEntry.getKey(), baseUrl, componentParams, usedNames);
        }
    }

    private void indexOperations(Map<String, Object> methods, String path, String baseUrl,
            Map<String, Object> componentParams, Map<String, Integer> usedNames) {
        for (Map.Entry<String, Object> methodEntry : methods.entrySet()) {
            if (!(methodEntry.getValue() instanceof Map<?, ?> operationMap)) {
                continue;
            }
            Map<String, Object> operation = castMap(operationMap);
            String toolName = uniqueName(deriveBaseName(operation, methodEntry.getKey(), path), usedNames);
            operationIndex.put(toolName, new OperationSpec(methodEntry.getKey().toUpperCase(Locale.ROOT),
                    path, baseUrl, extractPathParamNames(path), extractHeaderParamNames(operation, componentParams)));
        }
    }

    private String extractBaseUrl(Map<String, Object> spec) {
        if (spec.get("servers") instanceof List<?> servers && !servers.isEmpty()
                && servers.get(0) instanceof Map<?, ?> server) {
            Object url = castMap(server).get("url");
            if (url != null) {
                return String.valueOf(url).replaceAll("/+$", "");
            }
        }
        Object explicitBaseUrl = config.getParams().get("base_url");
        return explicitBaseUrl == null ? "" : String.valueOf(explicitBaseUrl).replaceAll("/+$", "");
    }

    private static String deriveBaseName(Map<String, Object> operation, String httpMethod, String path) {
        Object operationId = operation.get("operationId");
        String baseName = operationId != null
                ? String.valueOf(operationId).split("__")[0]
                : String.valueOf(operation.getOrDefault("summary", httpMethod + "_" + path.replace('/', '_')));
        return baseName.length() > MAX_TOOL_NAME_LENGTH ? baseName.substring(0, MAX_TOOL_NAME_LENGTH) : baseName;
    }

    private static String uniqueName(String baseName, Map<String, Integer> usedNames) {
        int count = usedNames.merge(baseName, 1, Integer::sum);
        return count == 1 ? baseName : baseName + "_" + count;
    }

    private static List<String> extractPathParamNames(String pathTemplate) {
        List<String> params = new ArrayList<>();
        int start = pathTemplate.indexOf('{');
        while (start >= 0) {
            int end = pathTemplate.indexOf('}', start);
            if (end > start) {
                params.add(pathTemplate.substring(start + 1, end));
            }
            start = pathTemplate.indexOf('{', end + 1);
        }
        return params;
    }

    private static Map<String, Object> extractComponentParams(Map<String, Object> spec) {
        if (spec.get("components") instanceof Map<?, ?> components
                && castMap(components).get("parameters") instanceof Map<?, ?> params) {
            return castMap(params);
        }
        return Map.of();
    }

    private static List<String> extractHeaderParamNames(Map<String, Object> operation,
            Map<String, Object> componentParams) {
        List<String> names = new ArrayList<>();
        if (operation.get("parameters") instanceof List<?> params) {
            for (Object paramObj : params) {
                if (!(paramObj instanceof Map<?, ?> paramMap)) {
                    continue;
                }
                Map<String, Object> param = resolveParamRef(castMap(paramMap), componentParams);
                if ("header".equals(String.valueOf(param.get("in"))) && param.get("name") != null) {
                    names.add(String.valueOf(param.get("name")));
                }
            }
        }
        return names;
    }

    private static Map<String, Object> resolveParamRef(Map<String, Object> param,
            Map<String, Object> componentParams) {
        Object ref = param.get("$ref");
        if (ref instanceof String refStr) {
            String[] parts = refStr.split("/");
            Object resolved = componentParams.get(parts[parts.length - 1]);
            if (resolved instanceof Map<?, ?> resolvedMap) {
                return castMap(resolvedMap);
            }
        }
        return param;
    }

    private static String appendQuery(String url, Map<String, Object> args) {
        if (args.isEmpty()) {
            return url;
        }
        StringBuilder sb = new StringBuilder(url);
        sb.append(url.contains("?") ? "&" : "?");
        boolean isFirst = true;
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            if (!isFirst) {
                sb.append("&");
            }
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)).append("=")
                    .append(URLEncoder.encode(String.valueOf(entry.getValue()), StandardCharsets.UTF_8));
            isFirst = false;
        }
        return sb.toString();
    }

    private static Map<String, Object> castMap(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    /**
     * 工具调用的 HTTP 结果。
     *
     * @param status HTTP 状态码
     * @param body 响应体原文
     */
    public record ServiceResponse(int status, String body) {
        /**
         * 是否 2xx。
         *
         * @return 2xx 为 true
         */
        public boolean isSuccess() {
            return status >= 200 && status < 300;
        }
    }

    /**
     * 发送侧操作描述（方法/路径/参数分流面）。
     *
     * @param method HTTP 方法
     * @param path 路径模板
     * @param baseUrl 服务根地址
     * @param pathParams 路径参数名
     * @param headerParams spec 声明的 header 参数名
     */
    private record OperationSpec(String method, String path, String baseUrl, List<String> pathParams,
            List<String> headerParams) {

        private String substitutePathParams(Map<String, Object> args) {
            String resolved = path;
            for (String name : pathParams) {
                Object value = args.remove(name);
                if (value != null) {
                    resolved = resolved.replace("{" + name + "}",
                            URLEncoder.encode(String.valueOf(value), StandardCharsets.UTF_8));
                }
            }
            return baseUrl + resolved;
        }

        private Map<String, String> extractHeaderArgs(Map<String, Object> args) {
            Map<String, String> headers = new LinkedHashMap<>();
            for (String name : headerParams) {
                Object value = args.remove(name);
                if (value != null) {
                    headers.put(name, String.valueOf(value));
                }
            }
            return headers;
        }
    }
}
