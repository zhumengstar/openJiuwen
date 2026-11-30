/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ModelRouter 单测（M1 迁入 gateway，原 standalone-mvp 用例随迁并适配 SPI 注入）：
 * agent-def 非敏感参数 → 平台默认的逐字段兜底链；
 * conversation 退役语义（对话模型以平台默认/路由表为准，不落 agent-def 残留名）；
 * 路由表最优先覆盖（改表即生效）+ v2 agentId 精确行优先；
 * agent-def 的 apiKey/apiBase/provider 废弃（不绑死凭证）；
 * 平台默认活数据源（RouteLookup.platformDefault）优先于 bootstrap。
 */
class ModelRouterTest {
    private static final AgentModelSpec AGENT = new AgentModelSpec("demo-model-a", null, null, null);

    /** 显式声明为 String 类型，替代 (String) null 强转，用于消歧 resolve 重载。 */
    private static final String NO_AGENT_ID = null;

    private final FakeDefaults defaults = new FakeDefaults();
    private final FakeLookup lookup = new FakeLookup();

    /** bootstrap（等价 MvpConfig llm*）的可编程 fake。 */
    private static final class FakeDefaults implements PlatformDefaultsProvider {
        Route llm = new Route("openai", "demo_key_boot", "https://boot.example/v1", "boot-model", 0.3, 131072, 600.0);

        @Override
        public Route llmDefault() {
            return llm;
        }
    }

    /** 路由表 fake：可编程 override / platformDefault / 故障注入（非 final，供用例匿名覆写）。 */
    private static class FakeLookup implements RouteLookup {
        Optional<Route> override = Optional.empty();
        Optional<Route> platform = Optional.empty();
        boolean shouldThrowOnOverride = false;
        String lastOverrideKey;
        String lastOverrideAgentId;

        @Override
        public Optional<Route> routeOverride(String routeKey, String agentId) {
            lastOverrideKey = routeKey;
            lastOverrideAgentId = agentId;
            if (shouldThrowOnOverride) {
                // 生产实现（RouteService/JdbcTemplate）DB 故障统一抛 DataAccessException，
                // ModelRouter 仅对此异常兜底回落（G.ERR.02 禁止裸 catch Exception）
                throw new DataAccessResourceFailureException("db down");
            }
            return override;
        }
        @Override
        public Optional<Route> platformDefault() {
            return platform;
        }
    }
    @AfterEach
    void clear() {
        ModelRouter.setRouteLookup(null);
        ModelRouter.setPlatformDefaults(null);
    }

    private void wire() {
        ModelRouter.setPlatformDefaults(defaults);
        ModelRouter.setRouteLookup(lookup);
    }
    @Test
    void resolve_nullAgentModel_fallsBackToPlatformDefaultRow() {
        // 平台默认活数据源（model_config 默认行）优先于 bootstrap
        lookup.platform = Optional.of(new Route("openai", "demo_key_db", "https://db.example/v1", "db-model", null,
                null, null));
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, NO_AGENT_ID, AgentModelSpec.EMPTY);
        assertEquals("db-model", r.model());
        assertEquals("demo_key_db", r.apiKey());
        assertEquals("https://db.example/v1", r.apiBase());
        assertEquals(0.3, r.temperature(), 1e-9);       // 采样参数回落 bootstrap
        assertEquals(131072, r.maxTokens().intValue());
        assertEquals(600.0, r.timeout(), 1e-9);
    }

    @Test
    void resolve_platformTableNoActive_returnsUnavailableNotBootstrap() {
        // 有表（routeLookup 已接线）+ 平台默认查询成功但无 active 行（管理员全禁平台模型）：
        // 明确"无可用"（apiKey=null 由调用点报错），不再静默回落 bootstrap——env 保险丝只属
        // 独立形态（无表）兜底。灰度实证：lead 有表却全禁还静默跑 env=「禁用模型不生效」表象。
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, NO_AGENT_ID, AgentModelSpec.EMPTY);
        assertEquals(null, r.apiKey());
        assertEquals(null, r.model());
        assertEquals(null, r.provider());
        // 采样参数与可用性无关：仍 bootstrap 兜底非 null（协调层 ModelFactory 依赖非 null timeout，
        // 会话覆盖路径=覆盖连接 + resolve 采样；!326 曾一起置 null 致 timeout NPE 回归）
        assertEquals(0.3, r.temperature(), 1e-9);
        assertEquals(600.0, r.timeout(), 1e-9);
    }

    @Test
    void resolve_unwiredNoTable_fallsBackToBootstrap() {
        // 独立形态（未接线路由表 = 无 DB）：bootstrap 照常兜底（CLI 语义不变）
        ModelRouter.setPlatformDefaults(defaults);
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, NO_AGENT_ID, AgentModelSpec.EMPTY);
        assertEquals("boot-model", r.model());
        assertEquals("demo_key_boot", r.apiKey());
        assertEquals(0.3, r.temperature(), 1e-9);
    }

    @Test
    void resolve_unwiredBootOnly_stillResolves() {
        // 未接线路由表（独立 CLI 形态）：bootstrap 兜底链照常工作
        ModelRouter.setPlatformDefaults(defaults);
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, AgentModelSpec.EMPTY);
        assertEquals("boot-model", r.model());
        assertEquals("demo_key_boot", r.apiKey());
    }

    @Test
    void resolve_fullAgentModel_sensitiveFieldsIgnored() {
        // agent-def 的 provider/apiKey/apiBase 废弃（不绑死凭证）；model 名与采样参数仍生效
        AgentModelSpec m = new AgentModelSpec("demo-model-c", 0.7, 8192, 300.0);
        lookup.platform = Optional.of(new Route("openai", "demo_key_db", "https://db.example/v1", "db-model", null,
                null, null));
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_x", m);
        assertEquals("demo-model-c", r.model());               // model 名保留 agent-def 语义
        assertEquals("demo_key_db", r.apiKey());            // 凭证/网关一律平台默认（active 行）
        assertEquals(0.7, r.temperature(), 1e-9);
        assertEquals(8192, r.maxTokens().intValue());
        assertEquals(300.0, r.timeout(), 1e-9);
        assertEquals("agent_x", lookup.lastOverrideAgentId); // agentId 透传路由表查询
    }

    @Test
    void resolve_partialAgentModel_fallsBackPerField() {
        lookup.platform = Optional.of(new Route("openai", "demo_key_db", "https://db.example/v1", "db-model", null,
                null, null));
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, AgentModelSpec.ofModel("demo-model-b"));
        assertEquals("demo-model-b", r.model());
        assertEquals("demo_key_db", r.apiKey());
        assertEquals(0.3, r.temperature(), 1e-9);
    }

    @Test
    void resolve_platformDefaultRow_paramsWinOverBootstrap() {
        // 批2 修：平台默认行（model_config.params）的采样参数并入平台默认链——agent-def 未设时
        // pd 的 temperature/maxTokens/topP/thinking 赢过 bootstrap（此前只在路由覆盖路径生效，
        // 平台默认路径 temp/maxTok 静默忽略、agent 思考槽位整体丢弃——两处缝隙一并锁住）
        lookup.platform = Optional.of(new Route("openai", "demo_key_db", "https://db.example/v1", "db-model",
                0.2, 4096, null, 0.9, "on", "high", 4000, null));
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, NO_AGENT_ID, AgentModelSpec.EMPTY);
        assertEquals(0.2, r.temperature(), 1e-9);   // pd params 赢过 bootstrap 0.3
        assertEquals(4096, r.maxTokens().intValue());
        assertEquals(0.9, r.topP(), 1e-9);
        assertEquals("on", r.thinkingMode());
        assertEquals("high", r.thinkingEffort());
        assertEquals(4000, r.thinkingBudget());
        assertEquals(600.0, r.timeout(), 1e-9);     // timeout pd 恒 null → bootstrap 兜底
    }

    @Test
    void resolve_platformDefaultRow_agentThinkingOverridesPd() {
        // 批2 修：agent-def 思考参数在平台默认路径优先于 pd（此前被整体丢弃）
        AgentModelSpec m = new AgentModelSpec("demo-model-a", 0.7, 8192, 300.0, null, "off", null, null);
        lookup.platform = Optional.of(new Route("openai", "demo_key_db", "https://db.example/v1", "db-model",
                null, null, null, 0.9, "on", "high", 4000, null));
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_x", m);
        assertEquals("off", r.thinkingMode());     // agent 显式 off 赢过 pd 的 on
        assertEquals("high", r.thinkingEffort());  // agent 未设 effort → 逐字段回落 pd
        assertEquals(0.9, r.topP(), 1e-9);         // agent topP 未设 → pd 兜底
        assertEquals(0.7, r.temperature(), 1e-9);
    }

    // ── conversation 退役语义（2026-09-08 yaml 分流移除）──
    // 对话/协调模型以路由表（管理面对话模型绑定）→ 平台默认 active → bootstrap 为准，
    // 不回落 agent-def 残留的 model 名（发布时固化，绕过 model_config 表禁用）。

    @Test
    void resolve_conversation_platformAllDisabled_returnsUnavailable() {
        // 对话键在平台全禁（无 active）→ 明确无可用（apiKey null），不落 def 残留 demo-model-a
        // 也不静默回落 bootstrap——管理面禁用对话模型全链生效
        wire();
        Route conv = ModelRouter.resolve(ModelRouter.CONVERSATION, "agent_x", AGENT);
        assertEquals(null, conv.apiKey());
        assertEquals(null, conv.model());            // 不落 agent 的 demo-model-a
    }

    @Test
    void resolve_conversation_platformDefaultRowApplies() {
        // 平台默认 active 行（管理面模型，default 优先）→ 对话用它的 model 名+连接，同源不错配；
        // 对照写作键仍允许 agent-def model 名兜底（非敏感参数语义保留）
        lookup.platform = Optional.of(new Route("openai", "demo_key_db", "https://db.example/v1", "db-conv-model", null,
                null, null));
        wire();
        Route conv = ModelRouter.resolve(ModelRouter.CONVERSATION, "agent_x", AGENT);
        assertEquals("db-conv-model", conv.model());  // 对话不落 def 残留 demo-model-a
        assertEquals("demo_key_db", conv.apiKey());
        assertEquals("https://db.example/v1", conv.apiBase());
        assertEquals(0.3, conv.temperature(), 1e-9);  // 采样参数仍从 bootstrap 兜底
        Route writer = ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_x", AGENT);
        assertEquals("demo-model-a", writer.model());  // 写作键 def 名兜底保留
    }

    // ── 路由表覆盖（最优先，改表即生效）+ agentId 维度 ──

    @Test
    void resolve_routeOverrideHit_fullRouteWins() {
        // 路由表命中：连接字段来自绑定行；采样参数按合并链（agent-def > 路由行 params > bootstrap）。
        // 批1 起 RouteService 把 model_config.params 带进 Route 槽位 → 路由行的 0.2 参与合并
        // （AGENT 无温度时路由行赢过 bootstrap 0.3——model_config.params 模型级入口生效）。
        lookup.override = Optional.of(new Route("openai", "demo_key_route", "https://route.example/v1", "demo-model-d",
                0.2, 4096, 120.0));
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_x", AGENT);
        assertEquals("demo-model-d", r.model());
        assertEquals("demo_key_route", r.apiKey());
        assertEquals("https://route.example/v1", r.apiBase());
        assertEquals(0.2, r.temperature(), 1e-9);      // 路由行 params 采样生效（批1 合并链）
    }

    @Test
    void resolve_routeOverrideConversation_keyScoped() {
        // 路由表按键隔离：conversation 覆盖不影响 writer 键
        FakeLookup scoped = new FakeLookup() {
            @Override
            public Optional<Route> routeOverride(String routeKey, String agentId) {
                lastOverrideKey = routeKey;
                lastOverrideAgentId = agentId;
                return ModelRouter.CONVERSATION.equals(routeKey)
                    ? Optional.of(new Route("openai", "demo_key_conv_route", "https://conv-route.example/v1",
                            "demo-model-d", null, null, null))
                    : Optional.empty();
            }
        };
        scoped.platform = Optional.of(new Route("openai", "demo_key_db", "https://db.example/v1", "db-model", null,
                null, null));
        ModelRouter.setPlatformDefaults(defaults);
        ModelRouter.setRouteLookup(scoped);
        Route conv = ModelRouter.resolve(ModelRouter.CONVERSATION, "agent_x", AGENT);
        assertEquals("demo_key_conv_route", conv.apiKey());
        Route writer = ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_x", AGENT);
        assertEquals("demo-model-a", writer.model());   // 未覆盖键走回落链（def 名兜底）
    }

    @Test
    void resolve_routeOverrideThrows_platformEmpty_returnsUnavailable() {
        // 路由表查询异常但平台默认查询正常且空（表无 active）→ 无可用，不静默 bootstrap
        lookup.shouldThrowOnOverride = true;
        wire();
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_x", AGENT);
        assertEquals(null, r.apiKey());
    }

    @Test
    void resolve_lookupDbDown_platformQueryThrows_fallsBackBootstrap() {
        // 整库查询异常（DB down）：保守回落 bootstrap 保持可用，不误判"无可用"
        FakeLookup down = new FakeLookup() {
            @Override
            public Optional<Route> platformDefault() {
                throw new DataAccessResourceFailureException("db down");
            }
        };
        down.shouldThrowOnOverride = true;
        ModelRouter.setPlatformDefaults(defaults);
        ModelRouter.setRouteLookup(down);
        Route r = ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_x", AGENT);
        assertEquals("demo_key_boot", r.apiKey());
        assertEquals("demo-model-a", r.model());       // agent-def model 名兜底
    }

    @Test
    void resolve_agentId_exactRowPreferredOverGlobal() {
        // v2 agentId 维度：精确行 > 全局默认行；未命中精确行回全局；无 agentId 只查全局
        FakeLookup twoRows = new FakeLookup() {
            @Override
            public Optional<Route> routeOverride(String routeKey, String agentId) {
                lastOverrideKey = routeKey;
                lastOverrideAgentId = agentId;
                if ("P3.writer".equals(routeKey) && "agent_a".equals(agentId)) {
                    return Optional.of(new Route("openai", "demo-key-a", "https://a.example/v1", "model-a", null, null,
                            null));
                }
                if ("P3.writer".equals(routeKey)) {   // 全局行（agentId NULL/''）
                    return Optional.of(new Route("openai", "demo-key-global", "https://global.example/v1",
                            "model-global", null, null, null));
                }
                return Optional.empty();
            }
        };
        ModelRouter.setPlatformDefaults(defaults);
        ModelRouter.setRouteLookup(twoRows);
        // 精确行优先
        assertEquals("demo-key-a", ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_a", AgentModelSpec.EMPTY).apiKey(
                ));
        // 非 agent_a 回落全局行
        assertEquals("demo-key-global", ModelRouter.resolve(ModelRouter.P3_WRITER, "agent_b",
                AgentModelSpec.EMPTY).apiKey());
        // 无 agentId 只查全局
        assertEquals("demo-key-global", ModelRouter.resolve(ModelRouter.P3_WRITER, NO_AGENT_ID,
                AgentModelSpec.EMPTY).apiKey());
    }
}
