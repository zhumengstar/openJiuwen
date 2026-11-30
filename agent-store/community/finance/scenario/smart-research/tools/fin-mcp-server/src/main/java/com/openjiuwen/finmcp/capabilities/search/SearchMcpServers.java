/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.finmcp.capabilities.search;

import com.openjiuwen.search.SearchRouter;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.List;
import java.util.Map;

/**
 * 搜索能力①的 MCP server 规格（多端点：每源一个独立 server，tools/list 按端点隔离）。
 * 
 * <p>web-search-petal → /mcp/petal（只暴露 web_search_petal）
 * <br>web-search-bochai → /mcp/bochai（只暴露 web_search_bochai）
 * <br>web-search-smartnet → /mcp/smartnet（只暴露 web_search_smartnet）
 * 
 * <p>每源一个 {@link RouterFunction} bean（Spring Boot 自动注册到 WebMvc），用现成
 * {@link WebMvcStatelessServerTransport}（Spring AI，Spring MVC 函数式端点，messageEndpoint 定路径）
 * 构建独立 {@link McpStatelessSyncServer}（STATELESS 无会话态，与 agent-core 客户端兼容，
 * 要求 {@code Accept: application/json, text/event-stream}）。
 * 底层走 {@link SearchRouter#search(String, String)} 参数路由；未配 key 的源回落默认/返回空串。
 * 
 * <p>扩展（DB/API 能力）：新增能力 = 新增配置类，声明各自 {@link RouterFunction} bean
 * （如 {@code /mcp/db/{ds}} + db_query 工具），重启生效，不触碰本类。
 *
 * @since v1.0.0
 */
@Configuration
public class SearchMcpServers {
    private static final Logger log = LoggerFactory.getLogger(SearchMcpServers.class);

    /**
     * 执行 webSearchPetal 相关逻辑。
     *
     * @param router 路由。
     * @return 返回处理结果。
     */
    @Bean
    public RouterFunction<ServerResponse> webSearchPetal(SearchRouter router) {
        return buildServer("petal", "web_search_petal",
                "联网搜索获取公开信息（Petal 联网增强源）。返回标题+摘要+链接素材，供材料采集/事实补充；未配 key 或失败返回空串。",
                "petal", router);
    }

    /**
     * 执行 webSearchBochai 相关逻辑。
     *
     * @param router 路由。
     * @return 返回处理结果。
     */
    @Bean
    public RouterFunction<ServerResponse> webSearchBochai(SearchRouter router) {
        return buildServer("bochai", "web_search_bochai",
                "联网搜索获取公开信息（博查2源）。返回标题+摘要+链接素材，供材料采集/事实补充；未配 key 或失败返回空串。",
                "bochaai", router);
    }

    /**
     * 执行 webSearchSmartnet 相关逻辑。
     *
     * @param router 路由。
     * @return 返回处理结果。
     */
    @Bean
    public RouterFunction<ServerResponse> webSearchSmartnet(SearchRouter router) {
        return buildServer("smartnet", "web_search_smartnet",
                "联网搜索获取公开信息（智能联网搜索服务源）。返回标题+摘要+链接素材，供材料采集/事实补充；端点/appId/模板未配置或失败返回空串。",
                "smartnet", router);
    }

    /**
     * 构建一个独立 MCP server 并暴露为 RouterFunction（Spring MVC 函数式端点，无需 servlet 注册）。
     * {@code McpServer.sync(transport).build()} 内部把 handler 挂到 transport；transport 暴露
     * getRouterFunction() 供 WebMvc 注册。
     *
     * @param variant 变体。
     * @param toolName 工具名称。
     * @param description 描述。
     * @param provider 提供者。
     * @param router 路由。
     * @return 返回构建服务端的结果。
     */
    private static RouterFunction<ServerResponse> buildServer(
            String variant, String toolName, String description, String provider, SearchRouter router) {
        WebMvcStatelessServerTransport transport = WebMvcStatelessServerTransport.builder()
                .messageEndpoint("/mcp/" + variant)
                .build();
        McpStatelessSyncServer server = McpServer.sync(transport)
                .serverInfo("fin-mcp-server-" + variant, "1.0.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                .tools(webSearchTool(router, toolName, description, provider))
                .build();
        log.info("MCP server build: {} -> /mcp/{} (tool={})", server.getServerInfo().name(), variant, toolName);
        return transport.getRouterFunction();
    }

    /**
     * 构造单个 web_search 工具（JSON Schema inputSchema + 调用 handler；domains 可选=事前定向，不支持的源忽略）。 
     *
     * @param router 路由。
     * @param name 名称。
     * @param description 描述。
     * @param provider 提供者。
     * @return 返回处理结果。
     */
    private static SyncToolSpecification webSearchTool(SearchRouter router, String name, String description,
            String provider) {
        Map<String, Object> inputSchema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of("type", "string", "description", "搜索查询词"),
                        // 2026-10-12：取材卡「待取材」根因——检索事件的 sid 只取工具入参 section_id，
                        // 而本工具此前没有该入参 → 事件 sid 恒空 → 前端把主题显示成「待取材」、检索行
                        // 落「补充检索」。加为可选入参：本工具不消费它（只用 query/domains），但取材器
                        // 的检索事件会据此归位到计划主题（口径同 search_kb 的 section_id）。
                        "section_id", Map.of("type", "string",
                                "description", "计划主题/小节号（可选，如 3.2）：本工具不参与搜索，仅用于把这次检索归位到取材计划主题"),
                        "domains", Map.of("type", "array", "items", Map.of("type", "string"),
                                "description", "站点白名单域名（可选）：传入后仅返回这些站点的结果（源不支持时忽略，如 petal/smartnet）")),
                "required", List.of("query"));
        McpSchema.Tool tool = McpSchema.Tool.builder(name, inputSchema)
                .description(description)
                .build();
        return new SyncToolSpecification(tool, (ctx, req) -> {
            Map<String, Object> args = req.arguments();
            String query = args == null || args.isEmpty() ? "" : String.valueOf(args.getOrDefault("query", ""));
            List<String> domains = domainsOf(args == null ? null : args.get("domains"));
            String result = domains.isEmpty()
                    ? router.search(query, provider)
                    : router.search(query, provider, domains);
            return McpSchema.CallToolResult.builder(List.of(new McpSchema.TextContent(result))).build();
        });
    }

    /**
     * 解析 domains 参数（string 数组；非数组/空/全空白 → 空列表=不定向）。 
     *
     * @param raw 原始。
     * @return 返回处理结果。
     */
    private static List<String> domainsOf(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        return list.stream()
                .filter(java.util.Objects::nonNull)
                .map(Object::toString)
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
