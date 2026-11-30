/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * 模型路由服务（MR-1 统一模型配置；M1 自 lead admin/model/ModelRouteService 迁入 gateway route 域）：
 * <ul>
 *   <li>实现 {@link RouteLookup} 注入 {@link ModelRouter}——每次解析现查 model_route_config
 *       路由表（conversation/writer 两行起步），管理面改绑定后下一次对话/写作即生效，无需重启；</li>
 *   <li>路由键归并：ModelRouter.CONVERSATION → conversation 行；写作链各键（P2/P3/P5/rewrite）
 *       → writer 行；</li>
 *   <li>agent_id 维度（v2）：(route_key, agentId) 精确行优先 → 该用途全局默认行（agent_id
 *       NULL/''，兼容存量行）；</li>
 *   <li>{@link #platformDefault()}：model_config 默认 active 行活读——applyModelConfigFromDb
 *       刷单例 hack 的替代数据源（管理面改表即生效）；</li>
 *   <li>启动种子：路由表为空时按 model_config 现状初始化两行（conversation 优先绑 glm 系模型
 *       承接 !193 yaml 分流语义，writer 绑默认模型），幂等。</li>
 * </ul>
 * 连接参数（apiKey/apiBase）一律来自路由绑定的 model_config 行（经 {@link CredentialDecrypter}
 * 解密）——agent-def.json 不再承载模型凭证，换供应商只改管理面一处。
 *
 * @since v1.0.0
 */
@Service
public class RouteService implements RouteLookup {
    /**
     * 路由会话。
     */
    public static final String ROUTE_CONVERSATION = "conversation";

    /**
     * ROUTE_WRITER 字段。
     */
    public static final String ROUTE_WRITER = "writer";

    /**
     * 路由意图。
     */
    public static final String ROUTE_INTENT = "intent";

    /** 对话/写作类模型的 category 值（与 {@code ModelConfigRepository.findDefaultActiveLlm()} 同口径）。 */
    public static final String CATEGORY_LLM = "llm";
    private static final Logger log = LoggerFactory.getLogger(RouteService.class);

    private final ModelRouteConfigRepository routeRepo;
    private final ModelConfigRepository modelRepo;
    private final CredentialDecrypter decrypter;

    public RouteService(ModelRouteConfigRepository routeRepo, ModelConfigRepository modelRepo,
                        CredentialDecrypter decrypter) {
        this.routeRepo = routeRepo;
        this.modelRepo = modelRepo;
        this.decrypter = decrypter;
    }

    /**
     * 接线 ModelRouter：启动即注入，此后全部 LLM 解析经路由表。 
     */
    @PostConstruct
    void wire() {
        ModelRouter.setRouteLookup(this);
        seedIfEmpty();
    }

    /**
     * 路由键归并：CONVERSATION → conversation，INTENT → intent（意图识别独立绑定），写作链各键 → writer。 
     *
     * @param routeKey 路由键。
     * @return 返回映射路由键的结果。
     */
    private String mapRouteKey(String routeKey) {
        if (ModelRouter.CONVERSATION.equals(routeKey)) {
            return ROUTE_CONVERSATION;
        }
        if (ModelRouter.INTENT.equals(routeKey)) {
            return ROUTE_INTENT;
        }
        return ROUTE_WRITER;
    }

    @Override
    public Optional<Route> routeOverride(String routeKey, String agentId) {
        String mapped = mapRouteKey(routeKey);
        List<ModelRouteConfigEntity> rows = routeRepo.findByRouteKey(mapped);
        if (rows == null || rows.isEmpty()) {
            return Optional.empty();
        }
        // ① (route_key, agentId) 精确行（"投价报告用 qwen、尽调用 glm"）
        // ② 该用途全局默认行（agent_id NULL/''——!260 存量行 ALTER 后为 NULL，种子行写 ''）
        ModelRouteConfigEntity hit = rows.stream()
            .filter(r -> agentId != null && !agentId.isBlank() && agentId.equals(r.getAgentId()))
            .findFirst()
            .or(() -> rows.stream()
                .filter(r -> r.getAgentId() == null || r.getAgentId().isBlank())
                .findFirst())
            .orElse(null);
        if (hit == null) {
            return Optional.empty();
        }
        return modelRepo.findById(hit.getModelConfigId())
            .filter(m -> "active".equals(m.getStatus()))
            .map(this::routeOf);
    }

    @Override
    public Optional<Route> platformDefault() {
        return platformDefaultConfig().map(this::routeOf);
    }

    /**
     * 平台默认模型「行」本体——{@link #platformDefault()} 的实体版，供只拿得到
     * {@link ModelConfigEntity} 的调用方复用同一口径（如 lead 的 {@code LlmProxyController}
     * 按 agentId 解析失败时的兜底，那里要拿实体交给 {@code LlmGatewayClient}）。
     * <p>口径与 {@link #platformDefault()} 严格一致：全 active 行里默认优先，否则第一个；
     * 密钥边界同 {@link #platformDefault()}——排除用户自建模型（userId 非空），平台默认的 Key
     * 会被全部流量消费。
     * <p>⚠️ <b>不做 category 过滤</b>（历史行为如此，避免灰度行为漂移）。调用方若需 llm 专属
     * 语义，请自行按 {@code getCategory()} 过滤。
     * <p>⚠️ <b>不要求 {@code is_default} 行存在</b>——管理面漏设「默认」时仍返回第一个 active
     * 行。这是刻意的：代理链路（{@code LlmProxyController.chooseModel}）原先用
     * {@code findDefaultActiveLlm()} 兜底，无默认标记即返 null ⇒ 调用方拿到 error、content 为空，
     * 表现为「骨架生成失败（OUTLINE_UNPARSEABLE：响应为空）」，界面上完全看不出是模型没配。
     *
     * @return 返回处理结果。
     */
    public Optional<ModelConfigEntity> platformDefaultConfig() {
        return platformDefaultConfig(null);
    }

    /**
     * {@link #platformDefaultConfig()} 的 category 限定版——给「必须是某类模型」的调用方用
     * （如 lead 的 {@code LlmProxyController} 代理链路：那是**对话/写作调用**，绝不能落到
     * embedding / rerank 行上）。语义与无参版**只差一层 category 过滤**：默认优先，否则第一个
     * active（仍排除用户自建）。
     * 
     * <p><b>为什么不做进无参版</b>：无参版被 {@link #platformDefault()} 复用，而那是
     * {@code ModelRouter} 的回落链，口径必须保持「不按 category 过滤」（历史行为，避免灰度
     * 行为漂移）。所以过滤能力加在重载上，由调用方按需显式指定。
     * 
     * <p><b>降级策略</b>：指定 category 后若**一条 active 行都没有**，回落到不过滤的口径并打
     * WARN——宁可退到一个类型可能不对的模型，也不要静默返空（那正是本方法要消灭的失败模式）。
     *
     * @param category 仅在该 category 内挑选；null/空 = 不按 category 过滤（等价无参版）
     * @return 返回处理结果。
     */
    public Optional<ModelConfigEntity> platformDefaultConfig(String category) {
        // 口径对齐退役的 applyModelConfigFromDb：全 active 行里默认优先，否则第一个
        // 密钥边界：排除用户自建模型（userId 非空）——平台默认的 Key 会被全部流量消费
        List<ModelConfigEntity> all = modelRepo.findByStatus("active").stream()
            .filter(m -> m.getUserId() == null || m.getUserId().isBlank())
            .toList();
        if (all.isEmpty()) {
            return Optional.empty();
        }

        if (category != null && !category.isBlank()) {
            List<ModelConfigEntity> scoped = all.stream()
                .filter(m -> category.equals(m.getCategory()))
                .toList();
            if (scoped.isEmpty()) {
                log.warn("RouteService: model_config no active category={} row, fall back to default resolution "
                        + "without category filtering", category);
            } else {
                return Optional.of(pickDefault(scoped));
            }
        }
        return Optional.of(pickDefault(all));
    }

    /**
     * 默认优先，否则第一个（列表非空由调用方保证）。 
     *
     * @param configs 参数 configs。
     * @return 返回挑选默认的结果。
     */
    private static ModelConfigEntity pickDefault(List<ModelConfigEntity> configs) {
        return configs.stream()
            .filter(ModelConfigEntity::isDefault)
            .findFirst()
            .orElse(configs.get(0));
    }

    /**
     * 会话覆盖解析（M3）：按 model_config_id 直取 Route——仅认 active 行。
     * 覆盖合法性（属主/开放选用）在写入会话时已校验（ConversationService.isModelUsable），
     * 此处只做存在性兜底：模型不可用（被删/停用）→ 返回 empty，回落路由表/默认链。
     *
     * @param modelConfigId 模型配置ID。
     * @return 返回模型配置ID对应的结果。
     */
    @Override
    public Optional<Route> routeByModelConfigId(String modelConfigId) {
        if (modelConfigId == null || modelConfigId.isBlank()) {
            return Optional.empty();
        }
        return modelRepo.findById(modelConfigId)
            .filter(m -> "active".equals(m.getStatus()))
            .map(this::routeOf);
    }

    /**
     * model_config 行 → Route：连接字段 + params 列解析为采样/思考槽位（批1 参数带出）。
     * timeout 不在 params（调用超时非生成参数）——维持 null，回落 agent-def/bootstrap 链。
     *
     * @param m 参数 m。
     * @return 返回处理结果。
     */
    private Route routeOf(ModelConfigEntity m) {
        com.openjiuwen.gateway.route.LlmParams p =
                com.openjiuwen.gateway.route.LlmParams.fromJsonOrNull(m.getParams()).orElse(null);
        return new Route(m.getProvider(), decrypt(m.getApiKeyEncrypted()), m.getApiBase(), m.getModel(),
                p != null ? p.temperature() : null,
                p != null ? p.maxTokens() : null,
                null,
                p != null ? p.topP() : null,
                p != null ? p.thinkingMode() : null,
                p != null ? p.thinkingEffort() : null,
                p != null ? p.thinkingBudget() : null,
                p != null ? p.extra() : null);
    }

    private String decrypt(String encrypted) {
        return encrypted == null ? "" : decrypter.decrypt(encrypted);
    }

    /** 启动种子：按 key 幂等补种（存量部署只补缺的行，不动已有绑定）。conversation 优先绑 glm 系
     * （承接 !193 分流），writer/intent 绑默认模型——intent 种子=默认模型，
     * 对齐 LlmClient 退役前 @PostConstruct 读默认行的行为（部署零漂移）。 */
    private void seedIfEmpty() {
        try {
            var defaults = modelRepo.findDefaultActiveLlm();
            if (defaults.isEmpty()) {
                log.info("RouteService: no default active model, skip route table seeding");
                return;
            }
            ModelConfigEntity writer = defaults.get(0);
            boolean isSeeded = false;
            if (routeRepo.findByRouteKey(ROUTE_WRITER).isEmpty()) {
                routeRepo.save(new ModelRouteConfigEntity(ROUTE_WRITER, "", writer.getId()));
                isSeeded = true;
            }
            if (routeRepo.findByRouteKey(ROUTE_CONVERSATION).isEmpty()) {
                ModelConfigEntity conv = modelRepo.findActiveByRoleContaining("").stream()
                    .filter(m -> m.getModel() != null && m.getModel().toLowerCase().startsWith("glm"))
                    .findFirst().orElse(writer);
                routeRepo.save(new ModelRouteConfigEntity(ROUTE_CONVERSATION, "", conv.getId()));
                isSeeded = true;
            }
            if (routeRepo.findByRouteKey(ROUTE_INTENT).isEmpty()) {
                routeRepo.save(new ModelRouteConfigEntity(ROUTE_INTENT, "", writer.getId()));
                isSeeded = true;
            }
            if (isSeeded) {
                log.info("RouteService: route table seeding done (conversation=glm preferred / writer=default / "
                        + "intent=default)");
            }
        } catch (DataAccessException e) {
            log.warn("RouteService seedIfEmpty failed (does not block startup): {}", e.getMessage());
        }
    }
}
