/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Routing core value objects: 5-dim routing key, agent ref, channel index, identity key, delivery
 * targets.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.routing.keys} module. All value objects are
 * immutable (mirroring Python's {@code @dataclass(frozen=True)}).
 *
 * @since 0.2.5
 */
public final class RoutingKeys {

    private RoutingKeys() {
    }

    public static final String WILDCARD = "*";
    public static final String APP_ID_DEFAULT = "default";

    // ── AgentRef ──────────────────────────────────────────────────

    /**
     * Backend agent identity.
     *
     * @param mode {@code "agent"} | {@code "code"} | {@code "team"}
     * @param id   when mode=agent/code: agent_id; when mode=team: team_name
     */
    public record AgentRef(String mode, String id) {

        public static AgentRef def() {
            return new AgentRef("agent", "default");
        }

        @Override
        public String toString() {
            return "AgentRef(" + mode + ":" + id + ")";
        }
    }

    // ── ChannelKey ────────────────────────────────────────────────

    /**
     * Channel instance id, used as the {@code ChannelManager._channels} index key.
     *
     * @param channelId {@code "feishu"} | {@code "web"} | {@code "wecom"} | ...
     * @param appId     {@code "cli_xxx"} | {@code "default"} | ...
     */
    public record ChannelKey(String channelId, String appId) {

        @Override
        public String toString() {
            return channelId + ":" + appId;
        }
    }

    // ── IdentityKey ───────────────────────────────────────────────

    /**
     * User identity triple, used for {@code SessionSharingRegistry.resolve_member_by_user()}
     * reverse lookup.
     */
    public record IdentityKey(String channelId, String appId, String userId) {
    }

    // ── RoutingKey ────────────────────────────────────────────────

    /**
     * 5-dim routing key: {@code (user_id, channel_id, app_id, agent_ref, session_id)}.
     *
     * <p>Immutable value object. Wildcard {@code "*"} is reserved for supervisor/advanced
     * scenarios; the main path uses exact values.
     */
    public record RoutingKey(
            String userId,
            String channelId,
            String appId,
            AgentRef agentRef,
            String sessionId) {

        public ChannelKey channelKey() {
            return new ChannelKey(channelId, appId);
        }

        public IdentityKey identity() {
            return new IdentityKey(channelId, appId, userId);
        }

        public Map<String, Object> toDict() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", userId);
            m.put("channel_id", channelId);
            m.put("app_id", appId);
            m.put("agent_ref", Map.of("mode", agentRef.mode(), "id", agentRef.id()));
            m.put("session_id", sessionId);
            return m;
        }
    }

    // ── DeliveryTarget ────────────────────────────────────────────

    /**
     * Base physical delivery target. Each channel has its own subclass with channel-specific
     * fields. Channel {@code send()} reads subclass fields via {@code instanceof}.
     */
    public abstract static class DeliveryTarget {

        private final String channelId;

        protected DeliveryTarget(String channelId) {
            this.channelId = channelId;
        }

        public String channelId() {
            return channelId;
        }

        public abstract String containerKind();

        public abstract String getContainerId();
    }

    // ── ws DeliveryTargets ───────────────────────────────────────

    public static final class WebDeliveryTarget extends DeliveryTarget {
        private final String wsId;

        public WebDeliveryTarget(String channelId, String wsId) {
            super(channelId != null ? channelId : "web");
            this.wsId = wsId != null ? wsId : "";
        }

        public WebDeliveryTarget() {
            this("web", "");
        }

        public String wsId() {
            return wsId;
        }

        @Override
        public String containerKind() {
            return "ws";
        }

        @Override
        public String getContainerId() {
            return wsId;
        }
    }

    public static final class TuiDeliveryTarget extends DeliveryTarget {
        private final String wsId;

        public TuiDeliveryTarget(String channelId, String wsId) {
            super(channelId != null ? channelId : "tui");
            this.wsId = wsId != null ? wsId : "";
        }

        public TuiDeliveryTarget() {
            this("tui", "");
        }

        public String wsId() {
            return wsId;
        }

        @Override
        public String containerKind() {
            return "cli";
        }

        @Override
        public String getContainerId() {
            return wsId;
        }
    }

    public static final class AcpDeliveryTarget extends DeliveryTarget {
        private final String requestId;

        public AcpDeliveryTarget(String channelId, String requestId) {
            super(channelId != null ? channelId : "acp");
            this.requestId = requestId != null ? requestId : "";
        }

        public AcpDeliveryTarget() {
            this("acp", "");
        }

        public String requestId() {
            return requestId;
        }

        @Override
        public String containerKind() {
            return "cli";
        }

        @Override
        public String getContainerId() {
            return requestId;
        }
    }

    // ── IM DeliveryTargets ───────────────────────────────────────

    public static final class FeishuDeliveryTarget extends DeliveryTarget {
        private final String chatType;
        private final String chatId;
        private final String receiveId;
        private final String idType;
        private final String physicalUserId;

        public FeishuDeliveryTarget(String channelId, String chatType, String chatId,
                String receiveId, String idType, String physicalUserId) {
            super(channelId != null ? channelId : "feishu");
            this.chatType = chatType != null ? chatType : "group";
            this.chatId = chatId != null ? chatId : "";
            this.receiveId = receiveId != null ? receiveId : "";
            this.idType = idType != null ? idType : "chat_id";
            this.physicalUserId = physicalUserId != null ? physicalUserId : "";
        }

        public FeishuDeliveryTarget() {
            this("feishu", "group", "", "", "chat_id", "");
        }

        public String chatType() { return chatType; }
        public String chatId() { return chatId; }
        public String receiveId() { return receiveId; }
        public String idType() { return idType; }
        public String physicalUserId() { return physicalUserId; }

        @Override
        public String containerKind() { return chatType; }

        @Override
        public String getContainerId() { return !chatId.isEmpty() ? chatId : receiveId; }
    }

    public static final class WechatDeliveryTarget extends DeliveryTarget {
        private final String userId;

        public WechatDeliveryTarget(String channelId, String userId) {
            super(channelId != null ? channelId : "wechat");
            this.userId = userId != null ? userId : "";
        }

        public WechatDeliveryTarget() {
            this("wechat", "");
        }

        public String userId() { return userId; }

        @Override
        public String containerKind() { return "p2p"; }

        @Override
        public String getContainerId() { return userId; }
    }

    // ── make_delivery_target factory ─────────────────────────────

    /**
     * Build the channel-appropriate {@link DeliveryTarget} subclass for the given channel_id.
     *
     * <p>Each channel supplies only its required fields; subclass defaults fill the rest.
     *
     * @param channelId       channel id
     * @param chatId          chat id (channel-specific)
     * @param receiveId       receive id (feishu)
     * @param physicalUserId  physical user id (for @mention injection)
     * @param wsId            websocket session id (web/tui)
     * @param kwargs          extra channel-specific params
     * @return a DeliveryTarget instance
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public static DeliveryTarget makeDeliveryTarget(
            String channelId,
            String chatId,
            String receiveId,
            String physicalUserId,
            String wsId,
            Map<String, Object> kwargs) {
        String ch = channelId != null && !channelId.isEmpty() ? channelId : "web";
        Map<String, Object> kw = kwargs != null ? kwargs : Map.of();

        switch (ch) {
            case "web":
                return new WebDeliveryTarget(ch, wsId);
            case "tui":
                return new TuiDeliveryTarget(ch, wsId);
            case "acp":
                return new AcpDeliveryTarget(ch, (String) kw.getOrDefault("request_id", ""));
            case "feishu", "feishu_enterprise":
                return new FeishuDeliveryTarget(
                        ch,
                        !chatId.isEmpty() ? "group" : "p2p",
                        chatId,
                        !receiveId.isEmpty() ? receiveId : (!chatId.isEmpty() ? chatId : physicalUserId),
                        !chatId.isEmpty() ? "chat_id" : "open_id",
                        physicalUserId);
            case "wechat":
                return new WechatDeliveryTarget(
                        ch,
                        !physicalUserId.isEmpty() ? physicalUserId : receiveId);
            default:
                // Range-out platforms and unknown channels fall back to WebDeliveryTarget.
                return new WebDeliveryTarget(ch, wsId);
        }
    }
}
