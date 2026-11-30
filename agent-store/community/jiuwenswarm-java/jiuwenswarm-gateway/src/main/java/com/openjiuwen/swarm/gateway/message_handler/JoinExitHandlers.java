/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.gateway.message_handler.command_parser.ParsedChannelControl;
import com.openjiuwen.swarm.gateway.message_handler.command_parser.ParsedControlAction;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys.AgentRef;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys.DeliveryTarget;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys.RoutingKey;
import com.openjiuwen.swarm.gateway.routing.SessionSharing;
import com.openjiuwen.swarm.gateway.routing.SessionSharing.LogicalTarget;
import com.openjiuwen.swarm.gateway.routing.SessionSharing.Subscription;
import com.openjiuwen.swarm.gateway.routing.SessionSharing.UnregisterResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Team member /join /exit handling logic.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.message_handler.join_exit_handlers.JoinExitHandlers}.
 *
 * <p>Composed (not inherited) into {@link MessageHandler}: the handler holds a reference to its host
 * {@code MessageHandler} ({@code self._h}) and accesses host capabilities through it.
 *
 * <p>Team seat ownership recognizes {@code feishu} and {@code xiaoyi}. Availability
 * still depends on the corresponding channel implementation.
 *
 * @since 0.2.5
 */
public class JoinExitHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(JoinExitHandlers.class);

    /** Team seat ownership is implemented only for these IM channels. */
    private static final Set<String> TEAM_SEAT_SUPPORTED_CHANNELS = Set.of("feishu", "xiaoyi");

    /**
     * Control actions allowed after a user has /join-ed a team seat.
     *
     * <p>Execution-class commands (changing session/mode/branch/history, injecting query) are rejected
     * by default — the user must /exit first. Read-only and no-side-effect actions are whitelisted.
     */
    private static final Set<ParsedControlAction> ALLOWED_WHEN_JOINED = Set.of(
            ParsedControlAction.EXIT_OK,
            ParsedControlAction.JOIN_OK,
            ParsedControlAction.SKILLS_OK,
            ParsedControlAction.REWIND_CANCEL,
            ParsedControlAction.NONE,
            ParsedControlAction.NEW_SESSION_BAD,
            ParsedControlAction.MODE_BAD,
            ParsedControlAction.SWITCH_BAD,
            ParsedControlAction.REWIND_BAD,
            ParsedControlAction.REVIEW_BAD,
            ParsedControlAction.SECURITY_REVIEW_BAD,
            ParsedControlAction.JOIN_BAD,
            ParsedControlAction.EXIT_BAD);

    private final MessageHandler handler;

    /**
     * @param handler the host MessageHandler
     * @since 0.2.5
     */
    public JoinExitHandlers(MessageHandler handler) {
        this.handler = handler;
    }

    /**
     * Check if a control action is allowed when the user has already /join-ed a team seat.
     *
     * @param action parsed control action
     * @return true if the action is whitelisted
     * @since 0.2.5
     */
    public static boolean isAllowedWhenJoined(ParsedControlAction action) {
        return ALLOWED_WHEN_JOINED.contains(action);
    }

    /**
     * Check if the sender has already /join-ed a team member seat.
     *
     * <p>Reuses {@code resolveMemberByUser} (which excludes GodView subscriptions).
     *
     * @param msg inbound message
     * @return true if the sender holds a member subscription in some session
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public boolean senderHasJoined(Message msg) {
        Map<String, Object> meta = msg.getMetadata() instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        String userId = msg.getUserId() != null ? msg.getUserId()
                : String.valueOf(meta.getOrDefault("im_sender_user_id", ""));
        String chatId = String.valueOf(meta.getOrDefault("im_thread_id", ""));
        String[] result = handler.getSessionSharingRegistry()
                .resolveMemberByUser(msg.getChannelId(), MessageHandler.resolveAppId(msg), userId, chatId);
        return result != null;
    }

    // ── /join ───────────────────────────────────────────────────

    /**
     * Handle the /join command: register to SessionSharingRegistry and send confirmation.
     *
     * @param userInfos user info map
     * @param channelId channel id
     * @param msg       inbound message
     * @param parsed    parsed control action
     * @return a future that completes when join processing is done
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Void> joinSlashHandler(
            Map<String, Object> userInfos, String channelId, Message msg,
            ParsedChannelControl parsed) {
        // Reject unsupported channels before any lookup or registration
        if (msg.getChannelId() == null
                || !TEAM_SEAT_SUPPORTED_CHANNELS.contains(msg.getChannelId().toLowerCase())) {
            return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                    "当前通道暂不支持 /join，仅飞书和小艺支持加入团队。");
        }
        String sid = MessageHandler.extractSessionIdFromRef(parsed.getSessionRef());
        if (sid == null || sid.isEmpty() || parsed.getMemberName() == null) {
            return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                    "⚠️ join 指令格式错误");
        }
        Map<String, Object> meta = msg.getMetadata() instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        String userId = msg.getUserId() != null ? msg.getUserId()
                : String.valueOf(meta.getOrDefault("im_sender_user_id", ""));
        RoutingKey rk = new RoutingKey(
                userId,
                msg.getChannelId(),
                MessageHandler.resolveAppId(msg),
                new AgentRef("team", MessageHandler.extractTeamNameFromRef(parsed.getSessionRef())),
                sid);
        // Xiaoyi requires additional delivery-target fields.
        Map<String, Object> dtExtra = new LinkedHashMap<>();
        if ("xiaoyi".equals(msg.getChannelId())) {
            dtExtra.put("push_id", String.valueOf(meta.getOrDefault("xiaoyi_push_id", "")));
            dtExtra.put("conversation_id", String.valueOf(meta.getOrDefault("xiaoyi_conversation_id", "")));
        }
        String chatId = getChatId(msg);
        String physicalUserId = msg.getUserId() != null ? msg.getUserId()
                : String.valueOf(meta.getOrDefault("im_sender_user_id", ""));
        DeliveryTarget dt = RoutingKeys.makeDeliveryTarget(
                msg.getChannelId(), chatId, "", physicalUserId, "", dtExtra);
        // V2: cross-session container dedup
        String containerId = dt.getContainerId();
        if (containerId != null && !containerId.isEmpty()) {
            List<Map.Entry<String, Map.Entry<String, Subscription>>> existing =
                    handler.getSessionSharingRegistry()
                            .lookupByContainer(rk.channelId(), rk.appId(), containerId);
            for (var entry : existing) {
                String existSid = entry.getKey();
                String existMember = entry.getValue().getKey();
                if (!existSid.equals(sid) || !existMember.equals(parsed.getMemberName())) {
                    return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                            "⚠️ 当前会话已加入 session **" + existSid + "**（席位：**" + existMember
                                    + "**），请先执行 **/exit** 再加入。");
                }
            }
        }
        // Check seat occupancy
        String joiningUserId = msg.getUserId() != null ? msg.getUserId()
                : String.valueOf(meta.getOrDefault("im_sender_user_id", ""));
        List<Subscription> existingSubs = handler.getSessionSharingRegistry()
                .lookupMember(sid, parsed.getMemberName());
        for (Subscription sub : existingSubs) {
            if (!sub.routingKey().userId().equals(joiningUserId)) {
                return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                        "⚠️ 席位 **" + parsed.getMemberName() + "** 已被其他人认领，无法加入。");
            }
            // Same user_id already holds this seat → idempotent, don't re-register
            return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                    "⚠️ 你已是 **" + sid + "** 的 **" + parsed.getMemberName() + "**，无需重复加入。");
        }
        // Fetch team human members to validate
        String joinTeamName = MessageHandler.extractTeamNameFromRef(parsed.getSessionRef());
        return fetchTeamHumanMembers(msg.getChannelId(), sid, joinTeamName)
                .thenCompose(humanMemberNames -> {
                    if (humanMemberNames == null) {
                        return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                                "⚠️ " + joinErrTeamNotExist(joinTeamName));
                    }
                    if (!humanMemberNames.contains(parsed.getMemberName())) {
                        return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                                "⚠️ 成员 **" + parsed.getMemberName() + "** 不存在。可用席位："
                                        + String.join(", ", humanMemberNames));
                    }
                    // Register
                    return handler.getSessionSharingRegistry()
                            .register(sid, parsed.getMemberName(), rk, dt)
                            .thenCompose(sub -> {
                                double anchorTs = System.currentTimeMillis() / 1000.0;
                                LOG.info("[MessageHandler] /join registered via _handle_channel_control: "
                                        + "session={} member={} channel={}", sid, parsed.getMemberName(),
                                        msg.getChannelId());
                                return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                                        "已加入 session " + sid + "，席位：" + parsed.getMemberName()
                                                + "。后续消息将以 " + parsed.getMemberName()
                                                + " 身份参与团队对话。可通过 @team-leader 询问成员信息和任务状态。");
                            })
                            .thenCompose(v -> notifyGodviewMemberJoin(
                                    sid, parsed.getMemberName(), msg.getChannelId(),
                                    msg.getUserId() != null ? msg.getUserId()
                                            : String.valueOf(meta.getOrDefault("im_sender_user_id", "")),
                                    String.valueOf(meta.getOrDefault("im_sender_name",
                                            meta.getOrDefault("sender_name", ""))),
                                    rk.agentRef()))
                            .thenAccept(v -> {
                                // Push join history asynchronously (fire-and-forget)
                                double anchorTs = System.currentTimeMillis() / 1000.0;
                                pushJoinHistory(userInfos, msg, sid, parsed.getMemberName(), anchorTs);
                            });
                })
                .exceptionally(ex -> {
                    LOG.error("[MessageHandler] /join register failed: {}", ex.getMessage(), ex);
                    handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                            "⚠️ **加入失败**：" + ex.getMessage());
                    return null;
                });
    }

    // ── GodView member action notifications ─────────────────────

    private CompletableFuture<Void> notifyGodviewMemberAction(
            String sessionId, String memberName, String sourceChannel, String action,
            String userId, String displayName, AgentRef agentRef) {
        String emoji, verb, idPrefix;
        if ("joined".equals(action)) {
            emoji = "👤";
            verb = "加入了";
            idPrefix = "join";
        } else {
            emoji = "👋";
            verb = "离开了";
            idPrefix = "exit";
        }
        String content = emoji + " " + memberName + verb + "团队（来自 " + sourceChannel + "）";
        String msgId = idPrefix + "_godview_" + sessionId + "_" + memberName + "_"
                + Long.toHexString(System.currentTimeMillis());
        Message notice = new Message(msgId, "event", "web", sessionId, Map.of(),
                System.currentTimeMillis() / 1000.0, true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", content);
        payload.put("is_complete", true);
        payload.put("member_name", memberName);
        payload.put("source_channel", sourceChannel);
        payload.put("user_id", userId);
        payload.put("display_name", !displayName.isEmpty() ? displayName : memberName);
        payload.put("member_action", action);
        notice.setPayload(payload);
        notice.setEventType(EventType.CHAT_FINAL);
        notice.setAgentRef(agentRef);
        // V2: fan_out to GodView subscribers
        Map<String, Object> noticeMeta = new LinkedHashMap<>();
        noticeMeta.put("fan_out_targets", List.of(new LogicalTarget("godview")));
        notice.setMetadata(noticeMeta);
        return handler.publishRobotMessages(notice)
                .thenRun(() -> LOG.info("[MessageHandler] godview {} notice: session={} member={} source={} "
                        + "user={} display={}", action, sessionId, memberName, sourceChannel, userId, displayName));
    }

    /**
     * Notify all GodView subscribers that a member joined.
     */
    public CompletableFuture<Void> notifyGodviewMemberJoin(
            String sessionId, String memberName, String sourceChannel,
            String userId, String displayName, AgentRef agentRef) {
        return notifyGodviewMemberAction(sessionId, memberName, sourceChannel, "joined",
                userId, displayName, agentRef);
    }

    /**
     * Notify all GodView subscribers that a member left.
     */
    public CompletableFuture<Void> notifyGodviewMemberExit(
            String sessionId, String memberName, String sourceChannel,
            String userId, String displayName, AgentRef agentRef) {
        return notifyGodviewMemberAction(sessionId, memberName, sourceChannel, "left",
                userId, displayName, agentRef);
    }

    // ── Push join history ────────────────────────────────────────

    /**
     * Push the team history messages (from before the member joined) to the newly-joined member.
     *
     * <p>Queries AgentServer via team.history.get, only returns records with timestamp < anchor_ts.
     *
     * @param userInfos  user info map
     * @param msg        inbound message
     * @param sessionId  session id
     * @param memberName member name
     * @param anchorTs   join anchor timestamp (epoch seconds)
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public void pushJoinHistory(
            Map<String, Object> userInfos, Message msg,
            String sessionId, String memberName, double anchorTs) {
        String channelId = msg.getChannelId();
        String replySessionId = msg.getSessionId();
        try {
            // Build E2A envelope for team.history.get
            String requestId = "join-history-" + Long.toHexString(System.currentTimeMillis())
                    + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("session_id", sessionId);
            params.put("member_name", memberName);
            // Send to AgentServer
            E2AEnvelope env = buildE2aEnvelope(requestId, channelId, sessionId, "team.history.get", params);
            if (env == null) {
                LOG.warn("[MessageHandler] _push_join_history: failed to build envelope session={} member={}",
                        sessionId, memberName);
                return;
            }
            handler.getAgentClient().sendRequest(env)
                    .orTimeout(30, TimeUnit.SECONDS)
                    .thenAccept(resp -> {
                        if (resp == null) {
                            LOG.warn("[MessageHandler] _push_join_history: null response session={} member={}",
                                    sessionId, memberName);
                            return;
                        }
                        if (!resp.isOk()) {
                            LOG.warn("[MessageHandler] _push_join_history: agent_server error session={} member={}",
                                    sessionId, memberName);
                            return;
                        }
                        Map<String, Object> payload = resp.getPayload() instanceof Map<?, ?> p
                                ? (Map<String, Object>) p : Map.of();
                        Object recordsObj = payload.get("records");
                        if (!(recordsObj instanceof List<?> records) || records.isEmpty()) {
                            LOG.info("[MessageHandler] _push_join_history: no history session={} member={}",
                                    sessionId, memberName);
                            return;
                        }
                        // Filter by anchor_ts
                        if (anchorTs > 0) {
                            List<Map<String, Object>> beforeAnchor = new ArrayList<>();
                            for (Object r : records) {
                                if (!(r instanceof Map<?, ?> rec)) {
                                    continue;
                                }
                                Object completed = rec.get("completed_at");
                                Object tsObj = rec.get("timestamp");
                                double recordTs;
                                try {
                                    recordTs = completed != null
                                            ? Double.parseDouble(String.valueOf(completed))
                                            : (tsObj != null ? Double.parseDouble(String.valueOf(tsObj)) : 0);
                                } catch (NumberFormatException e) {
                                    continue;
                                }
                                if (recordTs < anchorTs) {
                                    beforeAnchor.add((Map<String, Object>) rec);
                                }
                            }
                            records = beforeAnchor;
                            if (records.isEmpty()) {
                                LOG.info("[MessageHandler] _push_join_history: all filtered by anchor_ts={} "
                                        + "session={} member={}", anchorTs, sessionId, memberName);
                                return;
                            }
                        }
                        List<String> lines = formatJoinHistoryLines(
                                (List<Map<String, Object>>) (List<?>) records, memberName);
                        if (!lines.isEmpty()) {
                            handler.sendChannelNoticePublic(userInfos, channelId, replySessionId,
                                    String.join("\n", lines));
                        }
                        LOG.info("[MessageHandler] _push_join_history: pushed {} records session={} member={}",
                                records.size(), sessionId, memberName);
                    })
                    .exceptionally(ex -> {
                        LOG.warn("[MessageHandler] _push_join_history failed: session={} member={} error={}",
                                sessionId, memberName, ex.getMessage());
                        return null;
                    });
        } catch (Exception ex) {
            LOG.warn("[MessageHandler] _push_join_history failed: session={} member={} error={}",
                    sessionId, memberName, ex.getMessage());
        }
    }

    /**
     * Query AgentServer for team human_agent member names.
     *
     * @param channelId  channel id
     * @param sessionId  session id
     * @param teamName   team name
     * @return list of member names, or null if not found / error
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<List<String>> fetchTeamHumanMembers(
            String channelId, String sessionId, String teamName) {
        try {
            String requestId = "join-members-" + Long.toHexString(System.currentTimeMillis())
                    + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("session_id", sessionId);
            params.put("team_name", teamName);
            E2AEnvelope env = buildE2aEnvelope(requestId, channelId, sessionId, "team.members.get", params);
            if (env == null) {
                return CompletableFuture.completedFuture(null);
            }
            return handler.getAgentClient().sendRequest(env)
                    .orTimeout(30, TimeUnit.SECONDS)
                    .thenApply(resp -> {
                        if (resp == null || !resp.isOk()) {
                            LOG.warn("[MessageHandler] fetch_team_human_members: not-ok session={} team={}",
                                    sessionId, teamName);
                            return null;
                        }
                        Map<String, Object> payload = resp.getPayload() instanceof Map<?, ?> p
                                ? (Map<String, Object>) p : Map.of();
                        Object membersObj = payload.get("members");
                        if (!(membersObj instanceof List<?> members)) {
                            return null;
                        }
                        List<String> names = new ArrayList<>();
                        for (Object m : members) {
                            if (m instanceof Map<?, ?> mm
                                    && "human_agent".equals(mm.get("role"))
                                    && mm.get("member_id") != null) {
                                names.add(String.valueOf(mm.get("member_id")));
                            }
                        }
                        return names.isEmpty() ? null : names;
                    })
                    .exceptionally(ex -> {
                        LOG.warn("[MessageHandler] fetch_team_human_members rpc failed: session={} error={}",
                                sessionId, ex.getMessage());
                        return null;
                    });
        } catch (Exception ex) {
            LOG.warn("[MessageHandler] fetch_team_human_members rpc failed: session={} error={}",
                    sessionId, ex.getMessage());
            return CompletableFuture.completedFuture(null);
        }
    }

    // ── Format join history lines ────────────────────────────────

    /**
     * Format history records into text lines for IM push.
     *
     * <p>Each line prefixed with ⏪ to mark as historical; only keeps conversational content
     * (p2p, @all broadcast, teammate output). No timestamps to avoid timezone confusion.
     *
     * @param records    history records
     * @param memberName member name
     * @return formatted text lines
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public static List<String> formatJoinHistoryLines(List<Map<String, Object>> records, String memberName) {
        String hist = "⏪ ";
        List<String> body = new ArrayList<>();

        for (Map<String, Object> item : records) {
            if (item == null) {
                continue;
            }
            String et = String.valueOf(item.getOrDefault("event_type", ""));

            if ("team.message".equals(et)) {
                Object innerRaw = item.get("event");
                if (!(innerRaw instanceof Map<?, ?>)) {
                    continue;
                }
                Map<String, Object> inner = (Map<String, Object>) innerRaw;
                String msgType = String.valueOf(inner.getOrDefault("type", ""));
                String fromMember = String.valueOf(inner.getOrDefault("from_member", "")).strip();
                String toMember = String.valueOf(inner.getOrDefault("to_member", "")).strip();
                String content = String.valueOf(inner.getOrDefault("content", "")).strip();
                String prefix;
                if ("team.message.broadcast".equals(msgType)) {
                    String who = !fromMember.isEmpty() ? "@" + fromMember : "";
                    prefix = !who.isEmpty() ? hist + "📢 " + who + " @all" : hist + "📢 @all";
                } else {
                    String who = !fromMember.isEmpty() ? "@" + fromMember : "";
                    String target = !toMember.isEmpty() ? "@" + toMember : "@你";
                    prefix = hist + "💬 " + who + " → " + target;
                }
                if (!content.isEmpty()) {
                    body.add(prefix + "：" + content);
                }
            } else if ("chat.final".equals(et)) {
                String content = String.valueOf(item.getOrDefault("content", "")).strip();
                String displayMember = String.valueOf(item.getOrDefault("member_name", "")).strip();
                String who = !displayMember.isEmpty() ? "@" + displayMember : "";
                String label = !who.isEmpty() ? hist + "🤖 " + who : hist + "🤖";
                if (!content.isEmpty()) {
                    body.add(label + "：" + content);
                }
            } else if ("chat.tool_call".equals(et) || "chat.tool_result".equals(et)) {
                Object toolCallRaw = item.get("tool_call");
                String toolName;
                if (toolCallRaw instanceof Map<?, ?> tc) {
                    toolName = String.valueOf(((Map<String, Object>) tc).getOrDefault("name", "")).strip();
                } else {
                    toolName = String.valueOf(item.getOrDefault("tool_name", "")).strip();
                }
                String displayMember = String.valueOf(item.getOrDefault("member_name", "")).strip();
                String who = !displayMember.isEmpty() ? "@" + displayMember : "";
                String label = !who.isEmpty() ? hist + "🛠️ " + who : hist + "🛠️";
                if (!toolName.isEmpty()) {
                    body.add(label + " 工具调用：" + toolName);
                }
            }
        }
        if (body.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        result.add(hist + "📋 **加入前的团队历史消息**（" + body.size() + " 条）");
        result.addAll(body);
        return result;
    }

    // ── /exit ────────────────────────────────────────────────────

    /**
     * Handle the /exit command: unregister from SessionSharingRegistry and send confirmation.
     *
     * @param userInfos user info map
     * @param channelId channel id
     * @param msg       inbound message
     * @param parsed    parsed control action
     * @return a future that completes when exit processing is done
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Void> exitSlashHandler(
            Map<String, Object> userInfos, String channelId, Message msg,
            ParsedChannelControl parsed) {
        if (msg.getChannelId() == null
                || !TEAM_SEAT_SUPPORTED_CHANNELS.contains(msg.getChannelId().toLowerCase())) {
            return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                    "当前通道暂不支持 /exit，仅飞书和小艺支持退出团队。");
        }
        String sid = MessageHandler.extractSessionIdFromRef(parsed.getSessionRef());
        if (sid == null || sid.isEmpty()) {
            // No session_ref: use msg.session_id as fallback
            sid = msg.getSessionId();
        }
        if (sid == null || sid.isEmpty()) {
            return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                    "exit 指令格式错误：缺少 session_id，且当前未加入任何 team session。");
        }
        final String finalSid = sid;
        // Extract member_name from metadata
        Map<String, Object> meta = msg.getMetadata() instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        String memberName = String.valueOf(meta.getOrDefault("member_name", "")).strip();
        // Validate with session_ref if provided
        if (parsed.getSessionRef() != null) {
            String exitTeamName = MessageHandler.extractTeamNameFromRef(parsed.getSessionRef());
            String userId = msg.getUserId() != null ? msg.getUserId()
                    : String.valueOf(meta.getOrDefault("im_sender_user_id", ""));
            List<Subscription> held = handler.getSessionSharingRegistry().lookupByIdentity(
                    msg.getChannelId(), MessageHandler.resolveAppId(msg), userId,
                    sid, memberName.isEmpty() ? null : memberName);
            if (held.isEmpty()) {
                return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                        "⚠️ 你未加入 session **" + sid + "**（席位：**"
                                + (memberName.isEmpty() ? "未知" : memberName)
                                + "**），无法退出。请核对 /exit 指令中的 session_ref 与 member。");
            }
            // Verify team_name matches
            Set<String> realTeamNames = held.stream()
                    .filter(s -> s.routingKey().agentRef() != null
                            && "team".equals(s.routingKey().agentRef().mode()))
                    .map(s -> s.routingKey().agentRef().id())
                    .collect(Collectors.toSet());
            if (!realTeamNames.contains(exitTeamName)) {
                return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                        "⚠️ team_name **" + exitTeamName + "** 与 session **" + sid
                                + "** 不匹配，无法退出。请核对 /exit 指令中的 session_ref。");
            }
        }
        // Unregister
        String userId = msg.getUserId() != null ? msg.getUserId()
                : String.valueOf(meta.getOrDefault("im_sender_user_id", ""));
        return handler.getSessionSharingRegistry()
                .unregisterAllForIdentity(msg.getChannelId(), MessageHandler.resolveAppId(msg),
                        userId, sid, memberName.isEmpty() ? null : memberName)
                .thenCompose(results -> {
                    if (!results.isEmpty()) {
                        String memberNames = results.stream()
                                .map(UnregisterResult::memberName)
                                .collect(Collectors.joining(", "));
                        return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                                "已退出 session " + finalSid + "，释放席位：" + memberNames + "。")
                                .thenCompose(v -> {
                                    // Notify GodView for each exited member
                                    List<CompletableFuture<Void>> notifyFutures = new ArrayList<>();
                                    for (UnregisterResult r : results) {
                                        notifyFutures.add(notifyGodviewMemberExit(
                                                r.sessionId(), r.memberName(), msg.getChannelId(),
                                                msg.getUserId() != null ? msg.getUserId()
                                                        : String.valueOf(meta.getOrDefault("im_sender_user_id", "")),
                                                String.valueOf(meta.getOrDefault("im_sender_name",
                                                        meta.getOrDefault("sender_name", ""))),
                                                new AgentRef("team",
                                                        MessageHandler.extractTeamNameFromRef(parsed.getSessionRef()))));
                                    }
                                    return CompletableFuture.allOf(
                                            notifyFutures.toArray(new CompletableFuture[0]));
                                });
                    } else {
                        // No subscription found
                        String displaySid = handler.getChannelStateSessionId(msg);
                        if (displaySid == null || displaySid.isEmpty()) {
                            displaySid = finalSid;
                        }
                        return handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                                "你未加入 session " + displaySid + "，无需退出。");
                    }
                })
                .thenRun(() -> LOG.info("[MessageHandler] /exit unregistered via _handle_channel_control: "
                        + "session={} channel={}", finalSid, msg.getChannelId()))
                .exceptionally(ex -> {
                    LOG.error("[MessageHandler] /exit unregister failed: {}", ex.getMessage(), ex);
                    handler.sendChannelNoticePublic(userInfos, channelId, msg.getSessionId(),
                            "退出失败：" + ex.getMessage());
                    return null;
                });
    }

    // ── Helpers ───────────────────────────────────────────────────

    private static String joinErrTeamNotExist(String teamName) {
        return "team **" + (teamName != null && !teamName.isEmpty() ? teamName : "未知")
                + "** 不存在。请核对 /join 指令中的 session_ref。";
    }

    @SuppressWarnings("unchecked")
    private static String getChatId(Message msg) {
        try {
            java.lang.reflect.Method m = msg.getClass().getMethod("getChatId");
            Object result = m.invoke(msg);
            return result != null ? String.valueOf(result) : "";
        } catch (Exception e) {
            // Try metadata
            Map<String, Object> meta = msg.getMetadata() instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.of();
            Object chatId = meta.get("im_thread_id");
            return chatId != null ? String.valueOf(chatId) : "";
        }
    }

    /**
     * Build an E2A envelope for a team RPC using the common module's {@code GatewayNormalize.e2aFromAgentFields}.
     */
    private static E2AEnvelope buildE2aEnvelope(String requestId, String channelId, String sessionId,
            String reqMethod, Map<String, Object> params) {
        return com.openjiuwen.swarm.common.e2a.GatewayNormalize.e2aFromAgentFields(
                requestId, channelId, sessionId, reqMethod, params, false,
                System.currentTimeMillis() / 1000.0, null);
    }
}
