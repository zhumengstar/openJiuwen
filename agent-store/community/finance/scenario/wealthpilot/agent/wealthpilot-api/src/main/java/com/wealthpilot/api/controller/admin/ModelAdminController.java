/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller.admin;

import com.wealthpilot.agent.ping.ModelPingService;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.dto.admin.AdminTestResponses;
import com.wealthpilot.api.dto.admin.ModelRowDto;
import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.store.ModelAdminStore;
import lombok.RequiredArgsConstructor;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

/**
 * 模型配置管理 API（重写，逐端点对齐 Python backend/app/api/admin_model.py 与
 * frontend/src/api.ts 契约）。路径为 <b>/api/admin/model（单数！前端契约）</b>。
 *
 * <ul>
 * <li>GET "" → {"models":[ModelRowDto]}（token 永不明文，只回打码 + token_set）</li>
 * <li>POST "" 新建（Python ModelIn：缺必填 400；role 限 main/impression/standby；
 * name UNIQUE → DataIntegrityViolation → advice 409）→ 裸 ModelRowDto</li>
 * <li>PUT /{id} 部分更新（body 以 Map 接收模拟 FastAPI exclude_unset；token 三态由
 * ModelAdminStore.updateModel(id, Map) 实现）→ 裸 ModelRowDto</li>
 * <li>DELETE /{id} → {"ok":true}</li>
 * <li>POST /{id}/test 按行配置 ping（初印象用途关 thinking）→ {**result,"model":...}</li>
 * <li>POST /test 草稿 ping（token 空且带 model_id → 回落已存行 token）→ result（无 model 键）</li>
 * </ul>
 *
 * <p>每次写成功（create/update/delete）后 agentRuntime.reloadModel()（Python runtime.reload_model()
 * 同款：重建 Model 快照 + 清空 agent 缓存）。测试端点不触发 reload。</p>
 *
 * @since 0.1.0
 */
@RestController
@RequestMapping("/api/admin/model")
@RequiredArgsConstructor
public class ModelAdminController {
    /**
     * Python admin_model.py ROLES 同款
     */
    static final List<String> ROLES = List.of("main", "impression", "standby");

    /**
     * Python: f"role 必须是 {'/'.join(ROLES)}"
     */
    static final String ROLE_DETAIL = "role 必须是 main/impression/standby";

    private final ModelAdminStore modelAdminStore;
    private final ModelPingService modelPingService;
    private final AgentRuntime agentRuntime;

    /**
     * Python list_models：{"models": [_to_dict(r) for r in rows]}
     */
    @GetMapping
    public Map<String, Object> list() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("models", modelAdminStore.listModels().stream().map(ModelRowDto::from).toList());
        return body;
    }

    /**
     * Python create_model：必填校验（strip 后非空）→ role 白名单 → add_model → reload → _to_dict(row)
     *
     * @param payload payload
     * @return result
     */
    @PostMapping
    public ModelRowDto create(@RequestBody Map<String, Object> payload) {
        String name = AdminPayloads.str(payload.get("name")).strip();
        String baseUrl = AdminPayloads.str(payload.get("base_url")).strip();
        String model = AdminPayloads.str(payload.get("model")).strip();
        if (name.isEmpty() || baseUrl.isEmpty() || model.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name、base_url、model 必填");
        }

        // Python ModelIn: role: str = "standby"（缺省 standby），不在 ROLES → 400
        String role = payload.get("role") == null ? "standby" : AdminPayloads.str(payload.get("role"));
        if (!ROLES.contains(role)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ROLE_DETAIL);
        }
        ModelConfig row;
        try {
            // Python ModelIn 默认值：token or "" / enabled=True / thinking_budget=1024 / max_tokens=8192
            row = modelAdminStore.addModel(
                    name, baseUrl, model,
                    AdminPayloads.str(payload.get("token")),
                    role,
                    AdminPayloads.intOr(payload.get("thinking_budget"), 1024, "thinking_budget"),
                    AdminPayloads.intOr(payload.get("max_tokens"), 8192, "max_tokens"),
                    AdminPayloads.boolOr(payload.get("enabled"), true, "enabled"));
        } catch (IllegalArgumentException e) {
            // pydantic 类型不合法 422 → 本项目契约 400
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        // name UNIQUE 冲突：store.saveAndFlush 当场抛 DataIntegrityViolationException → advice 409
        agentRuntime.reloadModel();
        return ModelRowDto.from(row);
    }

    /**
     * Python update_model：先 404 校验，再 role 白名单，再 store.update_model(exclude_unset 语义)。
     * body 以 Map 接收：键缺省/null = 不改；token 三态（""=清除、有值=更新）由 store 实现；
     * name/base_url/model 字符串 strip（Python payload.x.strip() if not None 同款）。
     *
     * @param id id
     * @param payload payload
     * @return result
     */
    @PutMapping("/{id}")
    public ModelRowDto update(@PathVariable Integer id, @RequestBody Map<String, Object> payload) {
        if (modelAdminStore.getModel(id) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在");
        }

        // Python: payload.role is not None and payload.role not in ROLES → 400
        Object role = payload.get("role");
        if (role != null && !ROLES.contains(AdminPayloads.str(role))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ROLE_DETAIL);
        }
        Map<String, Object> patch = new LinkedHashMap<>(payload);
        AdminPayloads.stripStringKeys(patch, "name", "base_url", "model");
        ModelConfig row;
        try {
            row = modelAdminStore.updateModel(id, patch).orElse(null);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        if (row == null) { // 并发删除竞态兜底（入口已 404 校验）
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在");
        }
        agentRuntime.reloadModel();
        return ModelRowDto.from(row);
    }

    /**
     * Python delete_model：get 404 校验 → delete → reload → {"ok":True}
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Integer id) {
        if (modelAdminStore.getModel(id) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在");
        }
        if (!modelAdminStore.deleteModel(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在");
        }
        agentRuntime.reloadModel();
        return AdminTestResponses.ok();
    }

    /**
     * Python test_model：按行配置 ping，初印象用途关 thinking（no_thinking = role == "impression"）；
     * 响应 {**result, "model": row["model"]}。
     */
    @PostMapping("/{id}/test")
    public Map<String, Object> testRow(@PathVariable Integer id) {
        ModelConfig row = modelAdminStore.getModel(id);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模型不存在");
        }
        ModelPingService.PingResult result = modelPingService.ping(
                row.getBaseUrl(), row.getToken(), row.getModel(),

                // Python test_model：_ping(..., row["thinking_budget"], ...) —— 用行自身 budget
                row.getThinkingBudget(), !"impression".equals(row.getRole()));
        return AdminTestResponses.ping(result, row.getModel());
    }

    /**
     * Python test_draft（DraftTestIn）：未保存草稿也可测；token 留空且带 model_id →
     * 回落已存模型的 token（编辑场景只改了其他字段）；role 缺省 "main"；
     * thinking_budget 随草稿传给 _ping（缺省 null → ping 内回落 1024，等效 pydantic
     * 默认 thinking_budget=1024 + {@code int(thinking_budget or 1024)}）。响应不带 "model" 键。
     */
    @PostMapping("/test")
    public Map<String, Object> testDraft(@RequestBody Map<String, Object> payload) {
        String baseUrl = AdminPayloads.str(payload.get("base_url")).strip();
        String model = AdminPayloads.str(payload.get("model")).strip();
        if (baseUrl.isEmpty() || model.isEmpty()) {
            // Python 由 pydantic 422 拒绝缺字段；本项目契约 400
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "base_url、model 必填");
        }
        String role = payload.get("role") == null ? "main" : AdminPayloads.str(payload.get("role"));
        String token = AdminPayloads.str(payload.get("token"));
        Integer modelId;
        Integer thinkingBudget;
        ModelPingService.PingResult result;
        try {
            OptionalInt modelIdOpt = AdminPayloads.intOrNull(payload.get("model_id"), "model_id");
            OptionalInt thinkingBudgetOpt =
                    AdminPayloads.intOrNull(payload.get("thinking_budget"), "thinking_budget");
            modelId = modelIdOpt.isPresent() ? modelIdOpt.getAsInt() : null;
            thinkingBudget = thinkingBudgetOpt.isPresent() ? thinkingBudgetOpt.getAsInt() : null;
            if (token.isEmpty() && modelId != null) {
                // Python: if not token and payload.model_id is not None → 用已存行 token
                ModelConfig row = modelAdminStore.getModel(modelId);
                if (row != null) {
                    token = row.getToken();
                }
            }
            result = modelPingService.ping(baseUrl, token, model, thinkingBudget, !"impression".equals(role));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return AdminTestResponses.ping(result, null);
    }
}
