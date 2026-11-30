/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventCollector;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditSnapshotStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.query.TrajectoryQueryController;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.runtree.RunTreeTaskStoreDecorator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.AsyncTrajectoryWriter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.RedisTrajectoryStore;
import com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * 入口标识 → 执行树/审计的端到端链路测试（issue !203 复审）：carrier 条目（经静态桥
 * 注册实现写入，模拟 bus 入口绑定）→ TaskStore 装饰器开/闭轮 → Redis 记录与 trace
 * 索引 → /manage/trajectory/runs 与 /audit 查询闭环。内存 map 充当 Redis。
 */
class CarrierToRunTreeChainTest {
    private static final String TRACE_ID = "95b3cda2717653eb156778fff5153bcd";
    private static final String CONV = "conv-bus-1";
    private static final String TENANT = "tenant-1";

    private final Map<String, String> kv = new ConcurrentHashMap<>();
    private final RuntimeRedisClient client = mock(RuntimeRedisClient.class);

    @AfterEach
    void clearBridge() {
        TrajectoryIdentityBridge.clear();
    }

    @Test
    void carrierEntryFlowsThroughDecoratorToTraceIndexAuditAndQuery() {
        stubRedis();
        TraceContextCarrier carrier = TraceContextCarrier.create(3600L);
        new TrajectoryLinkAutoConfiguration().identityBridgeRegistrar(carrier);
        TrajectoryIdentityBridge.bind(new TrajectoryIdentityBridge.IngressIdentity(CONV, TRACE_ID, TENANT, "bus"));

        RedisTrajectoryStore store = new RedisTrajectoryStore(client, 3600L);
        AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(1000, 5);
        writer.start();
        try {
            AuditSnapshotStore snapshots = new AuditSnapshotStore(store, writer);
            AuditEventCollector audit = new AuditEventCollector(snapshots, store, writer);
            TaskStore decorated = new RunTreeTaskStoreDecorator(new InMemoryTaskStore(), carrier, store, writer,
                    audit);
            decorated.save(task(TaskState.TASK_STATE_WORKING), true);
            decorated.save(task(TaskState.TASK_STATE_COMPLETED), false);

            String traceIndexKey = RedisTrajectoryStore.traceIndexKey(TRACE_ID, "task-1#1");
            waitUntil(() -> kv.containsKey(traceIndexKey));
            waitUntil(() -> kv.containsKey(RedisTrajectoryStore.auditLatestKey(TENANT, CONV)));

            TrajectoryQueryController controller = new TrajectoryQueryController(store, snapshots);
            ResponseEntity<Map<String, Object>> runs = controller.runs(TRACE_ID, TENANT, null);
            assertThat(runs.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat((List<?>) runs.getBody().get("nodes")).hasSize(1);
            Object node = ((List<?>) runs.getBody().get("nodes")).get(0);
            assertThat(node.toString()).contains(TRACE_ID).contains(TENANT);

            ResponseEntity<Map<String, Object>> auditResp = controller.audit(TENANT, CONV, null);
            assertThat(auditResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            Object entries = auditResp.getBody().get("entries");
            if (!(entries instanceof List<?> list) || list.size() != 1 || !(list.get(0) instanceof Map<?, ?> row)) {
                throw new AssertionError("audit entries shape unexpected");
            }
            assertThat(row.get("snapshot").toString()).contains("\"finalState\":\"TASK_STATE_COMPLETED\"");
            assertThat(row.get("decisions").toString()).contains("lifecycle")
                    .contains("\"from\":\"TASK_STATE_WORKING\"");
            assertThat(row.get("snapshot").toString()).contains("\"ingressChannel\":\"bus\"");
        } finally {
            writer.close();
        }
    }

    private void stubRedis() {
        when(client.get(anyString())).thenAnswer(inv -> kv.get(inv.getArgument(0)));
        when(client.get(any(byte[].class))).thenAnswer(inv -> {
            String value = kv.get(new String(inv.getArgument(0), StandardCharsets.UTF_8));
            return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
        });
        when(client.setex(anyString(), anyLong(), anyString())).thenAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(2));
            return "OK";
        });
        when(client.set(anyString(), anyString())).thenAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(1));
            return "OK";
        });
        when(client.setnx(anyString(), anyString())).thenAnswer(inv ->
                kv.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null ? 1L : 0L);
        when(client.exists(anyString())).thenAnswer(inv -> kv.containsKey(inv.getArgument(0)));
        when(client.scanIter(anyString())).thenAnswer(inv -> globMatch(inv.getArgument(0)));
    }

    private List<String> globMatch(String pattern) {
        String regex = pattern.replace(".", "\\.").replace("*", ".*");
        List<String> matched = new ArrayList<>();
        for (String key : kv.keySet()) {
            if (key.matches(regex)) {
                matched.add(key);
            }
        }
        return matched;
    }

    private static Task task(TaskState state) {
        return Task.builder().id("task-1").contextId(CONV).status(new TaskStatus(state)).build();
    }

    private static void waitUntil(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                return;
            }
        }
        throw new AssertionError("condition not met within 5s");
    }
}
