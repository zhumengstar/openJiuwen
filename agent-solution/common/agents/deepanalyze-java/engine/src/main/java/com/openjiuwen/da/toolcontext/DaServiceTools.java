/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.da.tools.DaJson;
import com.openjiuwen.da.tools.ToolArgs;
import com.openjiuwen.da.tools.ToolMount;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.tools.ToolOutput;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 服务化工具挂载：工具组服务、知识服务的 OpenAPI 工具以原名挂成 DA 工具。
 *
 * <p>不走 {@code deepanalyze.mcps}：core 把 mcps 工具以 {@code mcp_{服务名}_{工具名}} 暴露给模型
 * （AbilityManager.appendMcpToolInfos），与提示词、权限护栏、前端和原始 DA 的工具名都对不上。
 * 本类按描述文件逐个接口建工具（工具卡取自 openapi-da 客户端的 listTools，四个上下文头是
 * {@code $ref} 参数，core 生成入参时跳过，模型看不到），调用经 {@link DaOpenApiClient} 发出并带
 * 四个上下文头。</p>
 *
 * <p>规则：{@code params[base_url]} 为空的服务不挂载（部署未提供该服务）；{@code params[include_tools]}
 * 非空时只挂名单内的接口；多个服务提供同名工具时取清单里靠前的服务；与 agent 上已挂载工具同名的
 * 接口跳过（DA 实现优先）。描述文件可用
 * {@code classpath:}，启动时落到临时文件（core 只读本地文件）。</p>
 *
 * @since 0.1.3
 */
public final class DaServiceTools {
    /**
     * 服务根地址参数键（与 DaOpenApiClient 一致）。
     */
    public static final String PARAM_BASE_URL = "base_url";

    /**
     * 挂载名单参数键（逗号分隔，空 = 描述文件内全部接口）。
     */
    public static final String PARAM_INCLUDE_TOOLS = "include_tools";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaServiceTools.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CLASSPATH_PREFIX = "classpath:";
    private static final float LIST_TIMEOUT_SECONDS = 10f;
    private static final int ERROR_TEXT_LIMIT = 2000;

    final List<Tool> tools;

    private DaServiceTools(List<Tool> tools) {
        this.tools = List.copyOf(tools);
    }

    /**
     * 不挂任何服务化工具。
     *
     * @return 空集合
     */
    public static DaServiceTools none() {
        return new DaServiceTools(List.of());
    }

    /**
     * 解析各服务的描述文件并建工具（启动期一次；客户端与工具实例进程内共享）。
     *
     * @param services 服务清单（client-type 固定按 openapi-da 处理）
     * @return 服务化工具集合
     */
    public static DaServiceTools load(List<McpServerConfig> services) {
        List<Tool> tools = new ArrayList<>();
        Set<String> loaded = new HashSet<>();
        for (McpServerConfig service : services == null ? List.<McpServerConfig>of() : services) {
            Object baseUrl = service.getParams().get(PARAM_BASE_URL);
            if (baseUrl == null || String.valueOf(baseUrl).isBlank()) {
                // 与前端、平台一起部署时这说明接线漏了：模型少了这些工具，对话照常、不报错，只能靠这条日志发现
                List<String> missing = declaredToolNames(service);
                LOGGER.warn("tool service {} not mounted: base_url empty, {} tool(s) unavailable to the model {}; "
                        + "set its address (DA_TOOL_PLATFORM_URL / DA_KNOWLEDGE_SERVICE_URL), see /ready",
                        service.getServerName(), missing.size(), missing);
                continue;
            }
            DaOpenApiClient client = new DaOpenApiClient(withLocalSpec(service));
            if (!client.connect(0, LIST_TIMEOUT_SECONDS)) {
                throw new IllegalStateException("tool service spec invalid: " + service.getServerName());
            }
            Set<String> include = includeSet(service);
            float timeout = service.getCallTimeoutSeconds() == null
                    ? McpServerConfig.NO_TIMEOUT : service.getCallTimeoutSeconds().floatValue();
            List<String> names = new ArrayList<>();
            for (Object card : client.listTools(LIST_TIMEOUT_SECONDS)) {
                if (!(card instanceof ToolCard toolCard)
                        || !(include.isEmpty() || include.contains(toolCard.getName()))) {
                    continue;
                }
                if (!loaded.add(toolCard.getName())) {
                    LOGGER.info("tool service {} tool {} skipped: provided by an earlier service",
                            service.getServerName(), toolCard.getName());
                    continue;
                }
                tools.add(new ServiceTool(toolCard, client, timeout));
                names.add(toolCard.getName());
            }
            LOGGER.info("tool service {} loaded base_url={} tools={}", service.getServerName(), baseUrl, names);
        }
        return new DaServiceTools(tools);
    }

    /**
     * 挂到 agent：与已挂载工具同名的跳过（DA 实现优先，告警留痕）。
     *
     * @param agent 目标 agent
     */
    public void attach(DeepAgent agent) {
        Set<String> existing = agent.getAgent().getAbilityManager().getTools().keySet();
        for (Tool tool : tools) {
            String name = tool.getCard().getName();
            if (existing.contains(name)) {
                LOGGER.warn("tool service tool {} skipped: a DA tool with the same name is mounted", name);
                continue;
            }
            ToolMount.mount(agent.getAgent(), tool);
        }
    }

    private static McpServerConfig withLocalSpec(McpServerConfig service) {
        String spec = service.getServerPath() == null ? "" : service.getServerPath().trim();
        if (!spec.startsWith(CLASSPATH_PREFIX)) {
            return service;
        }
        String resource = "/" + spec.substring(CLASSPATH_PREFIX.length()).replaceFirst("^/+", "");
        try (InputStream in = DaServiceTools.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("tool service spec not found: " + spec);
            }
            String suffix = resource.substring(Math.max(resource.lastIndexOf('.'), 0));
            Path local = Files.createTempFile("da-tool-service-", suffix);
            local.toFile().deleteOnExit();
            Files.copy(in, local, StandardCopyOption.REPLACE_EXISTING);
            McpServerConfig copy = McpServerConfig.builder().serverId(service.getServerId())
                    .serverName(service.getServerName()).serverPath(local.toString())
                    .clientType(service.getClientType()).params(new LinkedHashMap<>(service.getParams())).build();
            copy.setAuthHeaders(service.getAuthHeaders());
            copy.setCallTimeoutSeconds(service.getCallTimeoutSeconds());
            return copy;
        } catch (IOException ex) {
            throw new IllegalStateException("tool service spec unreadable: " + spec, ex);
        }
    }

    /**
     * 描述文件声明的工具名（各接口的 operationId，受挂载名单约束）；只用于没挂载时的告警，读不出来回空。
     *
     * @param service 服务配置
     * @return 工具名
     */
    static List<String> declaredToolNames(McpServerConfig service) {
        String spec = service.getServerPath();
        if (spec == null || spec.isBlank()) {
            // 没配描述文件：只是告警里列不出工具名，不能因此让启动失败
            return List.of();
        }
        Set<String> include = includeSet(service);
        List<String> names = new ArrayList<>();
        try {
            JsonNode paths = MAPPER.readTree(Path.of(withLocalSpec(service).getServerPath()).toFile()).path("paths");
            paths.forEach(methods -> methods.forEach(operation -> {
                String name = operation.path("operationId").asText("");
                if (!name.isEmpty() && (include.isEmpty() || include.contains(name))) {
                    names.add(name);
                }
            }));
        } catch (IOException | IllegalStateException | IllegalArgumentException ex) {
            LOGGER.debug("tool service {} spec not readable for the warning: {}", service.getServerName(),
                    ex.getMessage());
        }
        return names;
    }

    private static Set<String> includeSet(McpServerConfig service) {
        Object raw = service.getParams().get(PARAM_INCLUDE_TOOLS);
        if (raw == null) {
            return Set.of();
        }
        if (raw instanceof Map<?, ?> indexed) {
            return indexed.values().stream().map(String::valueOf).map(String::trim).collect(Collectors.toSet());
        }
        return Arrays.stream(String.valueOf(raw).split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    // 会话只选了一个知识库、工具有 kbId 参数而模型没填时补上（缺 kbId 报错后模型会编造 ID）
    static Map<String, Object> withDefaultKbId(ToolCard card, Map<String, Object> args,
            java.util.Optional<DaToolContext> context) {
        if (context.isEmpty() || context.get().kbScope().size() != 1 || !declaresKbId(card)) {
            return args;
        }
        Object current = args == null ? null : args.get("kbId");
        if (current instanceof String text && !text.isBlank()) {
            return args;
        }
        Map<String, Object> filled = new java.util.LinkedHashMap<>(args == null ? Map.of() : args);
        filled.put("kbId", context.get().kbScope().get(0));
        return filled;
    }

    private static boolean declaresKbId(ToolCard card) {
        Map<String, Object> schema = card.getInputParams();
        return schema != null && schema.get("properties") instanceof Map<?, ?> properties
                && properties.containsKey("kbId");
    }

    /**
     * 单个服务化工具：入参原样转发，2xx 回结果（结果体带 error / success:false 时记失败），其余按平台
     * 统一错误体回报失败。
     */
    static final class ServiceTool extends Tool {
        private final DaOpenApiClient client;
        private final float timeout;

        private ServiceTool(ToolCard card, DaOpenApiClient client, float timeout) {
            super(ToolCard.builder().id(card.getName()).name(card.getName()).description(card.getDescription())
                    .inputParams(card.getInputParams()).build());
            this.client = client;
            this.timeout = timeout;
        }

        @Override
        public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) throws Exception {
            DaOpenApiClient.ServiceResponse response = client.send(getCard().getName(),
                    withDefaultKbId(getCard(), args, DaToolContextHolder.get()), timeout);
            if (!response.isSuccess()) {
                return ToolArgs.fail(errorText(response));
            }
            Object data = parseOrRaw(response.body());
            if (data instanceof Map<?, ?> body && isErrorShaped(body)) {
                // 部分工具（联网类、cron）照搬 DA：失败也回 200，结果体带 error / success:false；
                // 按 DA 口径（agent-runner.ts:3448 parsed.error 为真即出错）记失败，原文交给模型
                return ToolArgs.fail(errorMessage(body, response.body()));
            }
            return ToolOutput.builder().success(true).data(data).build();
        }

        /**
         * 失败体里的说明文字：error 是字符串时取它，error=true 时取 message；都没有才交原文
         * （整段 JSON 原文塞进 error 时模型看到的是两三层转义）。
         *
         * @param body 已解析的失败体
         * @param raw 原文
         * @return 说明文字
         */
        static String errorMessage(final Map<?, ?> body, final String raw) {
            Map<Object, Object> rest = new java.util.LinkedHashMap<>(body);
            String text;
            if (body.get("error") instanceof String error && !error.isBlank()) {
                text = error;
            } else if (body.get("message") instanceof String message && !message.isBlank()) {
                text = message;
                rest.remove("message");
            } else {
                return raw;
            }
            rest.remove("error");
            rest.remove("success");
            return rest.isEmpty() ? text : DaJson.toJson(rest).map(json -> text + " " + json).orElse(text);
        }

        private static boolean isErrorShaped(Map<?, ?> body) {
            Object error = body.get("error");
            boolean hasError = error instanceof Boolean flag ? flag
                    : error != null && !String.valueOf(error).isBlank();
            return hasError || Boolean.FALSE.equals(body.get("success"));
        }

        @Override
        public Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) throws Exception {
            return List.of(invoke(args, kwargs)).iterator();
        }

        static Object parseOrRaw(String body) {
            if (body == null || body.isBlank()) {
                return "";
            }
            try {
                Object value = MAPPER.readValue(body, Object.class);
                // 结果对象被再编码成 JSON 字符串时再解一层
                return value instanceof String text && text.strip().startsWith("{")
                        && parseOrRaw(text) instanceof Map<?, ?> inner ? inner : value;
            } catch (IOException ex) {
                return body;
            }
        }

        private static String errorText(DaOpenApiClient.ServiceResponse response) {
            String body = response.body() == null ? "" : response.body();
            try {
                JsonNode error = MAPPER.readTree(body).path("error");
                if (error.hasNonNull("message")) {
                    return error.path("code").asText("error") + ": " + error.path("message").asText()
                            + (error.path("retryable").asBoolean(false) ? " (retryable)" : "");
                }
            } catch (IOException ex) {
                LOGGER.debug("tool service error body is not JSON: {}", ex.getMessage());
            }
            String text = body.length() > ERROR_TEXT_LIMIT ? body.substring(0, ERROR_TEXT_LIMIT) + "…" : body;
            return "HTTP " + response.status() + (text.isBlank() ? "" : ": " + text);
        }
    }
}
