/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.query;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditSnapshotStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.runtree.RunTreeRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.RedisTrajectoryStore;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 全链路只读查询端点（独立管理面，不经 {@code /a2a} 北向暴露）。端点本身按部署侧既有
 * 运维面保护接入；租户作用域强制：audit 查询必须携带非空 tenantId（空值直接 400）；
 * 声明租户下无记录而会话在他租户下存在审计记录时返回 403（不匹配拒绝，不冒充
 * 「不存在」，存在性判定不泄露他租户记录本体——对齐 Python 版 X8 口径）。回放行内
 * 按 seq 归组合并 {@code runtime:audit-dec:*} 决策记录，快照与决策证据同视图返回。
 *
 * @since 2026-08-26
 */
@RestController
@RequestMapping("/manage/trajectory")
public class TrajectoryQueryController {
    private final RedisTrajectoryStore store;
    private final AuditSnapshotStore snapshots;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HostedIngressResolver hostedResolver;

    /**
     * Creates the controller.
     *
     * @param store     trajectory store
     * @param snapshots audit snapshot store
     */
    public TrajectoryQueryController(RedisTrajectoryStore store, AuditSnapshotStore snapshots) {
        this.store = store;
        this.snapshots = snapshots;
    }

    /**
     * Rebuilds the execution tree for a trace id (nodes + delegation edges). Tenant scope
     * comes from the tenantId parameter first, falling back to the X-Tenant-ID header
     * (the platform tenant channel); when either is present, nodes are tenant-scoped and
     * a trace that exists but has no node of the declared tenant is rejected with 403.
     *
     * @param traceId      W3C trace id
     * @param tenantId     optional tenant scope (wins over the header)
     * @param tenantHeader optional X-Tenant-ID header fallback
     * @return nodes and edges (record JSON passthrough)
     */
    public ResponseEntity<Map<String, Object>> runs(@RequestParam("traceId") String traceId,
                                                    @RequestParam(value = "tenantId", required = false) String tenantId,
                                                    @RequestHeader(value = "X-Tenant-ID", required = false)
                                                    String tenantHeader) {
        return queryRuns(traceId, tenantId, tenantHeader, store);
    }

    private static ResponseEntity<Map<String, Object>> queryRuns(String traceId, String tenantId,
            String tenantHeader, RedisTrajectoryStore store) {
        if (traceId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "traceId is required"));
        }
        List<String> nodeKeys = store.scan(RedisTrajectoryStore.traceIndexPrefix(traceId) + "*");
        List<String> nodes = new ArrayList<>();
        List<String> edges = new ArrayList<>();
        for (String indexKey : nodeKeys) {
            String runId = RedisTrajectoryStore.decodeRunId(indexKey.substring(indexKey.lastIndexOf(':') + 1));
            store.getRecord(RedisTrajectoryStore.runKey(runId)).ifPresent(nodes::add);
            for (String edgeIndex : store.scan(RedisTrajectoryStore.parentIndexPrefix(runId) + "*")) {
                String childRunId = RedisTrajectoryStore.decodeRunId(
                        edgeIndex.substring(edgeIndex.lastIndexOf(':') + 1));
                store.getRecord(RedisTrajectoryStore.runEdgeKey(runId, childRunId)).ifPresent(edges::add);
            }
        }
        String effectiveTenant = isBlank(tenantId) ? tenantHeader : tenantId;
        if (!isBlank(effectiveTenant)) {
            List<String> scoped = nodes.stream()
                    .filter(node -> RunTreeRecord.readNode(node)
                            .flatMap(RunTreeRecord.NodeView::tenantId)
                            .map(effectiveTenant::equals).orElse(false))
                    .toList();
            if (!nodes.isEmpty() && scoped.isEmpty()) {
                return ResponseEntity.status(org.springframework.http.HttpStatus.FORBIDDEN)
                        .body(Map.of("error", "trace does not belong to the declared tenant"));
            }
            nodes = scoped;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("traceId", traceId);
        result.put("nodes", nodes);
        result.put("edges", edges);
        return ResponseEntity.ok(result);
    }

    /**
     * Replays audit snapshots of a conversation in seq order (gap markers included).
     * Tenant comes from the tenantId parameter first, falling back to the X-Tenant-ID
     * header; both absent yields 400.
     *
     * @param tenantId       tenant id (key space is tenant-scoped)
     * @param conversationId conversation id
     * @param tenantHeader   optional X-Tenant-ID header fallback
     * @return ordered snapshot entries
     */
    public ResponseEntity<Map<String, Object>> audit(@RequestParam("tenantId") String tenantId,
                                                     @RequestParam("conversationId") String conversationId,
                                                     @RequestHeader(value = "X-Tenant-ID", required = false)
                                                     String tenantHeader) {
        return queryAudit(tenantId, conversationId, tenantHeader, store, snapshots);
    }

    private static ResponseEntity<Map<String, Object>> queryAudit(String tenantId, String conversationId,
            String tenantHeader, RedisTrajectoryStore store, AuditSnapshotStore snapshots) {
        String effectiveTenant = isBlank(tenantId) ? tenantHeader : tenantId;
        if (isBlank(effectiveTenant)) {
            return ResponseEntity.badRequest().body(Map.of("error", "tenantId is required"));
        }
        if (conversationId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "conversationId is required"));
        }
        List<AuditSnapshotStore.ReplayEntry> replay = snapshots.replay(effectiveTenant, conversationId);
        if (replay.isEmpty() && existsInOtherTenant(effectiveTenant, conversationId, store)) {
            return ResponseEntity.status(org.springframework.http.HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "conversation does not belong to the declared tenant"));
        }
        Map<Long, List<String>> decisions = decisionsByRound(effectiveTenant, conversationId, store);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (AuditSnapshotStore.ReplayEntry entry : replay) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("seq", entry.seq());
            row.put("gap", entry.isGap());
            Optional.ofNullable(entry.json()).ifPresent(json -> row.put("snapshot", json));
            List<String> roundDecisions = decisions.get(entry.seq());
            if (roundDecisions != null && !roundDecisions.isEmpty()) {
                row.put("decisions", roundDecisions);
            }
            entries.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tenantId", effectiveTenant);
        result.put("conversationId", conversationId);
        result.put("entries", entries);
        return ResponseEntity.ok(result);
    }

    /**
     * Selects a fixed query store before reusing the existing run-tree query.
     *
     * @param traceId trace to query
     * @param tenantId optional query tenant
     * @param tenantHeader optional tenant header
     * @param agentIds optional hosted target selector
     * @return run-tree response or a selection error
     */
    @GetMapping("/runs")
    public ResponseEntity<Map<String, Object>> routedRuns(@RequestParam("traceId") String traceId,
            @RequestParam(value = "tenantId", required = false) String tenantId,
            @RequestHeader(value = "X-Tenant-ID", required = false) String tenantHeader,
            @RequestParam(value = "agentId", required = false) List<String> agentIds) {
        try {
            if (hostedResolver == null) {
                return runs(traceId, tenantId, tenantHeader);
            }
            var target = hostedResolver.resolveQuery(agentIds);
            return queryRuns(traceId, tenantId, tenantHeader,
                    target.extension(RedisTrajectoryStore.class).orElseThrow());
        } catch (HostedIngressResolver.SelectionException error) {
            return ResponseEntity.status(error.status()).body(Map.of("error", error.getMessage(),
                    "reason", error.reason()));
        }
    }

    /**
     * Selects the same local audit stores used by execution, including tenant existence checks.
     *
     * @param tenantId tenant to query
     * @param conversationId conversation to query
     * @param tenantHeader optional tenant header
     * @param agentIds optional hosted target selector
     * @return audit response or a selection error
     */
    @GetMapping("/audit")
    public ResponseEntity<Map<String, Object>> routedAudit(@RequestParam("tenantId") String tenantId,
            @RequestParam("conversationId") String conversationId,
            @RequestHeader(value = "X-Tenant-ID", required = false) String tenantHeader,
            @RequestParam(value = "agentId", required = false) List<String> agentIds) {
        try {
            if (hostedResolver == null) {
                return audit(tenantId, conversationId, tenantHeader);
            }
            var target = hostedResolver.resolveQuery(agentIds);
            return queryAudit(tenantId, conversationId, tenantHeader,
                    target.extension(RedisTrajectoryStore.class).orElseThrow(),
                    target.extension(AuditSnapshotStore.class).orElseThrow());
        } catch (HostedIngressResolver.SelectionException error) {
            return ResponseEntity.status(error.status()).body(Map.of("error", error.getMessage(),
                    "reason", error.reason()));
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Groups decision-record JSON payloads by round seq (seq parsed from the key tail).
     *
     * @param tenantId       tenant id
     * @param conversationId conversation id
     * @param store selected trajectory store
     * @return round seq to decision record JSON list
     */
    private static Map<Long, List<String>> decisionsByRound(String tenantId, String conversationId,
            RedisTrajectoryStore store) {
        Map<Long, List<String>> byRound = new LinkedHashMap<>();
        String prefix = RedisTrajectoryStore.auditDecisionScanPrefix(tenantId, conversationId);
        for (String key : store.scan(prefix + "*")) {
            String tail = key.substring(prefix.length());
            String seqSegment = tail.contains(":") ? tail.substring(0, tail.indexOf(':')) : tail;
            Optional<String> record = store.getRecord(key);
            if (record.isEmpty()) {
                continue;
            }
            byRound.computeIfAbsent(parseSeq(seqSegment), seq -> new ArrayList<>()).add(record.get());
        }
        return byRound;
    }

    /**
     * Checks whether the conversation has audit records under any other tenant.
     *
     * @param tenantId       declared tenant id
     * @param conversationId conversation id
     * @param store selected trajectory store
     * @return true when records exist under another tenant
     */
    private static boolean existsInOtherTenant(String tenantId, String conversationId, RedisTrajectoryStore store) {
        String own = RedisTrajectoryStore.auditLatestKey(tenantId, conversationId);
        return store.scan(RedisTrajectoryStore.auditLatestGlobForConversation(conversationId))
                .stream().anyMatch(key -> !own.equals(key));
    }

    private static long parseSeq(String seqSegment) {
        try {
            return Long.parseLong(seqSegment);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
