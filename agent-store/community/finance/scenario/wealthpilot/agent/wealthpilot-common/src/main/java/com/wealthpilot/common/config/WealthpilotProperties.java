/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * 全局配置（prefix=wealthpilot），从 wealthpilot-api 的 com.wealthpilot.config 包迁移而来，
 * 供 api / agent / mcp / boot 各模块共用（依赖方向：各模块 → common）。
 *
 * <p>所有键在 application.yml 中均有 ${ENV_VAR:default} 形式的覆盖入口，
 * 对应 Python 基线 backend/app/config.py 的 Settings（env 同名变量保持一致）。</p>
 *
 * @since 0.1.0
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "wealthpilot")
public class WealthpilotProperties {
    /**
     * 前端 Bearer 鉴权 token（Python: WEALTHPILOT_API_TOKEN）；默认空 = 未配置，/api/* 全部 401，须经 .env / 环境变量注入
     */
    private String apiToken = "";

    /**
     * SQLite 库文件路径（Python: WEALTHPILOT_DB_PATH）
     */
    private String dbPath = "data/wealthpilot-java.db";

    /**
     * 前端 dist 目录，可空：为空时不注册静态资源处理器，SPA fallback 返回 404（不再硬编码盘路径）
     */
    private String frontendDistPath;

    private Llm llm = new Llm();
    private Agent agent = new Agent();
    private Mcp mcp = new Mcp();
    private Cors cors = new Cors();

    /**
     * LLM 网关（OpenAI 兼容协议，经 SDK 调用；对齐 Python config.py 的 llm_* 系列）。
     *
     * @since 0.1.0
     */
    @Data
    public static class Llm {
        private String baseUrl = "";
        private String token = "";
        private String model = "glm-5.3";
        /**
         * 初印象等短生成任务专用模型（Python: llm_impression_model，支持显式关 thinking）
         */
        private String impressionModel = "deepseek-v4-flash";
        private int thinkingBudget = 1024;
        private int maxTokens = 8192;

        /**
         * thinking 开启时的 extraFields JSON 模板。
         * 占位符为单花括号 {budget}（Phase 2 的 ModelFactory 按 {budget} 做字符串替换）。
         * 注意：不能写成 ${budget}——会被 Spring 当作属性占位符在启动期解析，导致启动失败。
         * 默认值内置于此字段而非 yml：JSON 花括号无法内联进 ${VAR:default} 占位符默认值
         * （首个 } 会提前截断占位符），yml 侧只提供空默认 + env 覆盖入口。
         * 网关协议 spike 实证（2026-09-07，volceapi OpenAI 路由 POST {root}/chat/completions）：
         * {"thinking":{"type":"enabled","budget_tokens":N}} → 200，budget 数值/字符串形态均接受。
         */
        private String thinkingExtraFields = "{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":\"{budget}\"}}";

        /**
         * thinking 关闭（初印象等短生成任务）时的 extraFields JSON 模板。
         * 网关协议 spike 实证（2026-09-07）：本网关所有模型「始终思考」，
         * {"thinking":{"type":"disabled"}} 与 {"thinking":{"type":"low"}} 均 → 400
         * （code 1210「该模型始终思考，不支持关闭思考；请使用 low、high 或 max」）；
         * OpenAI 风格 {"reasoning_effort":"low"} → 200 且首字 ~1.7s，等效 Python
         * llm_patch.GLMNoThinkingClient 的「关思考降延迟」意图，故默认取低思考档位。
         */
        private String noThinkingExtraFields = "{\"reasoning_effort\":\"low\"}";

        private int timeoutSeconds = 120;
        private int maxRetries = 1;

        // 自定义 setter：yml 的 ${ENV:} 占位符在 env 未设置时绑定为空串，
        // 空串视为"未覆盖"，保留上面的字段默认模板（Lombok 检测到同名 setter 后不再重复生成）。
        /**
         * setThinkingExtraFields.
         *
         * @param value value
         */
        public void setThinkingExtraFields(String value) {
            if (value != null && !value.isBlank()) {
                this.thinkingExtraFields = value;
            }
        }

        /**
         * setNoThinkingExtraFields.
         *
         * @param value value
         */
        public void setNoThinkingExtraFields(String value) {
            if (value != null && !value.isBlank()) {
                this.noThinkingExtraFields = value;
            }
        }
    }

    /**
     * DeepAgent 运行时参数（Phase 2/3 使用；对齐 Python runtime.py 行为）。
     *
     * @since 0.1.0
     */
    @Data
    public static class Agent {
        /**
         * 技能目录：发布包根 skills/ 或开发仓 workshop 组合包（start-backend.sh 按存在性注入绝对路径，见该脚本）
         */
        private String skillsDir = "skills";
        private int maxIterations = 12;
        /**
         * L1 多轮历史注入策略：auto|always|never，Phase 3 spike 后把 auto 固化为结论档位
         */
        private String historyInjection = "auto";
        /**
         * per-session DeepAgent 缓存上限（Caffeine maximumSize）
         */
        private int agentCacheMaxSize = 200;
        /**
         * per-session DeepAgent 缓存闲置淘汰小时数（Caffeine expireAfterAccess）
         */
        private int agentCacheIdleHours = 2;
        /**
         * chat SSE 超时（秒）。SDK 任务循环单轮可达数分钟（glm-5.3 长思考实测 4.5~11 分钟/轮，
         * 12 轮上限最坏小时级），旧定值 600s 会在任务中途静默掐断 SSE（2026-09-08 卡死复盘）。
         * 默认 3600s（60 分钟）对齐 Python StreamingResponse 无超时语义；可经
         * WEALTHPILOT_AGENT_CHAT_STREAM_TIMEOUT_SECONDS 覆盖。
         */
        private long chatStreamTimeoutSeconds = 3600L;
    }

    /**
     * 数据面 MCP server 地址（Python: MCP_CUSTOMER_URL / MCP_PRODUCT_URL，env 名保持一致）。
     *
     * @since 0.1.0
     */
    @Data
    public static class Mcp {
        private String customerUrl = "http://localhost:3101/mcp";
        private String productUrl = "http://localhost:3102/mcp";
    }

    /**
     * CORS（对齐 Python main.py 的 CORSMiddleware：origins/methods/headers 全放开；
     * methods 含 PATCH——前端 PATCH /api/sessions/{id} 需要）。
     *
     * @since 0.1.0
     */
    @Data
    public static class Cors {
        private List<String> allowedOrigins = List.of("*");
        private List<String> allowedMethods = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
        private List<String> allowedHeaders = List.of("*");
        private boolean allowCredentials = false;
        private long maxAge = 3600L;
    }
}
