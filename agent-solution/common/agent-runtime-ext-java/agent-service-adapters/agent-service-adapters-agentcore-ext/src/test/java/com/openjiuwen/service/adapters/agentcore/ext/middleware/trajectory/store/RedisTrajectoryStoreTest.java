/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.FrozenRedisClientStub;

import org.junit.jupiter.api.Test;

/**
 * RedisTrajectoryStore 的单元测试：key 空间构建（Base64-url 编码纪律）、记录/索引读写、
 * seq 预占两步、latest 推进与前缀扫描。
 */
class RedisTrajectoryStoreTest {
    private final FrozenRedisClientStub client = new FrozenRedisClientStub();
    private final RedisTrajectoryStore store = new RedisTrajectoryStore(client, 3600L);

    @Test
    void runKeyEncodesClientControlledSegments() {
        // 客户端可控段编码入 key；'#' 是结构分隔符可保留；glob 元字符不得出现
        String key = RedisTrajectoryStore.runKey("task*1?x[0]#1");
        assertThat(key).startsWith("runtime:run:");
        assertThat(key).doesNotContain("*").doesNotContain("?").doesNotContain("[");
        // runKeyPrefix 必须是 runKey 的真前缀（Base64 整体编码不具备前缀保持性，故只编码 task 段）
        assertThat(RedisTrajectoryStore.runKey("task-1#1"))
                .startsWith(RedisTrajectoryStore.runKeyPrefix("task-1"));
    }

    @Test
    void scanRoundKeysFindsAllRoundsOfTask() {
        store.putRecord(RedisTrajectoryStore.runKey("task-1#1"), "n1");
        store.putRecord(RedisTrajectoryStore.runKey("task-1#2"), "n2");
        store.putRecord(RedisTrajectoryStore.runKey("task-2#1"), "other");
        assertThat(store.scanRoundKeys("task-1")).hasSize(2);
    }

    @Test
    void auditKeysFollowKeySpace() {
        assertThat(RedisTrajectoryStore.auditKey("t1", "c1", "00000003")).startsWith("runtime:audit:");
        assertThat(RedisTrajectoryStore.auditLatestKey("t1", "c1")).endsWith(":latest");
        assertThat(RedisTrajectoryStore.auditDecisionKey("t1", "c1", "00000003", "0007"))
                .startsWith("runtime:audit-dec:");
        assertThat(RedisTrajectoryStore.seq8(3)).isEqualTo("00000003");
        assertThat(RedisTrajectoryStore.seq4(7)).isEqualTo("0007");
    }

    @Test
    void putAndGetRecordRoundTrips() {
        String key = RedisTrajectoryStore.runKey("task-1#1");
        store.putRecord(key, "{\"kind\":\"local\"}");
        assertThat(store.getRecord(key)).contains("{\"kind\":\"local\"}");
        assertThat(client.lastTtl()).isEqualTo(3600L);
    }

    @Test
    void allocateSeqOnlyOnceAndSetsExpire() {
        assertThat(store.allocateSeq("seq:k", "00000001", 60L)).isTrue();
        assertThat(store.allocateSeq("seq:k", "00000002", 60L)).isFalse();
        assertThat(client.expireCalls).containsKey("seq:k");
    }

    @Test
    void advanceLatestOverwritesAndRefreshesTtl() {
        store.advanceLatest("latest:k", "00000007");
        assertThat(client.stringValues).containsEntry("latest:k", "00000007");
        assertThat(client.expireCalls).containsEntry("latest:k", 3600L);
    }

    @Test
    void existsAndScanDelegateToClient() {
        store.putRecord(RedisTrajectoryStore.runKey("task-1#1"), "v");
        assertThat(store.exists(RedisTrajectoryStore.runKey("task-1#1"))).isTrue();
        assertThat(store.scan("runtime:run:*")).hasSize(1);
    }
}
