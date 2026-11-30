/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditSnapshotStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.AsyncTrajectoryWriter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.RedisTrajectoryStore;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * TrajectoryQueryController 的单元测试：runs 执行树重建（索引段解码）、audit 回放、参数校验。
 */
class TrajectoryQueryControllerTest {
    private final RedisTrajectoryStore store = mock(RedisTrajectoryStore.class);
    private final AuditSnapshotStore snapshots = new AuditSnapshotStore(store, mock(AsyncTrajectoryWriter.class));
    private final TrajectoryQueryController controller = new TrajectoryQueryController(store, snapshots);

    @Test
    void runsRebuildsTreeWithDecodedSegments() {
        String traceId = "1cd0e9b4ebc1bc708de6aae571b089ce";
        String traceIndex = RedisTrajectoryStore.traceIndexKey(traceId, "task-1#1");
        when(store.scan(RedisTrajectoryStore.traceIndexPrefix(traceId) + "*")).thenReturn(List.of(traceIndex));
        when(store.getRecord(RedisTrajectoryStore.runKey("task-1#1"))).thenReturn(Optional.of("node1"));
        String parentIndex = RedisTrajectoryStore.parentIndexKey("task-1#1", "remote-9");
        when(store.scan(RedisTrajectoryStore.parentIndexPrefix("task-1#1") + "*"))
                .thenReturn(List.of(parentIndex));
        when(store.getRecord(RedisTrajectoryStore.runEdgeKey("task-1#1", "remote-9")))
                .thenReturn(Optional.of("edge1"));
        ResponseEntity<Map<String, Object>> response = controller.runs(traceId, null, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("nodes")).isEqualTo(List.of("node1"));
        assertThat(response.getBody().get("edges")).isEqualTo(List.of("edge1"));
    }

    @Test
    void auditRequiresTenantAndConversation() {
        assertThat(controller.audit("", "c", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.audit("t", "", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.runs(" ", null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void auditReplaysEntries() {
        when(store.getRecord(anyString())).thenReturn(Optional.empty());
        ResponseEntity<Map<String, Object>> response = controller.audit("t", "c", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("entries")).isEqualTo(List.of());
    }

    @Test
    void auditMergesDecisionRecordsByRound() {
        when(store.getRecord(RedisTrajectoryStore.auditLatestKey("t", "c")))
                .thenReturn(Optional.of("00000001"));
        when(store.getRecord(RedisTrajectoryStore.auditKey("t", "c", "00000001")))
                .thenReturn(Optional.of("snap1"));
        String decisionKey = RedisTrajectoryStore.auditDecisionKey("t", "c", "00000001", "0001");
        when(store.scan(RedisTrajectoryStore.auditDecisionScanPrefix("t", "c") + "*"))
                .thenReturn(List.of(decisionKey));
        when(store.getRecord(decisionKey)).thenReturn(Optional.of("{\"type\":\"approval\"}"));
        ResponseEntity<Map<String, Object>> response = controller.audit("t", "c", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Object raw = response.getBody().get("entries");
        if (!(raw instanceof List<?> entries) || entries.size() != 1
                || !(entries.get(0) instanceof Map<?, ?> row)) {
            throw new AssertionError("entries shape unexpected");
        }
        assertThat(row.get("snapshot")).isEqualTo("snap1");
        assertThat(row.get("decisions")).isEqualTo(List.of("{\"type\":\"approval\"}"));
    }

    @Test
    void auditReturns403WhenConversationExistsInOtherTenant() {
        when(store.getRecord(anyString())).thenReturn(Optional.empty());
        when(store.scan(RedisTrajectoryStore.auditLatestGlobForConversation("c")))
                .thenReturn(List.of(RedisTrajectoryStore.auditLatestKey("other-tenant", "c")));
        ResponseEntity<Map<String, Object>> response = controller.audit("t", "c", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void auditReturns200EmptyWhenConversationExistsNowhere() {
        when(store.getRecord(anyString())).thenReturn(Optional.empty());
        when(store.scan(RedisTrajectoryStore.auditLatestGlobForConversation("c")))
                .thenReturn(List.of());
        ResponseEntity<Map<String, Object>> response = controller.audit("t", "c", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("entries")).isEqualTo(List.of());
    }

    @Test
    void runsWithMatchingTenantReturnsNodes() {
        String traceId = "1cd0e9b4ebc1bc708de6aae571b089ce";
        String node = nodeJson("tenant-1");
        String traceIndex = RedisTrajectoryStore.traceIndexKey(traceId, "task-1#1");
        when(store.scan(RedisTrajectoryStore.traceIndexPrefix(traceId) + "*")).thenReturn(List.of(traceIndex));
        when(store.getRecord(RedisTrajectoryStore.runKey("task-1#1"))).thenReturn(Optional.of(node));
        when(store.scan(RedisTrajectoryStore.parentIndexPrefix("task-1#1") + "*")).thenReturn(List.of());
        ResponseEntity<Map<String, Object>> response = controller.runs(traceId, "tenant-1", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("nodes")).isEqualTo(List.of(node));
    }

    @Test
    void runsWithMismatchedTenantReturns403() {
        String traceId = "1cd0e9b4ebc1bc708de6aae571b089ce";
        String traceIndex = RedisTrajectoryStore.traceIndexKey(traceId, "task-1#1");
        when(store.scan(RedisTrajectoryStore.traceIndexPrefix(traceId) + "*")).thenReturn(List.of(traceIndex));
        when(store.getRecord(RedisTrajectoryStore.runKey("task-1#1"))).thenReturn(Optional.of(nodeJson("tenant-1")));
        when(store.scan(RedisTrajectoryStore.parentIndexPrefix("task-1#1") + "*")).thenReturn(List.of());
        ResponseEntity<Map<String, Object>> response = controller.runs(traceId, "other-tenant", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void runsWithMismatchedTenantHeaderReturns403() {
        String traceId = "1cd0e9b4ebc1bc708de6aae571b089ce";
        String traceIndex = RedisTrajectoryStore.traceIndexKey(traceId, "task-1#1");
        when(store.scan(RedisTrajectoryStore.traceIndexPrefix(traceId) + "*")).thenReturn(List.of(traceIndex));
        when(store.getRecord(RedisTrajectoryStore.runKey("task-1#1"))).thenReturn(Optional.of(nodeJson("tenant-1")));
        when(store.scan(RedisTrajectoryStore.parentIndexPrefix("task-1#1") + "*")).thenReturn(List.of());
        ResponseEntity<Map<String, Object>> response = controller.runs(traceId, null, "other-tenant");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void runsWithMatchingTenantHeaderReturnsNodes() {
        String traceId = "1cd0e9b4ebc1bc708de6aae571b089ce";
        String node = nodeJson("tenant-1");
        String traceIndex = RedisTrajectoryStore.traceIndexKey(traceId, "task-1#1");
        when(store.scan(RedisTrajectoryStore.traceIndexPrefix(traceId) + "*")).thenReturn(List.of(traceIndex));
        when(store.getRecord(RedisTrajectoryStore.runKey("task-1#1"))).thenReturn(Optional.of(node));
        when(store.scan(RedisTrajectoryStore.parentIndexPrefix("task-1#1") + "*")).thenReturn(List.of());
        ResponseEntity<Map<String, Object>> response = controller.runs(traceId, null, "tenant-1");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("nodes")).isEqualTo(List.of(node));
    }

    @Test
    void auditFallsBackToTenantHeader() {
        when(store.getRecord(anyString())).thenReturn(Optional.empty());
        when(store.scan(RedisTrajectoryStore.auditLatestGlobForConversation("c"))).thenReturn(List.of());
        ResponseEntity<Map<String, Object>> response = controller.audit("", "c", "t");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("tenantId")).isEqualTo("t");
    }

    @Test
    void auditReturns400WhenTenantAndHeaderBothBlank() {
        assertThat(controller.audit(null, "c", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private static String nodeJson(String tenantId) {
        return "{\"runId\":\"task-1#1\",\"kind\":\"local\",\"startedAt\":\"2026-08-29T00:00:00Z\","
                + "\"traceId\":\"1cd0e9b4ebc1bc708de6aae571b089ce\",\"tenantId\":\"" + tenantId + "\"}";
    }
}
