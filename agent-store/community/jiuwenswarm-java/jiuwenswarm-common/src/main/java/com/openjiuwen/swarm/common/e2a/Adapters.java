/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Protocol-boundary converters between external ACP JSON-RPC / A2A SendMessage calls and {@link E2AEnvelope}.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.adapters}. {@code envelopeFromAcpJsonrpc} and
 * {@code envelopeFromA2aSendMessage} stamp {@code provenance}; {@code envelopeToAcpJsonrpcCall},
 * {@code e2aResponseToAcpJsonrpcResponse}, {@code e2aResponseToA2aStreamPayload} project an envelope/response back out
 * (returning {@code null} when not applicable). {@code buildAcpToolResponseMessage} builds an internal
 * {@link Message} for a client-side ACP tool response.
 *
 * @since 0.2.0
 */
public final class Adapters {

    private static final String CONVERTER_ACP = "jiuwenswarm.common.e2a.adapters:envelope_from_acp_jsonrpc";
    private static final String CONVERTER_A2A = "jiuwenswarm.common.e2a.adapters:envelope_from_a2a_send_message";

    private Adapters() {
    }

    /**
     * Build an {@link E2AEnvelope} from an ACP JSON-RPC call; provenance marks source as {@code acp}.
     *
     * @param method JSON-RPC method
     * @param params params (nullable)
     * @param jsonrpcId JSON-RPC id (nullable)
     * @param sessionId session id (nullable)
     * @param channel channel (nullable)
     * @param identityOrigin identity origin (null → USER)
     * @param converter converter string (null → default)
     * @param extraProvenanceDetails extra provenance details (nullable)
     * @return the envelope
     * @since 0.2.0
     */
    public static E2AEnvelope envelopeFromAcpJsonrpc(String method, Map<String, Object> params, Object jsonrpcId,
            String sessionId, String channel, IdentityOrigin identityOrigin, String converter,
            Map<String, Object> extraProvenanceDetails) {
        Map<String, Object> p = params != null ? new LinkedHashMap<>(params) : new LinkedHashMap<>();
        Object sid = sessionId != null ? sessionId : p.get("session_id");

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "jsonrpc_request");
        details.put("jsonrpc_method", method);
        if (jsonrpcId != null) {
            details.put("jsonrpc_id", jsonrpcId);
        }
        if (extraProvenanceDetails != null) {
            details.putAll(extraProvenanceDetails);
        }
        E2AProvenance prov = new E2AProvenance(E2AConstants.E2A_SOURCE_PROTOCOL_ACP);
        prov.setConverter(converter != null ? converter : CONVERTER_ACP);
        prov.setConvertedAt(E2AModels.utcNowIso());
        prov.setDetails(details);

        E2AEnvelope env = new E2AEnvelope();
        env.setProvenance(prov);
        env.setJsonrpcId(jsonrpcId);
        env.setMethod(method);
        env.setParams(p);
        env.setSessionId(sid instanceof String s ? s : null);
        env.setChannel(channel);
        env.setIdentityOrigin(identityOrigin != null ? identityOrigin : IdentityOrigin.USER);
        return env;
    }

    /**
     * Convert an A2A SendMessage semantics into an {@link E2AEnvelope}; provenance marks source as {@code a2a}.
     *
     * @param taskId task id (nullable)
     * @param contextId context id (nullable)
     * @param messageBody message body
     * @param metadata A2A-spec metadata (nullable)
     * @param configuration configuration (nullable)
     * @param channel channel (nullable)
     * @param identityOrigin identity origin (null → USER)
     * @param converter converter string (null → default)
     * @param extraProvenanceDetails extra provenance details (nullable)
     * @return the envelope
     * @since 0.2.0
     */
    public static E2AEnvelope envelopeFromA2aSendMessage(String taskId, String contextId, Map<String, Object> messageBody,
            Map<String, Object> metadata, Map<String, Object> configuration, String channel,
            IdentityOrigin identityOrigin, String converter, Map<String, Object> extraProvenanceDetails) {
        Map<String, Object> meta = metadata != null ? new LinkedHashMap<>(metadata) : new LinkedHashMap<>();
        List<String> accepted = new ArrayList<>();
        if (configuration != null) {
            Object acc = configuration.get("acceptedOutputModes");
            if (acc instanceof List<?> list) {
                for (Object x : list) {
                    accepted.add(String.valueOf(x));
                }
            }
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "a2a_send_message");
        details.put("abstract_operation", "SendMessage");
        if (extraProvenanceDetails != null) {
            details.putAll(extraProvenanceDetails);
        }
        E2AProvenance prov = new E2AProvenance(E2AConstants.E2A_SOURCE_PROTOCOL_A2A);
        prov.setConverter(converter != null ? converter : CONVERTER_A2A);
        prov.setConvertedAt(E2AModels.utcNowIso());
        prov.setDetails(details);

        E2AEnvelope env = new E2AEnvelope();
        env.setProvenance(prov);
        env.setMethod("session/prompt");
        env.setTaskId(taskId);
        env.setContextId(contextId);
        env.setChannel(channel);
        env.setIdentityOrigin(identityOrigin != null ? identityOrigin : IdentityOrigin.USER);
        env.setExpectedOutputModes(accepted);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", messageBody);
        params.put("configuration", configuration != null ? configuration : new LinkedHashMap<>());
        env.setParams(params);
        env.setA2aMetadata(meta);
        return env;
    }

    /**
     * Project an envelope to a JSON-RPC-style single-call description (for logs or downstream ACP endpoints).
     *
     * @param envelope envelope
     * @return the call dict
     * @since 0.2.0
     */
    public static Map<String, Object> envelopeToAcpJsonrpcCall(E2AEnvelope envelope) {
        String method;
        if ("ext".equals(envelope.getMethod()) && envelope.getExtMethod() != null) {
            method = envelope.getExtMethod();
        } else {
            method = envelope.getMethod();
        }
        Map<String, Object> params = "session/prompt".equals(envelope.getMethod())
                ? E2AModels.mergeParamsToAcpPrompt(envelope)
                : new LinkedHashMap<>(envelope.getParams());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jsonrpc", "2.0");
        result.put("id", envelope.getJsonrpcId());
        result.put("method", method);
        result.put("params", params);
        return result;
    }

    /**
     * Project an {@link E2AResponse} to a single JSON-RPC 2.0 response (result or error only).
     *
     * @param response E2A response
     * @return the response dict, or {@code null} when not applicable
     * @since 0.2.0
     */
    public static Map<String, Object> e2aResponseToAcpJsonrpcResponse(E2AResponse response) {
        Object proj = response.getProjections() != null ? response.getProjections().get("acp") : null;
        if (proj instanceof Map<?, ?> pm && "2.0".equals(pm.get("jsonrpc"))) {
            if (pm.containsKey("result") || pm.containsKey("error")) {
                Map<String, Object> out = new LinkedHashMap<>(mapToObjMap(pm));
                out.putIfAbsent("id", response.getJsonrpcId());
                return out;
            }
        }
        Object rpcId = response.getJsonrpcId();
        String kind = response.getResponseKind();
        Map<String, Object> body = response.getBody() != null ? new LinkedHashMap<>(response.getBody())
                : new LinkedHashMap<>();

        if (E2AConstants.E2A_RESPONSE_KIND_ACP_PROMPT_RESULT.equals(kind)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("jsonrpc", "2.0");
            out.put("id", rpcId);
            out.put("result", body);
            return out;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_ACP_JSONRPC_ERROR.equals(kind)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("jsonrpc", "2.0");
            out.put("id", rpcId);
            out.put("error", body);
            return out;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR.equals(kind)) {
            Object codeRaw = body.get("code");
            int code = codeRaw instanceof Integer i ? i : -32603;
            String message = String.valueOf(body.getOrDefault("message", ""));
            Map<String, Object> data = new LinkedHashMap<>();
            Object det = body.get("details");
            if (det != null) {
                data.put("details", det);
            }
            Object ext = body.get("external");
            if (ext != null) {
                data.put("external", ext);
            }
            if (codeRaw != null && !(codeRaw instanceof Integer)) {
                data.put("e2a_code", codeRaw);
            }
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", code);
            err.put("message", message);
            if (!data.isEmpty()) {
                err.put("data", data);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("jsonrpc", "2.0");
            out.put("id", rpcId);
            out.put("error", err);
            return out;
        }
        return null;
    }

    /**
     * Project an {@link E2AResponse} (kind {@code a2a.stream_event}) to an A2A {@code StreamResponse}-shaped JSON.
     *
     * @param response E2A response
     * @return the payload dict, or {@code null} when not applicable
     * @since 0.2.0
     */
    public static Map<String, Object> e2aResponseToA2aStreamPayload(E2AResponse response) {
        if (!E2AConstants.E2A_RESPONSE_KIND_A2A_STREAM_EVENT.equals(response.getResponseKind())) {
            return null;
        }
        Object proj = response.getProjections() != null ? response.getProjections().get("a2a") : null;
        if (proj instanceof Map<?, ?> pm && pm.size() == 1) {
            String key = String.valueOf(pm.keySet().iterator().next());
            if ("task".equals(key) || "message".equals(key) || "statusUpdate".equals(key)
                    || "artifactUpdate".equals(key)) {
                return new LinkedHashMap<>(mapToObjMap(pm));
            }
        }
        Map<String, Object> body = response.getBody() != null ? new LinkedHashMap<>(response.getBody())
                : new LinkedHashMap<>();
        Object branch = body.get("branch");
        Object payload = body.get("payload");
        if (!(branch instanceof String b) || !E2AConstants.E2A_A2A_STREAM_BRANCHES.contains(b)
                || !(payload instanceof Map<?, ?>)) {
            return null;
        }
        String outer = switch (b) {
            case "task" -> "task";
            case "message" -> "message";
            case "status_update" -> "statusUpdate";
            case "artifact_update" -> "artifactUpdate";
            default -> null;
        };
        if (outer == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(outer, payload);
        return result;
    }

    /**
     * Build an internal {@link Message} for an ACP tool response (JSON-RPC response from client).
     *
     * @param jsonrpcId JSON-RPC id
     * @param responseData response data
     * @param sessionId session id (nullable)
     * @param channelId channel id (default {@code "acp"})
     * @return the message
     * @since 0.2.0
     */
    public static Message buildAcpToolResponseMessage(String jsonrpcId, Map<String, Object> responseData,
            String sessionId, String channelId) {
        Message msg = new Message();
        msg.setId("acp_tool_resp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        msg.setType("req");
        msg.setChannelId(channelId != null ? channelId : "acp");
        msg.setSessionId(sessionId);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("jsonrpc_id", jsonrpcId);
        params.put("response", new LinkedHashMap<>(responseData));
        params.put("session_id", sessionId);
        msg.setParams(params);
        msg.setTimestamp(Instant.now().toEpochMilli() / 1000.0);
        msg.setOk(true);
        msg.setReqMethod(ReqMethod.ACP_TOOL_RESPONSE);
        msg.setStream(false);
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Object> acp = new LinkedHashMap<>();
        acp.put("jsonrpc_id", jsonrpcId);
        acp.put("kind", "tool_response");
        metadata.put("acp", acp);
        msg.setMetadata(metadata);
        return msg;
    }

    private static Map<String, Object> mapToObjMap(Map<?, ?> m) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }
}
