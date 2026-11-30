/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.permissions;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;

/**
 * Permissions configuration RPC dispatcher (host-side).
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/common/rails/permissions/permissions_config_rpc.py}.
 *
 * <p>Dispatches a single permissions configuration RPC request (the same
 * semantics as the original WebSocket {@code register_method} handlers).
 */
public final class PermissionsConfigRpc {

    private static final Logger LOG = LoggerFactory.getLogger(PermissionsConfigRpc.class);

    private static final Set<ReqMethod> PERMISSIONS_CFG_METHODS = Collections.unmodifiableSet(
            EnumSet.of(
                    ReqMethod.PERMISSIONS_TOOLS_GET,
                    ReqMethod.PERMISSIONS_TOOLS_SET,
                    ReqMethod.PERMISSIONS_TOOLS_UPDATE,
                    ReqMethod.PERMISSIONS_TOOLS_DELETE,
                    ReqMethod.PERMISSIONS_RULES_GET,
                    ReqMethod.PERMISSIONS_RULES_CREATE,
                    ReqMethod.PERMISSIONS_RULES_UPDATE,
                    ReqMethod.PERMISSIONS_RULES_DELETE,
                    ReqMethod.PERMISSIONS_APPROVAL_OVERRIDES_GET,
                    ReqMethod.PERMISSIONS_APPROVAL_OVERRIDES_DELETE));

    private PermissionsConfigRpc() {
    }

    /** Return the set of permissions configuration request methods. */
    public static Set<ReqMethod> getPermissionsConfigReqMethods() {
        return PERMISSIONS_CFG_METHODS;
    }

    private static AgentResponse err(AgentRequest request, String message, String code) {
        AgentResponse resp = new AgentResponse(request.getRequestId(), request.getChannelId());
        resp.setOk(false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", message);
        payload.put("code", code);
        resp.setPayload(payload);
        resp.setMetadata(request.getMetadata());
        return resp;
    }

    private static AgentResponse ok(AgentRequest request, Map<String, Object> payload) {
        AgentResponse resp = new AgentResponse(request.getRequestId(), request.getChannelId());
        resp.setOk(true);
        resp.setPayload(payload != null ? payload : new LinkedHashMap<>());
        resp.setMetadata(request.getMetadata());
        return resp;
    }

    /** Dispatch a single permissions configuration RPC request. */
    public static AgentResponse dispatchPermissionsConfigRequest(AgentRequest request) {
        ReqMethod m = request.getReqMethod();
        Object paramsObj = request.getParams();
        Map<String, Object> params = paramsObj instanceof Map<?, ?> pm
                ? castStringMap(pm)
                : new LinkedHashMap<>();
        String tag = m != null ? m.value() : "";

        try {
            if (m == ReqMethod.PERMISSIONS_TOOLS_GET) {
                return ok(request, Config.getPermissionsTools());
            }

            if (m == ReqMethod.PERMISSIONS_TOOLS_SET) {
                if (!(request.getParams() instanceof Map<?, ?>)) {
                    return err(request, "params must be object", "BAD_REQUEST");
                }
                Config.replacePermissionsToolsInConfig(params.get("tools"));
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("ok", true);
                return ok(request, payload);
            }

            if (m == ReqMethod.PERMISSIONS_TOOLS_UPDATE) {
                if (!(request.getParams() instanceof Map<?, ?>)) {
                    return err(request, "params must be object", "BAD_REQUEST");
                }
                String tool = strOrEmpty(
                        params.get("tool") != null ? params.get("tool") : params.get("name")).trim();
                if (tool.isEmpty()) {
                    return err(request, "tool is required", "BAD_REQUEST");
                }
                if (!params.containsKey("level")) {
                    return err(request, "level is required", "BAD_REQUEST");
                }
                Map<String, Object> payload = Config.updatePermissionsToolInConfig(tool, params.get("level"));
                return ok(request, payload);
            }

            if (m == ReqMethod.PERMISSIONS_TOOLS_DELETE) {
                if (!(request.getParams() instanceof Map<?, ?>)) {
                    return err(request, "params must be object", "BAD_REQUEST");
                }
                String tool = strOrEmpty(
                        params.get("tool") != null ? params.get("tool") : params.get("name")).trim();
                if (tool.isEmpty()) {
                    return err(request, "tool is required", "BAD_REQUEST");
                }
                boolean okDel = Config.deletePermissionsToolInConfig(tool);
                if (!okDel) {
                    return err(request, "tool not found in permissions.tools", "NOT_FOUND");
                }
                return ok(request, Config.getPermissionsTools());
            }

            if (m == ReqMethod.PERMISSIONS_RULES_GET) {
                return ok(request, Config.getPermissionsRules());
            }

            if (m == ReqMethod.PERMISSIONS_RULES_CREATE) {
                if (!(request.getParams() instanceof Map<?, ?>)) {
                    return err(request, "params must be object", "BAD_REQUEST");
                }
                Object rule = params.get("rule");
                if (!(rule instanceof Map<?, ?>)) {
                    return err(request, "rule must be object", "BAD_REQUEST");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> ruleMap = (Map<String, Object>) castStringMap((Map<?, ?>) rule);
                Map<String, Object> stored = Config.createPermissionsRuleInConfig(ruleMap);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("rule", stored);
                return ok(request, payload);
            }

            if (m == ReqMethod.PERMISSIONS_RULES_UPDATE) {
                if (!(request.getParams() instanceof Map<?, ?>)) {
                    return err(request, "params must be object", "BAD_REQUEST");
                }
                Object rid = params.get("id");
                Object patch = params.get("patch");
                if (!(patch instanceof Map<?, ?>)) {
                    return err(request, "patch must be object", "BAD_REQUEST");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> patchMap = (Map<String, Object>) castStringMap((Map<?, ?>) patch);
                Map<String, Object> merged = Config.updatePermissionsRuleInConfig(strOrEmpty(rid), patchMap);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("rule", merged);
                return ok(request, payload);
            }

            if (m == ReqMethod.PERMISSIONS_RULES_DELETE) {
                if (!(request.getParams() instanceof Map<?, ?>)) {
                    return err(request, "params must be object", "BAD_REQUEST");
                }
                boolean okDel = Config.deletePermissionsRuleInConfig(strOrEmpty(params.get("id")));
                if (!okDel) {
                    return err(request, "rule not found", "NOT_FOUND");
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("ok", true);
                return ok(request, payload);
            }

            if (m == ReqMethod.PERMISSIONS_APPROVAL_OVERRIDES_GET) {
                return ok(request, Config.getPermissionsApprovalOverrides());
            }

            if (m == ReqMethod.PERMISSIONS_APPROVAL_OVERRIDES_DELETE) {
                if (!(request.getParams() instanceof Map<?, ?>)) {
                    return err(request, "params must be object", "BAD_REQUEST");
                }
                boolean okDel = Config.deletePermissionsApprovalOverrideInConfig(strOrEmpty(params.get("id")));
                if (!okDel) {
                    return err(request, "approval_override not found", "NOT_FOUND");
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("ok", true);
                return ok(request, payload);
            }
        } catch (IllegalArgumentException e) {
            return err(request, String.valueOf(e.getMessage()), "BAD_REQUEST");
        } catch (Exception e) {
            LOG.error("[{}] {}", tag, e.getMessage(), e);
            return err(request, String.valueOf(e.getMessage()), "INTERNAL_ERROR");
        }

        return err(request, "unknown permissions req_method", "BAD_REQUEST");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static String strOrEmpty(Object v) {
        return v == null ? "" : String.valueOf(v);
    }
}
