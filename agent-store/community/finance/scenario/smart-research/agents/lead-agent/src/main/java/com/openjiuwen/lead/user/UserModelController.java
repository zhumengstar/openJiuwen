/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import com.openjiuwen.gateway.client.ModelValidator;
import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.security.AuthContext;
import com.openjiuwen.lead.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户面「我的模型」API（M3 用户侧 BYOK）——设计 §M3：管理面/用户面共用一套 gateway 配置域。
 * 
 * <p>可见范围（强制 owner 过滤）：<b>自建模型 ∪ 平台开放选用模型（user_selectable）</b>，其余一律不可见。
 * <ul>
 *   <li>自建（user_id=当前用户）：可编辑/删除/连通测试；</li>
 *   <li>平台共享（user_selectable=true）：只读可选用，永不可编辑/删除，apiKey 永不下发。</li>
 * </ul>
 * 
 * <p><b>端点校验</b>：用户提交的自定义 apiBase 在创建/更新/连通测试前都过
 * {@link ModelValidator#validateUserEndpoint}（仅做 http/https 格式与 host 校验）；
 * 管理面自带配置不受限。apiKey 一律 AES 加密落库、接口返回脱敏。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/user/models")
public class UserModelController {
    private static final Logger log = LoggerFactory.getLogger(UserModelController.class);

    private final ModelConfigRepository repo;
    private final AesUtil aes;
    private final ModelValidator modelValidator;
    private final com.openjiuwen.gateway.route.RouteService routeService;

    public UserModelController(ModelConfigRepository repo, AesUtil aes, ModelValidator modelValidator,
                               com.openjiuwen.gateway.route.RouteService routeService) {
        this.repo = repo;
        this.aes = aes;
        this.modelValidator = modelValidator;
        this.routeService = routeService;
    }

    /**
     * 我的模型列表：自建（全部状态）∪ 平台开放选用（仅 active）。 
     *
     * @param req 请求。
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest req) {
        String userId = requireUserId(req);
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        // 平台共享段（只读可选用）
        for (ModelConfigEntity m : repo.findByUserSelectableTrueAndStatus("active")) {
            byId.put(m.getId(), toView(m, false));
        }
        // 自建段（覆盖同 id 的共享视图——自建 id 前缀 um_ 理论不会撞，防御式覆盖）
        for (ModelConfigEntity m : repo.findByUserId(userId)) {
            byId.put(m.getId(), toView(m, true));
        }
        result.addAll(byId.values());
        return result;
    }

    /**
     * 新建自建模型。 
     *
     * @param req 请求。
     * @param body 请求体。
     * @return 返回创建的结果。
     */
    @PostMapping
    public Map<String, Object> create(HttpServletRequest req, @RequestBody ModelConfigEntity body) {
        if (body.getName() == null || body.getName().isBlank()
                || body.getModel() == null || body.getModel().isBlank()
                || body.getApiBase() == null || body.getApiBase().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "名称、模型 ID、API 地址均为必填");
        }
        if (body.getApiKeyEncrypted() == null || body.getApiKeyEncrypted().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "API Key 不能为空");
        }
        try {
            modelValidator.validateUserEndpoint(body.getApiBase());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        ModelConfigEntity m = new ModelConfigEntity();
        m.setId("um_" + System.currentTimeMillis());
        m.setName(body.getName().trim());
        m.setProvider(body.getProvider() == null || body.getProvider().isBlank() ? "openai" : body.getProvider().trim(
                ));
        m.setModel(body.getModel().trim());
        m.setApiBase(body.getApiBase().trim());
        m.setApiKeyEncrypted(aes.encrypt(body.getApiKeyEncrypted()));
        m.setCategory("llm");
        m.setStatus("active");
        // 批2：BYOK 模型同样支持采样/思考参数（LlmParams JSON）——只作用于本人会话覆盖路径
        if (body.getParams() != null) {
            m.setParams(body.getParams());
        }
        String userId = requireUserId(req);
        m.setUserId(userId);            // 强制属主=当前用户（防越权注入）
        m.setUserSelectable(false);     // 自建模型不参与平台共享
        repo.save(m);
        log.info("User model created: id={} userId={} model={}", m.getId(), userId, m.getModel());
        return toView(m, true);
    }

    /**
     * 更新自建模型（仅属主）。 
     *
     * @param req 请求。
     * @param id ID。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/{id}")
    public Map<String, Object> update(HttpServletRequest req, @PathVariable String id,
                                      @RequestBody ModelConfigEntity body) {
        String userId = requireUserId(req);
        ModelConfigEntity m = repo.findById(id).orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在"));
        requireOwner(userId, m);
        if (body.getName() != null && !body.getName().isBlank()) {
            m.setName(body.getName().trim());
        }
        if (body.getProvider() != null && !body.getProvider().isBlank()) {
            m.setProvider(body.getProvider().trim());
        }
        if (body.getModel() != null && !body.getModel().isBlank()) {
            m.setModel(body.getModel().trim());
        }
        if (body.getApiBase() != null && !body.getApiBase().isBlank()) {
            try {
                modelValidator.validateUserEndpoint(body.getApiBase());
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
            m.setApiBase(body.getApiBase().trim());
        }
        // apiKey：非空且非脱敏值才更新
        if (body.getApiKeyEncrypted() != null && !body.getApiKeyEncrypted().isBlank()
                && !body.getApiKeyEncrypted().contains("****")) {
            m.setApiKeyEncrypted(aes.encrypt(body.getApiKeyEncrypted()));
        }
        // 批2：params JSON 透传/清空（BYOK 模型同样支持采样/思考参数）
        if (body.getParams() != null) {
            m.setParams(body.getParams());
        } else {
            m.setParams(null);
        }
        repo.save(m);
        log.info("User model updated: id={} userId={}", id, userId);
        return toView(m, true);
    }

    /**
     * 删除自建模型（仅属主）。 
     *
     * @param req 请求。
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(HttpServletRequest req, @PathVariable String id) {
        String userId = requireUserId(req);
        ModelConfigEntity m = repo.findById(id).orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在"));
        requireOwner(userId, m);
        repo.deleteById(id);
        log.info("User model deleted: id={} userId={}", id, userId);
        return Map.of("ok", true);
    }

    /**
     * 连通测试：自建模型过端点格式校验后真实调一次；平台共享模型也可测（用平台侧凭证，不下发明文）。
     * 返回 {ok, reply, message}。
     *
     * @param req 请求。
     * @param id ID。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/{id}/test")
    public Map<String, Object> test(HttpServletRequest req, @PathVariable String id,
                                    @RequestBody(required = false) Map<String, Object> body) {
        String userId = requireUserId(req);
        ModelConfigEntity m = repo.findById(id).orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在"));
        boolean isOwn = userId.equals(m.getUserId());
        if (!isOwn && !m.isUserSelectable()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权使用该模型");
        }
        String prompt = (body != null && body.get("prompt") != null && !body.get("prompt").toString().isBlank())
                ? body.get("prompt").toString() : "回复 OK";
        try {
            if (isOwn) {
                modelValidator.validateUserEndpoint(m.getApiBase());
            }
            ModelValidator.TestChatResult r = modelValidator.testChatDetailed(m, prompt);
            String mismatch = (r.upstreamModel() != null && !r.upstreamModel().isBlank()
                    && !r.upstreamModel().equalsIgnoreCase(m.getModel()))
                ? "\n\n⚠ 注意：上游实际服务模型为「" + r.upstreamModel() + "」，与配置的「" + m.getModel() + "」不符，请核对模型 ID"
                : "";
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("reply", r.reply() + mismatch);
            result.put("message", mismatch.isEmpty() ? "模型连通正常" : "连通正常，但上游实际模型与配置不符");
            // 批2：实际发出 payload（含格式翻译思考字段）与翻译告警
            result.put("payload", r.payload());
            result.put("warnings", r.warnings());
            return result;
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "reply", "", "message", e.getMessage());
        } catch (java.io.IOException e) {
            return Map.of("ok", false, "reply", "", "message", "测试失败: " + e.getMessage());
        } catch (InterruptedException e) {
            return Map.of("ok", false, "reply", "", "message", "测试失败: 请求被中断");
        }
    }

    /**
     * 写作链当前默认模型（写作模型卡 placeholder 展示「平台默认：xxx」）：路由表 writer 行绑定，
     * 无绑定/行失效走平台默认行。model_config_id 语义的默认不可被用户「选中」（只读展示）。
     *
     * @return 返回处理结果。
     */
    @GetMapping("/default-writer")
    public Map<String, Object> defaultWriter() {
        java.util.Optional<com.openjiuwen.gateway.route.Route> r = routeService.routeOverride(
                com.openjiuwen.gateway.route.ModelRouter.P3_WRITER, null);
        if (r.isEmpty()) {
            r = routeService.platformDefault();
        }
        return r.<Map<String, Object>>map(route -> Map.of(
                "model", route.model() == null ? "" : route.model(),
                "provider", route.provider() == null ? "" : route.provider()))
            .orElseGet(Map::of);
    }

    // ===================== 辅助 =====================

    private void requireOwner(String userId, ModelConfigEntity m) {
        if (m.getUserId() == null || !m.getUserId().equals(userId)) {
            // 管理员发布模型对用户只读
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    m.isUserSelectable() ? "管理员发布的模型仅可选用，不可编辑或删除" : "只能管理自己创建的模型");
        }
    }

    /**
     * 脱敏视图：own 标记来源；apiKey 永不返回明文（共享模型连脱敏值也不给）。 
     *
     * @param m 参数 m。
     * @param isOwn 自有。
     * @return 返回处理结果。
     */
    private Map<String, Object> toView(ModelConfigEntity m, boolean isOwn) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", m.getId());
        v.put("name", m.getName());
        v.put("provider", m.getProvider());
        v.put("model", m.getModel());
        v.put("apiBase", m.getApiBase());
        if (isOwn) {
            String apiKey = aes.decrypt(m.getApiKeyEncrypted());
            v.put("apiKeyMasked", apiKey == null || apiKey.isEmpty() ? null : AesUtil.mask(apiKey));
        }
        v.put("isDefault", m.isDefault());
        v.put("status", m.getStatus());
        v.put("own", isOwn);
        v.put("shared", !isOwn);
        v.put("params", m.getParams());   // 批2：BYOK 采样/思考参数（JSON，可空）
        return v;
    }

    /**
     * 接口格式能力目录（批2 用户面 BYOK 表单：滑杆范围/思考区显隐/effort 档数据源）。
     *  ⚠️ 历史坑（2026-09-10 线上实证）：本类类级 @RequestMapping("/api/user/models")，
     *  方法级再写全路径 "/api/user/model-formats" 会被 Spring 拼接成
     *  /api/user/models/api/user/model-formats → 前端请求实际 404（SpaErrorController 兜底），
     *  用户面 formats 目录加载失败被静默吞掉 → 思考参数区整个不渲染。已迁至 UserResourceController
     *  （类前缀 /api/user，方法 /model-formats 拼出正确路径）。 
     *
     * @param req 请求。
     * @return 返回处理结果。
     */

    private String requireUserId(HttpServletRequest req) {
        UserPrincipal p = AuthContext.current(req).orElse(null);
        if (p == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录");
        }
        return p.userId();
    }
}
