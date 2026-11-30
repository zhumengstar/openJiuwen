/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.model;

import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.gateway.config.TokenUsageRepository;
import com.openjiuwen.gateway.route.ModelRouteConfigEntity;
import com.openjiuwen.gateway.route.ModelRouteConfigRepository;
import com.openjiuwen.gateway.route.RouteService;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.admin.user.UserRepository;
import com.openjiuwen.mvp.MvpConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型配置管理 Controller（批次1）。
 * 
 * <p>两类端点：
 * <ul>
 *   <li>{@code /admin/models} — 前端管理后台用（CRUD + 测试），apiKey 脱敏返回。</li>
 *   <li>{@code /registry/model-config?role=xxx} — 子 Agent 启动时拉取（不下发 apiKey，仅返回 provider/apiBase/model）。</li>
 * </ul>
 * 
 * <p>apiKey：入库 AES 加密，管理 API 返回脱敏串（前缀 + 末 4 位），
 * 子 Agent 拉取端点不下发 apiKey（密钥收口），仅返回 provider/apiBase/model。
 *
 * @since v1.0.0
 */
@RestController
public class ModelConfigController {
    private static final Logger log = LoggerFactory.getLogger(ModelConfigController.class);

    private final ModelConfigRepository repo;
    private final AesUtil aes;
    private final TokenUsageRepository tokenUsageRepo;
    private final com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService agentBuilderService;
    private final ModelRouteConfigRepository routeRepo;
    private final com.openjiuwen.gateway.client.ModelValidator modelValidator;
    private final UserRepository userRepo;

    @Value("${agent.llm.provider:openai}")
    private String fallbackProvider;
    @Value("${agent.llm.api-key:${API_KEY:}}")
    private String fallbackApiKey;
    @Value("${agent.llm.api-base:}")
    private String fallbackApiBase;
    @Value("${agent.llm.model:demo-model-a}")
    private String fallbackModel;

    public ModelConfigController(ModelConfigRepository repo, AesUtil aes,
                                TokenUsageRepository tokenUsageRepo,
                                com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService agentBuilderService,
                                ModelRouteConfigRepository routeRepo,
                                com.openjiuwen.gateway.client.ModelValidator modelValidator,
                                UserRepository userRepo) {
        this.repo = repo;
        this.aes = aes;
        this.tokenUsageRepo = tokenUsageRepo;
        this.agentBuilderService = agentBuilderService;
        this.routeRepo = routeRepo;
        this.modelValidator = modelValidator;
        this.userRepo = userRepo;
    }

    /**
     * 用户自建模型（userId 非空）对管理员只读：只能看（含属主标注），不能改/删/绑路由——配置归用户本人管。 
     *
     * @param m 参数 m。
     * @return 返回布尔结果。
     */
    private static boolean isUserOwned(ModelConfigEntity m) {
        return m.getUserId() != null && !m.getUserId().isBlank();
    }

    private ModelConfigEntity requireNotUserOwned(String id) {
        ModelConfigEntity m = repo.findById(id).orElseThrow();
        if (isUserOwned(m)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "用户自建模型仅用户本人可管理（属主: " + m.getUserId() + "）");
        }
        return m;
    }

    // ===================== 前端管理 API（/admin/models，脱敏）=====================

    /**
     * 模型列表（带近 1 小时调用健康度）。
     * <p>一次性聚合 token_usage 近 1h 的 model → {totalCalls/successCalls/failedCalls}，
     * 注入到每个模型的 view（successRate = successCalls/totalCalls，无调用时 null）。
     * 1h 窗口反映"当前状态"，故障恢复后很快归零，不混入历史。
     *
     * @return 返回列表的结果。
     */
    @GetMapping("/admin/models")
    public List<Map<String, Object>> list() {
        // 近 1h 模型健康度聚合：model(model ID) → 聚合
        java.time.LocalDateTime since = java.time.LocalDateTime.now().minusHours(1);
        Map<String, com.openjiuwen.gateway.config.TokenUsageRepository.ModelHealthAgg> tmp;
        try {
            tmp = tokenUsageRepo.aggregateHealthByModel(since).stream()
                    .collect(java.util.stream.Collectors.toMap(
                            com.openjiuwen.gateway.config.TokenUsageRepository.ModelHealthAgg::getModel,
                            h -> h,
                            (a, b) -> a));
        } catch (DataAccessException e) {
            // 聚合失败（如表未建/旧库无 status 列）不阻断模型列表，降级为无健康度
            log.warn("aggregateHealthByModel failed (degrade without success rate): {}", e.getMessage());
            tmp = Map.of();
        }
        final Map<String, com.openjiuwen.gateway.config.TokenUsageRepository.ModelHealthAgg> health = tmp;
        // 属主标注：用户自建模型带 ownerUsername，管理面可见「是谁的模型」（只读，见 update/delete 守卫）
        java.util.Map<String, String> usernames = new java.util.HashMap<>();
        userRepo.findAll().forEach(u -> usernames.put(u.getId(), u.getUsername()));
        return repo.findAll().stream().map(m -> {
            Map<String, Object> v = withHealth(toMaskedView(m), health.get(m.getModel()));
            if (isUserOwned(m)) {
                v.put("ownerUsername", usernames.get(m.getUserId()));
            }
            return v;
        }).toList();
    }

    /**
     * 给模型 view 注入近 24h 健康度字段（无调用数据时 totalCalls=0/successRate=null，前端显"—"）。 
     *
     * @param v 参数 v。
     * @param h 参数 h。
     * @return 返回处理结果。
     */
    private Map<String, Object> withHealth(Map<String, Object> v,
                                           com.openjiuwen.gateway.config.TokenUsageRepository.ModelHealthAgg h) {
        long totalCalls = 0L;
        long successCalls = 0L;
        long failedCalls = 0L;
        if (h != null) {
            totalCalls = h.getTotalCalls() == null ? 0 : h.getTotalCalls();
            successCalls = h.getSuccessCalls() == null ? 0 : h.getSuccessCalls();
            failedCalls = h.getFailedCalls() == null ? 0 : h.getFailedCalls();
        }
        v.put("totalCalls", totalCalls);
        v.put("successCalls", successCalls);
        v.put("failedCalls", failedCalls);
        v.put("successRate", totalCalls == 0 ? null : (double) successCalls / totalCalls);
        return v;
    }

    /**
     * 创建。
     *
     * @param body 请求体。
     * @return 返回创建的结果。
     */
    @PostMapping("/admin/models")
    public Map<String, Object> create(@RequestBody ModelConfigEntity body) {
        if (body.getId() == null || body.getId().isBlank()) {
            body.setId("m_" + System.currentTimeMillis());
        }
        validateProviderFormat(body.getProvider());
        if (body.getApiKeyEncrypted() != null && !body.getApiKeyEncrypted().isBlank()) {
            body.setApiKeyEncrypted(aes.encrypt(body.getApiKeyEncrypted()));
        }
        if (body.getCategory() == null) {
            body.setCategory("llm");
        }
        if (body.getStatus() == null) {
            body.setStatus("active");
        }
        // 平台模型 user_selectable 可开放给用户选用（M3）；userId 恒为 null（管理面建的都是平台模型）
        body.setUserSelectable(body.isUserSelectable());
        body.setUserId(null);
        repo.save(body);
        log.info("Model config created: {} ({})", body.getId(), body.getName());
        // M1：模型热刷新退役——gateway RouteService.platformDefault() 每次解析活读 model_config
        // 默认行，改表即生效无需刷单例；保留通用配置副作用。
        MvpConfig.get().reviewEnabled = false;
        return toMaskedView(body);
    }

    /**
     * 更新。
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/admin/models/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody ModelConfigEntity body) {
        ModelConfigEntity existing = requireNotUserOwned(id);
        if (body.getProvider() != null) {
            validateProviderFormat(body.getProvider());
        }
        if (body.getName() != null) {
            existing.setName(body.getName());
        }
        if (body.getProvider() != null) {
            existing.setProvider(body.getProvider());
        }
        if (body.getModel() != null) {
            existing.setModel(body.getModel());
        }
        if (body.getApiBase() != null) {
            existing.setApiBase(body.getApiBase());
        }
        if (body.getCategory() != null) {
            existing.setCategory(body.getCategory());
        }
        if (body.getRoles() != null) {
            existing.setRoles(body.getRoles());
        }
        if (body.getStatus() != null) {
            existing.setStatus(body.getStatus());
        }
        if (body.getParams() != null) {
            existing.setParams(body.getParams()); // 批1：params JSON 透传
        } else {
            existing.setParams(null); // 批2：表单清空即清列
        }
        existing.setDefault(body.isDefault());
        existing.setUserSelectable(body.isUserSelectable());  // 「开放给用户选用」开关（表单恒提交）
        // apiKey：非空才更新（避免脱敏值覆盖密文）
        if (body.getApiKeyEncrypted() != null && !body.getApiKeyEncrypted().isBlank()
                && !body.getApiKeyEncrypted().contains("****")) {
            existing.setApiKeyEncrypted(aes.encrypt(body.getApiKeyEncrypted()));
        }
        repo.save(existing);
        // M1：模型热刷新退役——gateway RouteService.platformDefault() 每次解析活读 model_config
        // 默认行，改表即生效无需刷单例；保留通用配置副作用。
        MvpConfig.get().reviewEnabled = false;
        return toMaskedView(existing);
    }

    /**
     * 删除。
     *
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/admin/models/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        requireNotUserOwned(id);
        repo.deleteById(id);
        // M1：同上，平台默认活读无需刷单例；保留通用配置副作用。
        MvpConfig.get().reviewEnabled = false;
        return Map.of("ok", true);
    }

    // ===================== 模型路由（MR-1：对话/写作用途绑定，改绑定即生效）=====================

    /**
     * 查当前路由绑定：[{routeKey, modelConfigId, modelName}]。 
     *
     * @return 返回处理结果。
     */
    @GetMapping("/admin/model-routes")
    public List<Map<String, Object>> getRoutes() {
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (ModelRouteConfigEntity r : routeRepo.findAll()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("routeKey", r.getRouteKey());
            v.put("modelConfigId", r.getModelConfigId());
            v.put("modelName", repo.findById(r.getModelConfigId()).map(ModelConfigEntity::getName).orElse("(已删除)"));
            result.add(v);
        }
        return result;
    }

    /**
     * 保存路由绑定。body: {conversation: modelId, writer: modelId, intent: modelId}（缺省键不动）。
     * 每次解析现查路由表，保存后下一次对话/写作/意图识别即用新模型，无需重启。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PutMapping("/admin/model-routes")
    public Map<String, Object> saveRoutes(@RequestBody Map<String, String> body) {
        int saved = 0;
        for (String key : new String[]{RouteService.ROUTE_CONVERSATION, RouteService.ROUTE_WRITER,
                RouteService.ROUTE_INTENT}) {
            String modelId = body.get(key);
            if (modelId == null || modelId.isBlank()) {
                continue;
            }
            ModelConfigEntity m = repo.findById(modelId).orElseThrow(
                () -> new IllegalArgumentException("模型不存在: " + modelId));
            if (isUserOwned(m)) {
                // 密钥边界：用户自建模型的 Key 只服务属主的会话覆盖，不得成为平台默认（会被全部流量消费）
                throw new IllegalArgumentException("用户自建模型不能绑定为平台默认模型: " + m.getName());
            }
            routeRepo.save(new ModelRouteConfigEntity(key, m.getId()));
            saved++;
        }
        log.info("Model routes saved: {} binding(s) {}", saved, body);
        return Map.of("ok", true, "saved", saved);
    }

    /**
     * 模型测试 — 弹框输入问题，真实调用模型返回完整回复（比 ping 可靠）。
     * body: {prompt} 用户输入的测试问题（空则用默认"回复OK"）。
     * 返回 {ok, reply, message}：reply 为模型完整回复文本。
     * M2：上游调用收编 gateway {@link ModelValidator}（30s 超时），本端点只做选行+包装。
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/admin/models/{id}/test")
    public Map<String, Object> test(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        ModelConfigEntity m = repo.findById(id).orElseThrow();
        String prompt = (body != null && body.get("prompt") != null && !body.get("prompt").toString().isBlank())
                ? body.get("prompt").toString() : "回复 OK";
        try {
            com.openjiuwen.gateway.client.ModelValidator.TestChatResult r = modelValidator.testChatDetailed(m, prompt);
            String mismatch = (r.upstreamModel() != null && !r.upstreamModel().isBlank()
                    && !r.upstreamModel().equalsIgnoreCase(m.getModel()))
                ? "\n\n⚠ 注意：上游实际服务模型为「" + r.upstreamModel() + "」，与配置的「" + m.getModel() + "」不符，请核对模型 ID"
                : "";
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("reply", r.reply() + mismatch);
            result.put("message", mismatch.isEmpty() ? "模型连通正常" : "连通正常，但上游实际模型与配置不符");
            // 批2：实际发出的 payload（经格式翻译）与翻译告警——格式配错/参数越界一眼可见
            result.put("payload", r.payload());
            result.put("warnings", r.warnings());
            return result;
        } catch (IllegalArgumentException | java.io.IOException e) {
            // 边界兜底：跨服务模型连通性测试调用（HTTP）网络/解析失败，统一返回失败提示
            return Map.of("ok", false, "reply", "", "message", "测试失败: " + e.getMessage());
        } catch (InterruptedException e) {
            return Map.of("ok", false, "reply", "", "message", "测试失败: 请求被中断");
        }
    }

    /**
     * 接口格式能力目录（批2 UI 消费）：7 格式注册表 → 前端据此渲染滑杆范围（temperatureRange/
     * topPRange）、思考区显隐（thinkingStyle）、effort 下拉（effortOptions）、关思考置灰
     * （supportsThinkingToggle + noToggleModelPrefixes/Contains 模型族特例）。anthropic 待核实
     * 不在 ALL 内（UI 隐藏）。
     *
     * @return 返回处理结果。
     */
    @GetMapping("/admin/model-formats")
    public List<com.openjiuwen.gateway.format.ApiFormatSpec> modelFormats() {
        return com.openjiuwen.gateway.format.ApiFormatRegistry.ALL;
    }

    // ===================== 子 Agent 拉取端点（/registry/model-config）=====================

    /**
     * 子 Agent 启动时拉取模型配置（不下发 apiKey，仅返回 provider/apiBase/model）。
     * <p>逻辑：
     * <ul>
     *   <li>category 非空（如 embedding）：按 category 查默认 active 模型（复用 findByStatusAndIsDefaultTrueAndCategory）。
     *       用于子 Agent 构造 KnowledgeService 的 embedding 配置。</li>
     *   <li>category 空：查 roles 含该角色 + active 的模型，优先 is_default；库无配置 fallback 环境变量。</li>
     * </ul>
     *
     * @param role 岗位。
     * @param category 分类。
     * @return 返回岗位对应的结果。
     */
    @GetMapping("/registry/model-config")
    public Map<String, Object> fetchByRole(@RequestParam(required = false) String role,
                                           @RequestParam(required = false) String category) {
        ModelConfigEntity chosen = null;
        if (category != null && !category.isBlank()) {
            // 按 category 查默认 active（embedding/multimodal）
            List<ModelConfigEntity> defaults = repo.findByStatusAndIsDefaultTrueAndCategory("active", category);
            if (defaults.isEmpty()) {
                // 无默认则取该 category 第一个 active
                List<ModelConfigEntity> any = repo.findByStatusAndCategory("active", category);
                chosen = any.isEmpty() ? null : any.get(0);
            } else {
                chosen = defaults.get(0);
            }
        } else if (role != null && !role.isBlank()) {
            List<ModelConfigEntity> candidates = repo.findActiveByRoleContaining(role);
            chosen = candidates.stream().filter(ModelConfigEntity::isDefault).findFirst()
                    .orElse(candidates.isEmpty() ? null : candidates.get(0));
        } else {
            // category 与 role 均未指定：chosen 保持 null，落入下方默认 LLM 兜底（G.CTL.02 补全 else，行为不变）
            log.debug("fetchByRole without category/role, falling back to default LLM");
        }
        if (chosen == null) {
            // 无角色或无匹配：取默认 LLM
            List<ModelConfigEntity> defaults = repo.findDefaultActiveLlm();
            chosen = defaults.isEmpty() ? null : defaults.get(0);
        }
        // 密钥边界：用户自建模型仅供属主会话覆盖路径使用，绝不作为平台/子 Agent 模型下发
        if (chosen != null && isUserOwned(chosen)) {
            chosen = null;
        }

        if (chosen != null) {
            log.info("Model config fetched: {} for role={}", chosen.getModel(), role);
            // 密钥收口:不下发 apiKey(子 Agent 经 /api/llm/chat 代理调 LLM,无需密钥)。
            // 只下发 provider/apiBase/model 供子 Agent 展示/fallback,apiKey 留 lead-agent 代理侧。
            return Map.of(
                    "provider", chosen.getProvider(),
                    "apiBase", chosen.getApiBase(),
                    "model", chosen.getModel(),
                    "source", "db");
        }

        // fallback：lead-agent 自己的环境变量配置（同样不下发 apiKey）
        log.info("No model config in DB for role={}, using env fallback", role);
        return Map.of(
                "provider", fallbackProvider,
                "apiBase", fallbackApiBase,
                "model", fallbackModel,
                "source", "env-fallback");
    }

    /**
     * 子 Agent 拉取该 role 可用的模型列表（多模型自决：子 Agent 自己决定用哪个，调 /api/llm/chat 时带 modelId）。
     * <p>返回 [{id, model, provider, category, isDefault}]，**不下发 apiKey/apiBase**（密钥收口，子 Agent 经 /api/llm/chat 代理调，无需密钥）。
     * <p>role 为空时返回全部 active 模型（admin/全角色视图）；role 指定但无匹配返回空数组。
     * 与原 /registry/model-config（返单个）并存，旧子 Agent 不受影响。
     *
     * @param role 岗位。
     * @return 返回岗位对应的结果。
     */
    @GetMapping("/registry/model-config/list")
    public List<Map<String, Object>> listByRole(@RequestParam(required = false) String role) {
        List<ModelConfigEntity> models;
        if (role == null || role.isBlank()) {
            models = repo.findByStatus("active");
        } else {
            models = repo.findActiveByRoleContaining(role);
        }
        // 密钥边界：注册表只暴露平台模型，用户自建模型不进子 Agent 可选列表
        models = models.stream().filter(m -> !isUserOwned(m)).toList();
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (ModelConfigEntity m : models) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", m.getId());
            v.put("model", m.getModel());
            v.put("provider", m.getProvider());
            v.put("category", m.getCategory());
            v.put("isDefault", m.isDefault());
            result.add(v);
        }
        log.info("Model config list fetched: {} model(s) for role={}", result.size(), role);
        return result;
    }

    // ===================== 辅助 =====================

    /**
     * 转脱敏视图（apiKey → 前缀 + 末 4 位）。 
     *
     * @param m 参数 m。
     * @return 返回处理结果。
     */
    private Map<String, Object> toMaskedView(ModelConfigEntity m) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", m.getId());
        v.put("name", m.getName());
        v.put("provider", m.getProvider());
        v.put("model", m.getModel());
        v.put("apiBase", m.getApiBase());
        String apiKey = aes.decrypt(m.getApiKeyEncrypted());
        v.put("apiKeyMasked", apiKey == null || apiKey.isEmpty() ? null : AesUtil.mask(apiKey));
        v.put("category", m.getCategory());
        v.put("roles", m.getRoles());
        v.put("isDefault", m.isDefault());
        v.put("userSelectable", m.isUserSelectable());
        v.put("userId", m.getUserId());
        v.put("status", m.getStatus());
        v.put("params", m.getParams());  // 批1：采样/思考参数 JSON 原样回显（管理台表单消费）
        return v;
    }

    /**
     * provider 语义收口为「接口格式」枚举（批1 网关参数方案 §四/§七）：未知值拒绝，
     * 引导改 generic（其他一切 OpenAI 兼容端点的兜底格式）。 
     *
     * @param provider 提供者。
     */
    private void validateProviderFormat(String provider) {
        if (provider == null || provider.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "接口格式不能为空（可选: " + formatIds() + "）");
        }
        if (!com.openjiuwen.gateway.format.ApiFormatRegistry.known(provider)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "未知接口格式: " + provider + "（可选: " + formatIds() + "）");
        }
    }

    private String formatIds() {
        StringBuilder sb = new StringBuilder();
        for (com.openjiuwen.gateway.format.ApiFormatSpec s : com.openjiuwen.gateway.format.ApiFormatRegistry.ALL) {
            if (sb.length() > 0) {
                sb.append("/");
            }
            sb.append(s.id());
        }
        return sb.toString();
    }
}
