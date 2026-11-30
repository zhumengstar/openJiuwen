/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler;

import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Evolution approval state coordination for the gateway message handler.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.message_handler.evolution_approval} module.
 *
 * <p>Owns per-session gateway state for skill evolution approval: pending request ids, deferred
 * approvals (superseding approvals queued behind the current one), queued supplement input,
 * and in-progress flags. All maps are keyed by session_id.
 *
 * @since 0.2.5
 */
public final class EvolutionApprovalCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(EvolutionApprovalCoordinator.class);

    public static final String SKILL_EVOLUTION_APPROVAL_SCHEMA = "openjiuwen.skill_evolution_approval.v1";
    public static final String SKILL_EVOLUTION_APPROVAL_SOURCE = "skill_evolution_approval";

    // ── DTOs ─────────────────────────────────────────────────────

    /**
     * Decision result for a chunk: whether to publish it, and an optional auto-answer message.
     */
    public static final class EvolutionApprovalChunkDecision {
        public final boolean shouldPublishChunk;
        public final Message userMessage;

        public EvolutionApprovalChunkDecision() {
            this.shouldPublishChunk = true;
            this.userMessage = null;
        }

        public EvolutionApprovalChunkDecision(boolean shouldPublishChunk, Message userMessage) {
            this.shouldPublishChunk = shouldPublishChunk;
            this.userMessage = userMessage;
        }
    }

    /**
     * A deferred evolution approval, queued behind the current pending one.
     */
    public static final class DeferredEvolutionApproval {
        public final String requestId;
        public final String chunkRequestId;
        public final String channelId;
        public final Map<String, Object> payload;
        public final Map<String, Object> metadata;

        public DeferredEvolutionApproval(String requestId, String chunkRequestId, String channelId,
                Map<String, Object> payload, Map<String, Object> metadata) {
            this.requestId = requestId;
            this.chunkRequestId = chunkRequestId;
            this.channelId = channelId;
            this.payload = payload;
            this.metadata = metadata;
        }
    }

    /**
     * Result of finishing a pending evolution approval.
     */
    public static final class EvolutionApprovalFinishResult {
        public final Map<String, Object> queuedSupplement;
        public final DeferredEvolutionApproval promotedApproval;

        public EvolutionApprovalFinishResult() {
            this.queuedSupplement = null;
            this.promotedApproval = null;
        }

        public EvolutionApprovalFinishResult(Map<String, Object> queuedSupplement,
                DeferredEvolutionApproval promotedApproval) {
            this.queuedSupplement = queuedSupplement;
            this.promotedApproval = promotedApproval;
        }
    }

    // ── State maps ──────────────────────────────────────────────

    private final Map<String, String> pendingEvolutionApproval = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> hiddenAutoSavedRegularApprovals = new ConcurrentHashMap<>();
    private final Map<String, List<DeferredEvolutionApproval>> deferredEvolutionApprovals = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> queuedSupplementInput = new ConcurrentHashMap<>();
    private final Set<String> sessionEvolutionInProgress = ConcurrentHashMap.newKeySet();

    // ── Module-level functions (static) ─────────────────────────

    /**
     * Check if a request_id is an evolution approval request id.
     * Supports {@code skill_evolve_*} and {@code team_skill_evolve_*}.
     */
    public static boolean isEvolutionApprovalRequestId(Object requestId) {
        if (!(requestId instanceof String s)) {
            return false;
        }
        return s.startsWith("skill_evolve_") || s.startsWith("team_skill_evolve_");
    }

    /**
     * Check if a payload is an evolution approval payload.
     */
    public static boolean isEvolutionApprovalPayload(Object payload) {
        if (!(payload instanceof Map<?, ?> p)) {
            return false;
        }
        if (isEvolutionApprovalRequestId(p.get("request_id"))) {
            return true;
        }
        if ("evolution_interrupt".equals(p.get("source"))) {
            return true;
        }
        if (SKILL_EVOLUTION_APPROVAL_SOURCE.equals(p.get("source"))) {
            return true;
        }
        if (SKILL_EVOLUTION_APPROVAL_SCHEMA.equals(p.get("approval_schema"))) {
            return true;
        }
        Object evolutionMeta = p.get("evolution_meta");
        return evolutionMeta instanceof Map<?, ?> em && "approval".equals(em.get("event_kind"));
    }

    /**
     * Check if a payload is an interrupt-type evolution approval answer.
     */
    @SuppressWarnings("unchecked")
    public static boolean isInterruptEvolutionApprovalAnswerPayload(Object payload) {
        if (!isEvolutionApprovalPayload(payload)) {
            return false;
        }
        Map<String, Object> p = (Map<String, Object>) payload;
        String requestId = String.valueOf(p.getOrDefault("request_id", ""));
        if (requestId.startsWith("call_")) {
            return true;
        }
        if ("evolution_interrupt".equals(p.get("source"))) {
            return true;
        }
        Object evolutionMeta = p.get("evolution_meta");
        return evolutionMeta instanceof Map<?, ?> em
                && "interrupt".equals(em.get("approval_transport"));
    }

    /**
     * Enrich a payload with regular evolution approval metadata defaults.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> ensureRegularEvolutionApprovalMetadata(Map<String, Object> payload) {
        Map<String, Object> enriched = new LinkedHashMap<>(payload);
        enriched.put("source", SKILL_EVOLUTION_APPROVAL_SOURCE);
        enriched.putIfAbsent("approval_schema", SKILL_EVOLUTION_APPROVAL_SCHEMA);
        Object evolutionMetaRaw = enriched.get("evolution_meta");
        Map<String, Object> evolutionMeta;
        if (evolutionMetaRaw instanceof Map<?, ?> em) {
            evolutionMeta = new LinkedHashMap<>((Map<String, Object>) em);
        } else {
            evolutionMeta = new LinkedHashMap<>();
        }
        evolutionMeta.putIfAbsent("event_kind", "approval");
        evolutionMeta.putIfAbsent("rail_kind", "regular");
        evolutionMeta.putIfAbsent("approval_kind", "evolve");
        enriched.put("evolution_meta", evolutionMeta);
        return enriched;
    }

    // ── Coordinator instance methods ────────────────────────────

    public boolean isCurrentPending(String sessionId, Object requestId) {
        return sessionId != null
                && requestId instanceof String
                && requestId.equals(pendingEvolutionApproval.get(sessionId));
    }

    public String pendingRequestId(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        return pendingEvolutionApproval.get(sessionId);
    }

    public List<String> deferredRequestIds(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        List<DeferredEvolutionApproval> deferred = deferredEvolutionApprovals.get(sessionId);
        if (deferred == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (DeferredEvolutionApproval a : deferred) {
            result.add(a.requestId);
        }
        return result;
    }

    public void markPending(String sessionId, Object requestId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        pendingEvolutionApproval.put(sessionId, String.valueOf(requestId));
    }

    public void markSessionInProgress(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        sessionEvolutionInProgress.add(sessionId);
    }

    public void clearSessionInProgress(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        sessionEvolutionInProgress.remove(sessionId);
    }

    public boolean isSessionInProgress(String sessionId) {
        return sessionId != null && sessionEvolutionInProgress.contains(sessionId);
    }

    public boolean shouldQueueSupplement(String sessionId) {
        return isSessionInProgress(sessionId) || pendingRequestId(sessionId) != null;
    }

    public void queueSupplement(String sessionId, String newInput, List<Map<String, Object>> attachments) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("new_input", newInput);
        if (attachments != null && !attachments.isEmpty()) {
            payload.put("attachments", attachments);
        }
        queuedSupplementInput.put(sessionId, payload);
    }

    public Map<String, Object> queuedSupplement(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        return queuedSupplementInput.get(sessionId);
    }

    public Map<String, Object> popQueuedSupplement(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        return queuedSupplementInput.remove(sessionId);
    }

    public void clearPending(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        pendingEvolutionApproval.remove(sessionId);
    }

    /**
     * Finish the current pending approval if the answered request matches.
     *
     * <p>Handles hidden auto-saved regular approvals and stale resolves. When the current
     * pending is resolved, promotes the next deferred approval or returns queued supplement.
     */
    public EvolutionApprovalFinishResult finishIfCurrent(String sessionId, String answeredRequestId) {
        if (sessionId == null || sessionId.isEmpty() || answeredRequestId == null || answeredRequestId.isEmpty()) {
            return null;
        }
        String currentRequestId = pendingEvolutionApproval.get(sessionId);
        if (!answeredRequestId.equals(currentRequestId)) {
            Set<String> hidden = hiddenAutoSavedRegularApprovals.get(sessionId);
            if (hidden != null && hidden.remove(answeredRequestId)) {
                if (hidden.isEmpty()) {
                    hiddenAutoSavedRegularApprovals.remove(sessionId);
                }
                if (currentRequestId == null) {
                    clearSessionInProgress(sessionId);
                }
                LOG.info("[MessageHandler] hidden regular evolution approval resolved: "
                        + "session_id={} answered={} current={}", sessionId, answeredRequestId, currentRequestId);
                return new EvolutionApprovalFinishResult();
            }
            LOG.info("[MessageHandler] stale evolution approval resolved, keep current pending: "
                    + "session_id={} answered={} current={}", sessionId, answeredRequestId, currentRequestId);
            return null;
        }
        pendingEvolutionApproval.remove(sessionId);
        clearSessionInProgress(sessionId);
        DeferredEvolutionApproval promoted = promoteDeferred(sessionId);
        if (promoted != null) {
            return new EvolutionApprovalFinishResult(null, promoted);
        }
        return new EvolutionApprovalFinishResult(queuedSupplementInput.remove(sessionId), null);
    }

    public void clearSession(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        sessionEvolutionInProgress.remove(sessionId);
        pendingEvolutionApproval.remove(sessionId);
        hiddenAutoSavedRegularApprovals.remove(sessionId);
        deferredEvolutionApprovals.remove(sessionId);
        queuedSupplementInput.remove(sessionId);
    }

    public void clearAll() {
        sessionEvolutionInProgress.clear();
        pendingEvolutionApproval.clear();
        hiddenAutoSavedRegularApprovals.clear();
        deferredEvolutionApprovals.clear();
        queuedSupplementInput.clear();
    }

    /**
     * Handle an inbound chunk that may be an evolution approval request.
     *
     * <p>When auto-save is enabled and the approval is a regular (non-interrupt) one,
     * auto-accepts it (returns a decision with shouldPublishChunk=false and an auto-answer Message).
     * When a previous approval is already pending, defers the new one.
     */
    @SuppressWarnings("unchecked")
    public EvolutionApprovalChunkDecision handleChunk(
            Object chunk, String sessionId, Map<String, Object> requestMetadata, boolean autoSaveEnabled) {
        Object payloadRaw = getAttr(chunk, "payload");
        if (!(payloadRaw instanceof Map<?, ?>)) {
            return new EvolutionApprovalChunkDecision();
        }
        Map<String, Object> payload = (Map<String, Object>) payloadRaw;
        String eventType = String.valueOf(payload.getOrDefault("event_type", ""));
        if ("chat.evolution_status".equals(eventType)) {
            handleEvolutionStatus(chunk, sessionId);
        }
        Object approvalRequestId = payload.get("request_id");
        if (!"chat.ask_user_question".equals(eventType) || !isEvolutionApprovalPayload(payload)) {
            return new EvolutionApprovalChunkDecision();
        }
        String incomingRequestId = String.valueOf(approvalRequestId);
        boolean isInterruptApproval = isInterruptEvolutionApprovalAnswerPayload(payload);
        String channelId = String.valueOf(getAttr(chunk, "channel_id", ""));
        EvolutionApprovalChunkDecision decision = decideApprovalChunk(
                chunk, sessionId, incomingRequestId, channelId, requestMetadata, autoSaveEnabled, isInterruptApproval);
        if (!decision.shouldPublishChunk) {
            return decision;
        }
        markPending(sessionId, approvalRequestId);
        LOG.info("[MessageHandler] evolution approval detected: session_id={} request_id={}",
                sessionId, approvalRequestId);
        return decision;
    }

    private void handleEvolutionStatus(Object chunk, String sessionId) {
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) getAttr(chunk, "payload");
        if (payload == null) {
            return;
        }
        String status = String.valueOf(payload.getOrDefault("status", "")).trim().toLowerCase();
        String rid = String.valueOf(getAttr(chunk, "request_id", ""));
        if ("start".equals(status)) {
            markSessionInProgress(sessionId);
            LOG.info("[MessageHandler] evolution status start: session_id={} request_id={}", sessionId, rid);
        } else if ("end".equals(status)) {
            clearSessionInProgress(sessionId);
            LOG.info("[MessageHandler] evolution status end: session_id={} request_id={}", sessionId, rid);
        }
    }

    @SuppressWarnings("unchecked")
    private EvolutionApprovalChunkDecision decideApprovalChunk(
            Object chunk, String sessionId, String incomingRequestId, String channelId,
            Map<String, Object> metadata, boolean autoSaveEnabled, boolean isInterruptApproval) {
        if (sessionId == null || sessionId.isEmpty() || incomingRequestId == null || incomingRequestId.isEmpty()) {
            return new EvolutionApprovalChunkDecision();
        }
        if (autoSaveEnabled && !isInterruptApproval) {
            hiddenAutoSavedRegularApprovals.computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet())
                    .add(incomingRequestId);
            Message autoAnswer = buildAutoAcceptAnswer(channelId, sessionId, incomingRequestId, metadata);
            LOG.info("[MessageHandler] auto-accept evolution approval: session_id={} request_id={}",
                    sessionId, incomingRequestId);
            return new EvolutionApprovalChunkDecision(false, autoAnswer);
        }
        String previousRequestId = pendingEvolutionApproval.get(sessionId);
        if (previousRequestId != null && !previousRequestId.equals(incomingRequestId)) {
            defer(sessionId, incomingRequestId, chunk, metadata);
            return new EvolutionApprovalChunkDecision(false, null);
        }
        return new EvolutionApprovalChunkDecision();
    }

    private static Message buildAutoAcceptAnswer(String channelId, String sessionId,
            String requestId, Map<String, Object> metadata) {
        Map<String, Object> params = ensureRegularEvolutionApprovalMetadata(new LinkedHashMap<>());
        params.put("request_id", requestId);
        params.put("answers", List.of(Map.of("selected_options", List.of("接收"))));
        String id = "auto_evolve_answer_" + Long.toHexString(System.currentTimeMillis())
                + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        return new Message(id, "req", channelId, sessionId, params,
                System.currentTimeMillis() / 1000.0, true);
    }

    @SuppressWarnings("unchecked")
    private void defer(String sessionId, String requestId, Object chunk, Map<String, Object> metadata) {
        List<DeferredEvolutionApproval> deferred = deferredEvolutionApprovals.computeIfAbsent(
                sessionId, k -> Collections.synchronizedList(new ArrayList<>()));
        for (DeferredEvolutionApproval a : deferred) {
            if (a.requestId.equals(requestId)) {
                return;
            }
        }
        Map<String, Object> payload = (Map<String, Object>) getAttr(chunk, "payload");
        Map<String, Object> payloadCopy = payload != null ? new LinkedHashMap<>(payload) : new LinkedHashMap<>();
        Map<String, Object> metaCopy = metadata != null ? new LinkedHashMap<>(metadata) : null;
        deferred.add(new DeferredEvolutionApproval(
                requestId,
                String.valueOf(getAttr(chunk, "request_id", "")),
                String.valueOf(getAttr(chunk, "channel_id", "")),
                payloadCopy,
                metaCopy));
        LOG.info("[MessageHandler] defer superseding evolution approval until current resolves: "
                + "session_id={} current={} deferred={}", sessionId,
                pendingEvolutionApproval.get(sessionId), requestId);
    }

    private DeferredEvolutionApproval promoteDeferred(String sessionId) {
        List<DeferredEvolutionApproval> deferred = deferredEvolutionApprovals.get(sessionId);
        if (deferred == null || deferred.isEmpty()) {
            deferredEvolutionApprovals.remove(sessionId);
            return null;
        }
        DeferredEvolutionApproval next = deferred.remove(0);
        if (deferred.isEmpty()) {
            deferredEvolutionApprovals.remove(sessionId);
        }
        markPending(sessionId, next.requestId);
        markSessionInProgress(sessionId);
        LOG.info("[MessageHandler] promoted deferred evolution approval: session_id={} request_id={}",
                sessionId, next.requestId);
        return next;
    }

    // ── Reflection helpers ──────────────────────────────────────

    private static Object getAttr(Object obj, String attr) {
        return getAttr(obj, attr, null);
    }

    private static Object getAttr(Object obj, String attr, Object defaultValue) {
        if (obj == null) {
            return defaultValue;
        }
        // Try getter method
        String getter = "get" + Character.toUpperCase(attr.charAt(0)) + attr.substring(1);
        try {
            java.lang.reflect.Method m = obj.getClass().getMethod(getter);
            Object result = m.invoke(obj);
            return result != null ? result : defaultValue;
        } catch (Exception e) {
            // try field
        }
        try {
            java.lang.reflect.Field f = obj.getClass().getField(attr);
            Object result = f.get(obj);
            return result != null ? result : defaultValue;
        } catch (Exception e) {
            return defaultValue;
        }
    }
}
