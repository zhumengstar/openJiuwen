/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import org.springframework.dao.DataAccessException;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * 模型路由收口（通用方案 §13.3）——全部 LLM 调用点经此解析模型连接与参数，
 * 禁止散落的"agent-def 字段 ?: 平台配置"三元链在各执行器里重复出现。
 * 
 * <p><b>v1.6（MR-1 路由表统一配置）</b>：路由表最优先覆盖，改绑定立即生效。
 * <b>agent-def.model 的 apiKey/apiBase 彻底废弃</b>——模型凭证一律来自路由表行或平台默认，
 * agent-def.json 不再绑死凭证（换供应商零重新发布）。
 * 
 * <p><b>M1（model-gateway 搬家）</b>：本类自 standalone-mvp 迁入 gateway route 域，三类外部
 * 依赖断开为 SPI（gateway 不依赖宿主，依赖方向 standalone-mvp/lead → gateway）：
 * <ul>
 *   <li>{@link RouteLookup}——路由表/平台默认活数据源（lead 进程 = {@link RouteService}，
 *       每次解析现查 model_route_config / model_config，改表立即生效）</li>
 *   <li>{@link PlatformDefaultsProvider}——yaml/env bootstrap 兜底（standalone-mvp MvpConfig，
 *       独立形态/表空时生效；conversation 分流段同源）</li>
 *   <li>observer——解析日志（standalone-mvp 注入 ProgressLogger::detail，灰度验证锚点
 *       "ModelRouter[key] →" 日志行格式不变）</li>
 * </ul>
 * 
 * <p>解析链（v2 子智能体维度）：
 * <ol>
 *   <li>路由表覆盖：{@code (route_key, agentId)} 精确行 → 该用途全局默认行，命中即整套生效
 *       （连接四字段取绑定行，采样参数仍回落）；</li>
 *   <li>agent-def.model：仅非敏感参数——model 名兜底 + temperature/maxTokens/timeout
 *       （**CONVERSATION 键除外**——对话/协调层模型以路由表/平台默认为准，不回落 def 里
 *       发布时固化的残留 model 名，见退役说明）；</li>
 *   <li>平台默认：model_config 默认 active 行（表热刷新，M1 起活读替代刷单例 hack）→
 *       yaml/env bootstrap。</li>
 * </ol>
 * 
 * <p><b>conversation yaml 分流已退役（2026-09-08）</b>：原 !193 的 yaml conversation 段
 * （PlatformDefaultsProvider.conversationDefault）硬编码 DeepAgent 对话轮模型，绕过了
 * model_config 表——管理面禁用模型不生效的根因（灰度实证）。退役后 CONVERSATION 键与
 * 其他键同链，控制点收口：管理面「默认模型配置→对话模型」= 路由表 conversation 行（唯一
 * 页面开关）；模型名兜底直取平台默认 active 行，禁用某模型即全链不再使用它。
 * 
 * <p>横切约束（§13.1）：本类不依赖任何业务模块。
 *
 * @since v1.0.0
 */
public final class ModelRouter {
    /** 路由键（§13.3 六个 LLM 调用点；conversation 由前端会话选择优先，不经此处强制） */
    public static final String P1_PLANNER = "P1.planner";        // MaterialPlanner 兜底

    /**
     * P2_COLLECTOR 字段。
     */
    public static final String P2_COLLECTOR = "P2.collector";    // CollectorAgent

    /**
     * P3_WRITER 字段。
     */
    public static final String P3_WRITER = "P3.writer";          // 写作执行器

    /**
     * P5_JUDGE 字段。
     */
    public static final String P5_JUDGE = "P5.judge";            // L1 judge

    /**
     * REWRITE_BRIEF 字段。
     */
    public static final String REWRITE_BRIEF = "rewrite.brief";  // RewritePlan 简报

    /**
     * 会话。
     */
    public static final String CONVERSATION = "conversation";    // DeepAgent 对话层（前端可选覆盖）

    /**
     * 意图。
     */
    public static final String INTENT = "intent";                // lead 意图识别（LlmClient）/平台轻量推理

    /** 路由查询（lead 进程 = RouteService 注入；null = 未接线，走回落链——单测/独立形态兼容） */
    private static volatile RouteLookup routeLookup;

    /** bootstrap 平台默认（standalone-mvp 注入；null = 无兜底，字段回落 null） */
    private static volatile PlatformDefaultsProvider platformDefaults;

    /** 解析日志观察者（standalone-mvp 注入 ProgressLogger::detail；null 时静默） */
    private static volatile Consumer<String> observer;

    /**
     * 会话覆盖模型查询（M3 用户侧 BYOK 写作模型卡；lead 注入 ConversationService::findModelConfigId）。
     * 覆盖仅作用于写作链解析点（resolveForSession 显式传入 sessionId），对话轮不经此点。
     */
    private static volatile SessionModelOverride sessionOverride;

    private ModelRouter() { }

    /**
     * lead 进程启动时接线路由查询（gateway RouteService @PostConstruct 自接线）。 
     *
     * @param lookup 查找。
     */
    public static void setRouteLookup(RouteLookup lookup) {
        routeLookup = lookup;
    }

    /**
     * lead 启动时注入会话覆盖查询（ModelGatewayConfig，幂等）。 
     *
     * @param override 覆盖。
     */
    public static void setSessionOverride(SessionModelOverride override) {
        sessionOverride = override;
    }

    /**
     * 会话覆盖查询 SPI（诊断/测试用；未接线为 null）。 
     *
     * @return 返回会话覆盖。
     */
    public static SessionModelOverride getSessionOverride() {
        return sessionOverride;
    }

    /**
     * 会话覆盖 → Route（M3 写作模型卡）：sessionId → 覆盖 model_config_id → routeLookup 直取。
     * 未接线/无覆盖/模型不可用（被删/停用）均返回 {@link Optional#empty()}（调用方回落原解析链）。
     *
     * @param sessionId 会话ID。
     * @return 返回解析会话覆盖的结果；无覆盖返回空 Optional。
     */
    public static Optional<Route> resolveSessionOverride(String sessionId) {
        SessionModelOverride o = sessionOverride;
        RouteLookup lookup = routeLookup;
        if (o == null || lookup == null || sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String id = o.resolve(sessionId).map(SessionModelOverride.SessionOverride::modelConfigId).orElse(null);
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return lookup.routeByModelConfigId(id);
    }

    /**
     * 会话级采样/思考参数（批2：写作模型卡高级参数折叠区 → conversation.params）。
     * 未接线/无覆盖/无 params 均返回 {@link Optional#empty()}（调用方回落合并链）。
     *
     * @param sessionId 会话ID。
     * @return 返回解析会话参数的结果；无会话参数返回空 Optional。
     */
    public static Optional<LlmParams> resolveSessionParams(String sessionId) {
        SessionModelOverride o = sessionOverride;
        if (o == null || sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return o.resolve(sessionId).map(SessionModelOverride.SessionOverride::params);
    }

    /**
     * standalone-mvp 启动时注入 bootstrap 平台默认（GatewayRouteWiring，幂等）。 
     *
     * @param provider 提供者。
     */
    public static void setPlatformDefaults(PlatformDefaultsProvider provider) {
        platformDefaults = provider;
    }

    /**
     * standalone-mvp 启动时注入解析日志观察者（ProgressLogger::detail），幂等。 
     *
     * @param logConsumer 参数 logConsumer。
     */
    public static void setObserver(Consumer<String> logConsumer) {
        observer = logConsumer;
    }

    /**
     * 便捷重载：无子智能体上下文（独立形态/单测），只匹配全局默认行。 
     *
     * @param routeKey 路由键。
     * @param agentModel 智能体模型。
     * @return 返回解析的结果。
     */
    public static Route resolve(String routeKey, AgentModelSpec agentModel) {
        return resolve(new ResolveContext(routeKey, null), agentModel);
    }

    /**
     * 便捷重载：路由键 + agentId 字符串形式。 
     *
     * @param routeKey 路由键。
     * @param agentId 智能体ID。
     * @param agentModel 智能体模型。
     * @return 返回解析的结果。
     */
    public static Route resolve(String routeKey, String agentId, AgentModelSpec agentModel) {
        return resolve(new ResolveContext(routeKey, agentId), agentModel);
    }

    /**
     * 解析路由（解析链见类注释）。
     *
     * @param ctx        解析上下文（路由键 + 发起调用的子智能体 agentId，路由表按其精确匹配）
     * @param agentModel agent-def.model 非敏感快照；null/EMPTY = 纯平台默认
     * @return 返回解析的结果。
     */
    public static Route resolve(ResolveContext ctx, AgentModelSpec agentModel) {
        PlatformDefaultsProvider defaults = platformDefaults;
        Route bootstrap = defaults != null ? defaults.llmDefault() : null;
        AgentOverrides ov = AgentOverrides.of(agentModel);

        // ① 路由表覆盖：命中即整套生效（连接四字段取绑定行）；采样参数仍回落 agent-def/默认。
        Optional<Route> override = fromRouteConfig(ctx, ov, bootstrap);
        if (override.isPresent()) {
            return override.get();
        }

        // ④ 平台默认（活数据源：model_config 默认 active 行；表空/未接线 = null，继续回落 bootstrap）
        PlatformDefaultQuery pdQuery = queryPlatformDefault(ctx);
        // 有表（routeLookup 已接线 = lead embed 形态）且平台默认查询成功但无 active 行 → 管理员把
        // 平台模型全禁/删了。此时明确"无可用"，不再静默回落 bootstrap（env 保险丝只属独立形态无表
        // 兜底，lead 有表却全禁还静默跑 env 会误导——"禁用模型不生效"表象，灰度实证）。返回空连接，
        // 调用点自检 apiKey 空即报「平台无可用模型」。DB down（查询异常）不判无可用，保守落 bootstrap。
        boolean isDbActiveMissing = routeLookup != null && pdQuery.isQueried() && pdQuery.route() == null;
        return buildDefaultRoute(ctx, ov, bootstrap, pdQuery.route(), isDbActiveMissing);
    }

    /**
     * ① 路由表覆盖分支：命中返回合并后的路由，未命中返回 {@link Optional#empty()} 继续回落。
     *
     * @param ctx 解析上下文。
     * @param ov agent-def 参数快照。
     * @param bootstrap 平台默认快照（yaml/env 兜底）。
     * @return 覆盖路由；未命中返回 {@link Optional#empty()}。
     */
    private static Optional<Route> fromRouteConfig(ResolveContext ctx, AgentOverrides ov, Route bootstrap) {
        RouteLookup lookup = routeLookup;
        if (lookup == null) {
            return Optional.empty();
        }
        try {
            Optional<Route> override = lookup.routeOverride(ctx.routeKey(), ctx.agentId());
            if (override.isEmpty()) {
                return Optional.empty();
            }
            Route o = override.get();
            Route merged = new Route(o.provider(), o.apiKey(), o.apiBase(), o.model(),
                firstOf(ov.temperature(), o.temperature(), bootstrap != null ? bootstrap.temperature() : null)
                    .orElse(null),
                firstOf(ov.maxTokens(), o.maxTokens(), bootstrap != null ? bootstrap.maxTokens() : null).orElse(null),
                firstOf(ov.timeout(), o.timeout(), bootstrap != null ? bootstrap.timeout() : null).orElse(null),
                firstOf(ov.topP(), o.topP()).orElse(null),
                firstOf(ov.thinkingMode(), o.thinkingMode()).orElse(null),
                firstOf(ov.thinkingEffort(), o.thinkingEffort()).orElse(null),
                firstOf(ov.thinkingBudget(), o.thinkingBudget()).orElse(null),
                o.extraParams());
            log("ModelRouter[" + ctx.routeKey() + (ctx.agentId() != null ? "@" + ctx.agentId() : "")
                + "] → route-config 覆盖: " + merged.model() + " @" + merged.provider());
            return Optional.of(merged);
        } catch (DataAccessException e) {
            log("ModelRouter[" + ctx.routeKey() + "] route-config 查询失败，回落默认链: " + e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * ④ 查询平台默认行；区分「查询成功但无 active 行」与「查询异常」。
     *
     * @param ctx 解析上下文。
     * @return 查询结果（路由 + 是否查询成功）。
     */
    private static PlatformDefaultQuery queryPlatformDefault(ResolveContext ctx) {
        RouteLookup lookup = routeLookup;
        if (lookup == null) {
            return new PlatformDefaultQuery(null, false);
        }
        try {
            return new PlatformDefaultQuery(lookup.platformDefault().orElse(null), true);
        } catch (DataAccessException e) {
            log("ModelRouter[" + ctx.routeKey() + "] platform-default 查询失败，回落 bootstrap: " + e.getMessage());
            return new PlatformDefaultQuery(null, false);
        }
    }

    /**
     * 组装平台默认 + bootstrap 兜底路由。
     *
     * @param ctx 解析上下文。
     * @param ov agent-def 参数快照。
     * @param bootstrap 平台默认快照（yaml/env 兜底）。
     * @param pd 平台默认行。
     * @param isDbActiveMissing 有表且查询成功但无 active 行。
     * @return 最终路由。
     */
    private static Route buildDefaultRoute(ResolveContext ctx, AgentOverrides ov, Route bootstrap, Route pd,
            boolean isDbActiveMissing) {
        String bProvider = bootstrap != null ? bootstrap.provider() : null;
        String bApiKey = bootstrap != null ? bootstrap.apiKey() : null;
        String bApiBase = bootstrap != null ? bootstrap.apiBase() : null;
        String bModel = bootstrap != null ? bootstrap.model() : null;
        Double bTemperature = bootstrap != null ? bootstrap.temperature() : null;
        Integer bMaxTokens = bootstrap != null ? bootstrap.maxTokens() : null;
        Double bTimeout = bootstrap != null ? bootstrap.timeout() : null;
        boolean isConv = CONVERSATION.equals(ctx.routeKey());
        Route route = new Route(
            // 连接三字段：平台默认（表活读）→ bootstrap（yaml/env）。conversation yaml 分流已退役。
            isDbActiveMissing ? null : or(pd != null ? pd.provider() : null, bProvider),
            isDbActiveMissing ? null : or(pd != null ? pd.apiKey() : null, bApiKey),
            isDbActiveMissing ? null : or(pd != null ? pd.apiBase() : null, bApiBase),
            // model 名：非 conv 键 agent-def 名兜底（发布时选的模型名，非敏感）；
            // CONVERSATION 键跳过 agent-def 残留名 → 直取平台默认/bootstrop——对话模型以路由表/
            // 平台默认（管理面可控）为准，禁用即不再使用（def 固化模型名已收口废弃）。
            isDbActiveMissing ? null : (isConv
                ? or(pd != null ? pd.model() : null, bModel)
                : or(ov.model(), or(pd != null ? pd.model() : null, bModel))),
            // 采样参数与可用性无关，始终 bootstrap 兜底非 null——!326 曾随 isDbActiveMissing 一起置 null，
            // 破坏会话覆盖路径（覆盖连接 + resolve 采样）的采样保证，协调层 ModelFactory 拆箱
            // Route.timeout() null NPE（灰度 23:36 实证 "Internal pregel failed: ...timeout() is null"）。
            // 批2 修：平台默认链并入 agent-def > 平台默认行 params > bootstrap（与 route-override 分支同构）。
            // 思考/顺序采样槽位：agent-def 参数优先、平台默认行（model_config.params）带出、bootstrap 无此概念。
            firstOf(ov.temperature(), pd != null ? pd.temperature() : null, bTemperature).orElse(null),
            firstOf(ov.maxTokens(), pd != null ? pd.maxTokens() : null, bMaxTokens).orElse(null),
            firstOf(ov.timeout(), pd != null ? pd.timeout() : null, bTimeout).orElse(null),
            firstOf(ov.topP(), pd != null ? pd.topP() : null).orElse(null),
            firstOf(ov.thinkingMode(), pd != null ? pd.thinkingMode() : null).orElse(null),
            firstOf(ov.thinkingEffort(), pd != null ? pd.thinkingEffort() : null).orElse(null),
            firstOf(ov.thinkingBudget(), pd != null ? pd.thinkingBudget() : null).orElse(null),
            pd != null ? pd.extraParams() : null);
        log("ModelRouter[" + ctx.routeKey() + (ctx.agentId() != null ? "@" + ctx.agentId() : "")
            + "] → " + (isDbActiveMissing
                ? "无可用平台模型（model_config 无 active 行）"
                : route.model() + " @" + route.provider()));
        return route;
    }

    /** 平台默认行查询结果。 */
    private record PlatformDefaultQuery(Route route, boolean isQueried) {
    }

    /**
     * 合并链原语：返回第一个非空值（全空 → {@link Optional#empty()}，交由下层继续兜底）。 
     *
     * @param values 值列表。
     * @param <T> 值类型。
     * @return 第一个非空值；全空返回空 Optional。
     */
    @SafeVarargs
    private static <T> Optional<T> firstOf(T... values) {
        for (T v : values) {
            if (v != null) {
                return Optional.of(v);
            }
        }
        return Optional.empty();
    }

    private static void log(String line) {
        Consumer<String> o = observer;
        if (o != null) {
            o.accept(line);
        }
    }

    private static String or(String value, String fallback) {
        return value != null ? value : fallback;
    }

    /** agent-def.model 非敏感参数快照（null 字段=未声明，交由下层兜底）。 */
    private record AgentOverrides(String model, Double temperature, Integer maxTokens, Double timeout,
                                Double topP, String thinkingMode, String thinkingEffort,
                                Integer thinkingBudget) {

        static AgentOverrides of(AgentModelSpec agentModel) {
            if (agentModel == null) {
                return new AgentOverrides(null, null, null, null, null, null, null, null);
            }
            return new AgentOverrides(agentModel.model(), agentModel.temperature(), agentModel.maxTokens(),
                agentModel.timeout(), agentModel.topP(), agentModel.thinkingMode(),
                agentModel.thinkingEffort(), agentModel.thinkingBudget());
        }
    }
}
