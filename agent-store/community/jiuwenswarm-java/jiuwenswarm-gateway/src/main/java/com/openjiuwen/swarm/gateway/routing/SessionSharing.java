/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import com.openjiuwen.swarm.gateway.channel_manager.ChannelManager;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.common.schema.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared session subscription table + dispatch intent + response dispatch entry.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.routing.session_sharing} module.
 *
 * <p>The registry maps {@code session_id → member_name → [Subscription, ...]}. Two subscription
 * roles: {@code GodView} (receives all messages) and {@code member} (receives only @mention
 * messages). Pure in-memory; {@link #register}/{@link #unregister} are guarded by a
 * {@link ReentrantLock}.
 *
 * @since 0.2.5
 */
public final class SessionSharing {

    private SessionSharing() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(SessionSharing.class);

    // ── SubRole ──────────────────────────────────────────────────

    public static final class SubRole {
        public static final String GODVIEW = "GodView";
        public static final String MEMBER = "member";

        private SubRole() {
        }
    }

    // ── Subscription ─────────────────────────────────────────────

    /**
     * A single delivery subscription. One member_name can have multiple Subscriptions
     * (multi-window / multi-device). Each is registered/unregistered independently by sub_id.
     *
     * @param subId      subscription id
     * @param memberName {@code "GodView"} for godview, or a HumanAgent seat name
     * @param routingKey 5-dim routing key
     * @param delivery   physical delivery target
     * @param joinedAt   join timestamp (epoch seconds)
     */
    public record Subscription(
            String subId,
            String memberName,
            RoutingKeys.RoutingKey routingKey,
            RoutingKeys.DeliveryTarget delivery,
            double joinedAt) {

        public RoutingKeys.IdentityKey identity() {
            return routingKey.identity();
        }

        public boolean isGodview() {
            return SubRole.GODVIEW.equals(memberName);
        }
    }

    // ── LogicalTarget ────────────────────────────────────────────

    /**
     * Wire-protocol logical delivery target (V1 concept, V2 simplified fields).
     *
     * <p>AgentServer produces this from OpenJiuwen interaction payload; it contains no physical
     * addressing (no RoutingKey, no physical user_id).
     */
    public static final class LogicalTarget {
        public String intent;            // "godview" | "mention" | "private"
        public boolean mentionAll;       // true = @all, ignore memberNames
        public List<String> memberNames; // named seats (when !mentionAll)
        public String speaker;           // speaker member_name (nullable)

        public LogicalTarget(String intent) {
            this.intent = intent;
            this.mentionAll = false;
            this.memberNames = new ArrayList<>();
            this.speaker = null;
        }
    }

    // ── RoutingTarget ────────────────────────────────────────────

    /**
     * Physical delivery target — aggregated result, self-contained.
     *
     * <p>A {@link LogicalTarget} is resolved through the registry, grouped/deduplicated by
     * container, then assembled into this structure. One RoutingTarget corresponds to one
     * physical container.
     */
    public static final class RoutingTarget {
        public String intent;
        public List<String> memberNames;
        public String speaker;
        public boolean mentionAll;
        public List<RoutingKeys.RoutingKey> routingKeys;
        public List<String> mentionMemberIds;  // physical @ user ids (feishu open_id / wecom userid)
        public RoutingKeys.DeliveryTarget delivery;

        public RoutingTarget() {
            this.memberNames = new ArrayList<>();
            this.routingKeys = new ArrayList<>();
            this.mentionMemberIds = new ArrayList<>();
        }

        public static RoutingTarget fromLogical(LogicalTarget target) {
            RoutingTarget rt = new RoutingTarget();
            rt.intent = target.intent;
            rt.memberNames = new ArrayList<>(target.memberNames);
            rt.speaker = target.speaker;
            rt.mentionAll = target.mentionAll;
            return rt;
        }
    }

    // ── UnregisterResult ────────────────────────────────────────

    public record UnregisterResult(String sessionId, String memberName, boolean slotFreed) {
    }

    // ── SessionSharingRegistry ──────────────────────────────────

    /**
     * Shared session subscription table.
     *
     * <p>Internal structure: {@code {session_id: {member_name: [Subscription, ...]}}}.
     * - Same session + same member_name can have multiple Subscriptions.
     * - Register/unregister by sub_id (precise unit).
     * - In-memory only; gateway restart requires re-{@code /join}.
     */
    public static final class SessionSharingRegistry {

        private final Map<String, Map<String, List<Subscription>>> subs = new ConcurrentHashMap<>();
        private final ReentrantLock lock = new ReentrantLock();

        public SessionSharingRegistry() {
        }

        /**
         * Register a subscription.
         */
        public CompletableFuture<Subscription> register(
                String sessionId, String memberName,
                RoutingKeys.RoutingKey routingKey, RoutingKeys.DeliveryTarget delivery) {
            Subscription sub = new Subscription(
                    UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    memberName, routingKey, delivery,
                    System.currentTimeMillis() / 1000.0);
            lock.lock();
            try {
                subs.computeIfAbsent(sessionId, k -> new ConcurrentHashMap<>())
                        .computeIfAbsent(memberName, k -> new ArrayList<>())
                        .add(sub);
            } finally {
                lock.unlock();
            }
            LOG.info("[Registry] register: session={} member={} sub_id={}", sessionId, memberName, sub.subId());
            return CompletableFuture.completedFuture(sub);
        }

        /**
         * Remove one subscription by sub_id (precise).
         */
        public CompletableFuture<UnregisterResult> unregister(String subId) {
            lock.lock();
            try {
                for (var entry : subs.entrySet()) {
                    String sid = entry.getKey();
                    var members = entry.getValue();
                    for (var mEntry : new ArrayList<>(members.entrySet())) {
                        String mname = mEntry.getKey();
                        List<Subscription> subList = mEntry.getValue();
                        for (int i = 0; i < subList.size(); i++) {
                            if (subList.get(i).subId().equals(subId)) {
                                subList.remove(i);
                                boolean slotFreed = subList.isEmpty();
                                if (slotFreed) {
                                    members.remove(mname);
                                }
                                if (members.isEmpty()) {
                                    subs.remove(sid);
                                }
                                LOG.info("[Registry] unregister: session={} member={} sub_id={} slot_freed={}",
                                        sid, mname, subId, slotFreed);
                                return CompletableFuture.completedFuture(
                                        new UnregisterResult(sid, mname, slotFreed));
                            }
                        }
                    }
                }
            } finally {
                lock.unlock();
            }
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Remove subscriptions whose physical WebSocket has disconnected.
         *
         * @param wsId      websocket session id
         * @param channelId channel filter (nullable = all channels)
         * @return number of removed subscriptions
         */
        public CompletableFuture<Integer> unregisterByWsId(String wsId, String channelId) {
            String targetWsId = wsId != null ? wsId.strip() : "";
            if (targetWsId.isEmpty()) {
                return CompletableFuture.completedFuture(0);
            }
            int removedCount = 0;
            lock.lock();
            try {
                for (var entry : subs.entrySet()) {
                    var members = entry.getValue();
                    for (var mEntry : new ArrayList<>(members.entrySet())) {
                        String memberName = mEntry.getKey();
                        List<Subscription> subList = mEntry.getValue();
                        List<Subscription> kept = new ArrayList<>();
                        for (Subscription sub : subList) {
                            String subWsId = getWsId(sub.delivery());
                            boolean matchesWs = targetWsId.equals(subWsId);
                            boolean matchesChannel = channelId == null
                                    || sub.routingKey().channelId().equals(channelId);
                            if (matchesWs && matchesChannel) {
                                removedCount++;
                            } else {
                                kept.add(sub);
                            }
                        }
                        if (!kept.isEmpty()) {
                            members.put(memberName, kept);
                        } else {
                            members.remove(memberName);
                        }
                    }
                    if (members.isEmpty()) {
                        subs.remove(entry.getKey());
                    }
                }
            } finally {
                lock.unlock();
            }
            if (removedCount > 0) {
                LOG.info("[Registry] unregistered disconnected websocket: channel_id={} ws_id={} subscriptions={}",
                        channelId != null ? channelId : "*", targetWsId, removedCount);
            }
            return CompletableFuture.completedFuture(removedCount);
        }

        /**
         * Remove all subscriptions for an identity (used by /exit).
         *
         * @param sessionId optional session filter (nullable = all sessions)
         * @param memberName optional member filter (nullable = all members for this identity)
         * @return list of unregister results
         */
        public CompletableFuture<List<UnregisterResult>> unregisterAllForIdentity(
                String channelId, String appId, String userId,
                String sessionId, String memberName) {
            List<UnregisterResult> results = new ArrayList<>();
            lock.lock();
            try {
                Map<String, Map<String, List<Subscription>>> sessions;
                if (sessionId != null && !sessionId.isEmpty()) {
                    sessions = Map.of(sessionId, subs.getOrDefault(sessionId, new ConcurrentHashMap<>()));
                } else {
                    sessions = subs;
                }
                for (var entry : sessions.entrySet()) {
                    String sid = entry.getKey();
                    var members = entry.getValue();
                    if (members == null) continue;
                    for (var mEntry : new ArrayList<>(members.entrySet())) {
                        String mname = mEntry.getKey();
                        if (memberName != null && !memberName.isEmpty() && !mname.equals(memberName)) {
                            continue;
                        }
                        List<Subscription> subList = mEntry.getValue();
                        List<Subscription> removed = new ArrayList<>();
                        for (Subscription s : new ArrayList<>(subList)) {
                            if (!s.routingKey().channelId().equals(channelId)) continue;
                            if (!s.routingKey().appId().equals(appId)) continue;
                            if (!s.routingKey().userId().equals(userId)) continue;
                            removed.add(s);
                        }
                        for (Subscription s : removed) {
                            subList.remove(s);
                            boolean slotFreed = subList.isEmpty();
                            if (slotFreed) {
                                members.remove(mname);
                            }
                            results.add(new UnregisterResult(sid, mname, slotFreed));
                        }
                        if (members.isEmpty()) {
                            subs.remove(sid);
                        }
                    }
                }
            } finally {
                lock.unlock();
            }
            for (UnregisterResult r : results) {
                LOG.info("[Registry] unregister_all_for_identity: session={} member={} slot_freed={}",
                        r.sessionId(), r.memberName(), r.slotFreed());
            }
            return CompletableFuture.completedFuture(results);
        }

        // ── Lookups (read-only, no lock needed for ConcurrentHashMap reads) ──

        /**
         * Get all subscriptions for a member in a session.
         */
        public List<Subscription> lookupMember(String sessionId, String memberName) {
            var members = subs.get(sessionId);
            if (members == null) {
                return List.of();
            }
            var subList = members.get(memberName);
            return subList != null ? List.copyOf(subList) : List.of();
        }

        /**
         * Get all subscriptions in a session.
         */
        public List<Subscription> lookupAll(String sessionId) {
            var members = subs.get(sessionId);
            if (members == null) {
                return List.of();
            }
            List<Subscription> result = new ArrayList<>();
            for (var subList : members.values()) {
                result.addAll(subList);
            }
            return result;
        }

        /**
         * Read-only lookup of subscriptions held by an identity in a session (for /exit validation).
         * Skips GodView subscriptions.
         */
        public List<Subscription> lookupByIdentity(
                String channelId, String appId, String userId,
                String sessionId, String memberName) {
            List<Subscription> results = new ArrayList<>();
            var members = subs.get(sessionId);
            if (members == null) {
                return results;
            }
            for (var entry : members.entrySet()) {
                String mname = entry.getKey();
                if (memberName != null && !memberName.isEmpty() && !mname.equals(memberName)) {
                    continue;
                }
                for (Subscription s : entry.getValue()) {
                    if (s.isGodview()) continue;
                    var rk = s.routingKey();
                    if (!rk.channelId().equals(channelId)) continue;
                    if (!rk.appId().equals(appId)) continue;
                    if (!rk.userId().equals(userId)) continue;
                    results.add(s);
                }
            }
            return results;
        }

        /**
         * Find all subscriptions by physical container (across sessions).
         * Excludes GodView subscriptions. Returns {@code [(sessionId, memberName, subscription), ...]}.
         */
        public List<Map.Entry<String, Map.Entry<String, Subscription>>> lookupByContainer(
                String channelId, String appId, String containerId) {
            if (containerId == null || containerId.isEmpty()) {
                return List.of();
            }
            List<Map.Entry<String, Map.Entry<String, Subscription>>> results = new ArrayList<>();
            for (var entry : subs.entrySet()) {
                String sid = entry.getKey();
                for (var mEntry : entry.getValue().entrySet()) {
                    String mname = mEntry.getKey();
                    for (Subscription s : mEntry.getValue()) {
                        if (s.isGodview()) continue;
                        if (!s.routingKey().channelId().equals(channelId)) continue;
                        if (!s.routingKey().appId().equals(appId)) continue;
                        if (containerId.equals(s.delivery().getContainerId())) {
                            results.add(Map.entry(sid, Map.entry(mname, s)));
                        }
                    }
                }
            }
            return results;
        }

        /**
         * Reverse-lookup {@code (session_id, member_name)} by physical user info.
         * Skips GodView subscriptions.
         *
         * @param chatId optional chat_id for precise matching
         * @return {@code [session_id, member_name]} or {@code null}
         */
        public String[] resolveMemberByUser(
                String channelId, String appId, String userId, String chatId) {
            // First pass: exact chat_id match
            if (chatId != null && !chatId.isEmpty()) {
                for (var entry : subs.entrySet()) {
                    for (var mEntry : entry.getValue().entrySet()) {
                        for (Subscription s : mEntry.getValue()) {
                            if (s.isGodview()) continue;
                            var rk = s.routingKey();
                            if (rk.channelId().equals(channelId)
                                    && rk.appId().equals(appId)
                                    && rk.userId().equals(userId)) {
                                if (chatId.equals(s.delivery().getContainerId())) {
                                    return new String[]{entry.getKey(), s.memberName()};
                                }
                            }
                        }
                    }
                }
            }
            // Second pass: fallback (no chat_id or no match)
            for (var entry : subs.entrySet()) {
                for (var mEntry : entry.getValue().entrySet()) {
                    for (Subscription s : mEntry.getValue()) {
                        if (s.isGodview()) continue;
                        var rk = s.routingKey();
                        if (rk.channelId().equals(channelId)
                                && rk.appId().equals(appId)
                                && rk.userId().equals(userId)) {
                            return new String[]{entry.getKey(), s.memberName()};
                        }
                    }
                }
            }
            return null;
        }
    }

    // ── SessionDispatcher ───────────────────────────────────────

    /**
     * Team response dispatcher: delivers {@code fan_out} (LogicalTarget list) to physical containers.
     *
     * <p>Flow: select subs by intent → group/dedup by container → build RoutingTarget →
     * {@code channel.send(msg, routingTarget)}. No instance state; all static methods.
     */
    public static final class SessionDispatcher {

        record ContainerKey(String channelId, String appId, String containerId) {
        }

        /**
         * Dispatch fan_out targets to their physical containers.
         *
         * @param msg            outbound message
         * @param sessionId      session id
         * @param fanOut         list of logical targets
         * @param channelManager channel manager
         * @param registry       session sharing registry
         * @return a future that completes when all sends are done
         */
        public static CompletableFuture<Void> dispatch(
                Message msg, String sessionId, List<LogicalTarget> fanOut,
                ChannelManager channelManager, SessionSharingRegistry registry) {
            if (fanOut == null || fanOut.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            var godviewSubs = registry.lookupMember(sessionId, SubRole.GODVIEW);
            var sentContainers = ConcurrentHashMap.<ContainerKey>newKeySet();

            for (LogicalTarget target : fanOut) {
                var subs = selectSubs(target, godviewSubs, registry, sessionId);
                if (subs.isEmpty()) {
                    continue;
                }
                for (var group : groupByContainer(subs)) {
                    ContainerKey containerKey = group.containerKey();
                    if (sentContainers.contains(containerKey)) {
                        continue;
                    }
                    sentContainers.add(containerKey);
                    futures.add(sendToContainer(msg, target, group.subs(), containerKey, channelManager));
                }
            }
            return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        }

        static List<Subscription> selectSubs(
                LogicalTarget target, List<Subscription> godviewSubs,
                SessionSharingRegistry registry, String sessionId) {
            if ("godview".equals(target.intent)) {
                return new ArrayList<>(godviewSubs);
            }
            if (target.mentionAll) {
                List<Subscription> all = registry.lookupAll(sessionId);
                List<Subscription> filtered = new ArrayList<>();
                for (Subscription s : all) {
                    if (!s.isGodview()) {
                        filtered.add(s);
                    }
                }
                return filtered;
            }
            List<Subscription> subs = new ArrayList<>();
            for (String name : target.memberNames) {
                subs.addAll(registry.lookupMember(sessionId, name));
            }
            return subs;
        }

        record ContainerGroup(ContainerKey containerKey, RoutingKeys.DeliveryTarget delivery, List<Subscription> subs) {
        }

        static List<ContainerGroup> groupByContainer(List<Subscription> subs) {
            Map<ContainerKey, ContainerGroup> groups = new LinkedHashMap<>();
            for (Subscription s : subs) {
                ContainerKey key = new ContainerKey(
                        s.routingKey().channelId(),
                        s.routingKey().appId(),
                        s.delivery().getContainerId());
                groups.computeIfAbsent(key, k -> new ContainerGroup(k, s.delivery(), new ArrayList<>()))
                        .subs().add(s);
            }
            return new ArrayList<>(groups.values());
        }

        static CompletableFuture<Void> sendToContainer(
                Message msg, LogicalTarget target, List<Subscription> groupSubs,
                ContainerKey containerKey, ChannelManager channelManager) {
            RoutingKeys.DeliveryTarget delivery = groupSubs.get(0).delivery();
            BaseChannel channel = channelManager.getChannel(containerKey.channelId());
            if (channel == null) {
                LOG.warn("[dispatch] channel not found: channel_id={} app_id={} (registered: {})",
                        containerKey.channelId(), containerKey.appId(),
                        channelManager.getEnabledChannels());
                return CompletableFuture.completedFuture(null);
            }
            RoutingTarget routingTarget = buildRoutingTarget(target, groupSubs, delivery);
            try {
                return channel.send(msg, routingTarget)
                        .orTimeout(10, TimeUnit.SECONDS)
                        .exceptionally(t -> {
                            if (t instanceof TimeoutException
                                    || t.getCause() instanceof TimeoutException) {
                                LOG.error("[dispatch] send timed out after 10s: channel={} app={} intent={}"
                                        + " — skipping to unblock dispatch loop",
                                        containerKey.channelId(), containerKey.appId(), target.intent);
                            } else {
                                LOG.error("[dispatch] send failed: channel={} app={} intent={}: {}",
                                        containerKey.channelId(), containerKey.appId(), target.intent,
                                        t.getMessage());
                            }
                            return null;
                        });
            } catch (Exception e) {
                LOG.error("[dispatch] send failed: channel={} app={} intent={}: {}",
                        containerKey.channelId(), containerKey.appId(), target.intent, e.getMessage());
                return CompletableFuture.completedFuture(null);
            }
        }

        static RoutingTarget buildRoutingTarget(
                LogicalTarget target, List<Subscription> groupSubs,
                RoutingKeys.DeliveryTarget delivery) {
            RoutingTarget rt = new RoutingTarget();
            rt.intent = target.intent;
            rt.speaker = target.speaker;
            rt.mentionAll = target.mentionAll;
            rt.delivery = delivery;
            for (Subscription s : groupSubs) {
                rt.memberNames.add(s.memberName());
                rt.routingKeys.add(s.routingKey());
            }
            // "private" intent does not @mention to avoid bothering human members.
            if (!"private".equals(target.intent)) {
                for (Subscription s : groupSubs) {
                    String puid = getPhysicalUserId(s.delivery());
                    if (puid != null && !puid.isEmpty() && !rt.mentionMemberIds.contains(puid)) {
                        rt.mentionMemberIds.add(puid);
                    }
                }
            }
            return rt;
        }
    }

    /**
     * Response dispatch entry — thin wrapper that delegates to {@link SessionDispatcher#dispatch}.
     *
     * @param msg            outbound message
     * @param sessionId      session id
     * @param fanOut         list of logical targets
     * @param channelManager channel manager
     * @param registry       session sharing registry
     * @return a future that completes when all sends are done
     */
    public static CompletableFuture<Void> dispatchToSession(
            Message msg, String sessionId, List<LogicalTarget> fanOut,
            ChannelManager channelManager, SessionSharingRegistry registry) {
        return SessionDispatcher.dispatch(msg, sessionId, fanOut, channelManager, registry);
    }

    // ── DeliveryTarget field accessors (duck-typing → instanceof) ──

    private static String getWsId(RoutingKeys.DeliveryTarget delivery) {
        if (delivery instanceof RoutingKeys.WebDeliveryTarget ws) {
            return ws.wsId();
        }
        if (delivery instanceof RoutingKeys.TuiDeliveryTarget tui) {
            return tui.wsId();
        }
        return "";
    }

    private static String getPhysicalUserId(RoutingKeys.DeliveryTarget delivery) {
        if (delivery instanceof RoutingKeys.FeishuDeliveryTarget f) {
            return f.physicalUserId();
        }
        if (delivery instanceof RoutingKeys.WechatDeliveryTarget w) {
            return w.userId();
        }
        return "";
    }
}
