/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话上下文持久化单测（L1 内存 + L2 {@link SessionStore}）。
 *
 * <p>核心口径：**新建一个 {@code SessionManager} 实例 = 模拟 lead 重启**（L1 空、L2 保留）。
 * 凡是「重启后还能读回」的断言都这么写——这是本改造唯一要保证的事。
 *
 * <p>为什么需要它：重启丢 {@code doc:*} 会让 {@code read_template} 报「本会话未上传模板文件」，
 * 用户以为上传失败要重传；丢 {@code __interrupt_endpoint} 会让 HITL {@code resume} 报
 * 「无待确认的中断」。
 */
class SessionManagerTest {
    private static final String DOC_KEY = "doc:minio://uploads/s1_1700000000000_尽调报告_模板.pdf";

    /** 内存版 L2（模拟 Redis）。 */
    private static final class FakeStore implements SessionStore {
        final Map<String, Map<String, String>> data = new ConcurrentHashMap<>();
        int allCalls = 0;

        @Override
        public void ensure(String sid, String userId, String role) {
            Map<String, String> m = data.computeIfAbsent(sid, k -> new ConcurrentHashMap<>());
            m.put(RedisSessionStore.META_MARK, "1");
            if (userId != null) {
                m.put(RedisSessionStore.META_USER, userId);
            }
            if (role != null) {
                m.put(RedisSessionStore.META_ROLE, role);
            }
        }

        @Override
        public boolean exists(String sid) {
            return data.containsKey(sid);
        }

        @Override
        public void put(String sid, String field, String value) {
            data.computeIfAbsent(sid, k -> new ConcurrentHashMap<>()).put(field, value);
        }

        @Override
        public String get(String sid, String field) {
            Map<String, String> m = data.get(sid);
            return m == null ? null : m.get(field);
        }

        @Override
        public Map<String, String> all(String sid) {
            allCalls++;
            Map<String, String> m = data.get(sid);
            return m == null ? Map.of() : new LinkedHashMap<>(m);
        }

        @Override
        public void remove(String sid, String field) {
            Map<String, String> m = data.get(sid);
            if (m != null) {
                m.remove(field);
            }
        }

        @Override
        public void delete(String sid) {
            data.remove(sid);
        }
    }
    // ── 重启后仍能读回（本改造的全部意义） ──

    @Test
    void afterRestart_uploadedTemplateRefStillReadable() {
        FakeStore store = new FakeStore();
        SessionManager before = new SessionManager(store);
        before.ensureSession("s1", "u1", "user");
        before.setContext("s1", DOC_KEY, "尽调报告_模板.pdf");

        // 模拟 lead 重启：新实例 = 新 L1，同一个 L2
        SessionManager after = new SessionManager(store);

        assertEquals(1, after.listDocRefs("s1").size(), "重启后 doc 引用必须还在（否则 read_template 报未上传模板）");
        assertEquals("尽调报告_模板.pdf", after.listDocRefs("s1").get(0).get("name"));
        assertEquals("minio://uploads/s1_1700000000000_尽调报告_模板.pdf",
            after.listDocRefs("s1").get(0).get("ref"));
    }

    @Test
    void afterRestart_hitlEndpointAndPrepConfigAlsoReadable() {
        FakeStore store = new FakeStore();
        SessionManager before = new SessionManager(store);
        before.ensureSession("s1", "u1", "user");
        before.setContext("s1", "__interrupt_endpoint", "http://127.0.0.1:9100");
        before.setContext("s1", "ivr_prewrite_brief", "{\"chapters\":[1,2]}");

        SessionManager after = new SessionManager(store);

        assertEquals("http://127.0.0.1:9100", after.getContext("s1", "__interrupt_endpoint").orElse(null),
            "重启后 HITL 中断端点必须还在（否则 resume 报「无待确认的中断」）");
        assertEquals("{\"chapters\":[1,2]}", after.getContext("s1", "ivr_prewrite_brief").orElse(null));
    }

    @Test
    void afterRestart_sessionExistsStillTrue() {
        FakeStore store = new FakeStore();
        new SessionManager(store).ensureSession("s1", "u1", "user");

        SessionManager after = new SessionManager(store);

        assertTrue(after.sessionExists("s1"), "L1 未命中须回落 L2，不能认不出自己的会话");
        assertFalse(after.sessionExists("没这个会话"), "L2 也没有 → false");
    }

    @Test
    void afterRestart_previousAgentOutputAlsoReadable() {
        FakeStore store = new FakeStore();
        SessionManager before = new SessionManager(store);
        before.ensureSession("s1", "u1", "user");
        before.setContext("s1", "previous_agent_output", "第一章 行业概况……");

        assertEquals("第一章 行业概况……", new SessionManager(store).getContext("s1", "previous_agent_output").orElse(null),
            "口径统一：context 整份落 L2（体积由 TTL 兜住）");
    }

    // ── 降级：无 L2 时行为与改造前逐字一致 ──

    @Test
    void withoutL2_behaviorSameAsBefore_lostOnRestart() {
        SessionManager before = new SessionManager(null);
        String sid = before.ensureSession("s1", "u1", "user");
        before.setContext("s1", DOC_KEY, "尽调报告_模板.pdf");

        assertEquals("s1", sid);
        assertEquals(1, before.listDocRefs("s1").size(), "同一实例内读写照常");
        assertTrue(before.sessionExists("s1"));

        SessionManager after = new SessionManager(null);   // 重启
        assertEquals(0, after.listDocRefs("s1").size(), "无 L2 = 重启即丢（降级路径的已知代价）");
        assertFalse(after.sessionExists("s1"));
        assertTrue(after.getContext("s1", "previous_agent_output").isEmpty());
    }

    // ── 分层一致性 ──

    @Test
    void afterBackfill_l1Hit_noRepeatedL2Query() {
        FakeStore store = new FakeStore();
        new SessionManager(store).ensureSession("s1", "u1", "user");

        SessionManager after = new SessionManager(store);
        assertEquals(0, store.allCalls);
        after.listDocRefs("s1");                      // 首次：L1 未命中 → 查 L2 回填
        int afterFirst = store.allCalls;
        after.listDocRefs("s1");
        after.getContext("s1", "__interrupt_endpoint");

        assertEquals(afterFirst, store.allCalls, "回填后 L1 即为权威，不该每次读都打 L2");
    }

    @Test
    void removeContext_removesBothSides_noReviveAfterRestart() {
        FakeStore store = new FakeStore();
        SessionManager before = new SessionManager(store);
        before.ensureSession("s1", "u1", "user");
        before.setContext("s1", "ivr_prewrite_brief", "{}");
        before.removeContext("s1", "ivr_prewrite_brief");

        assertTrue(new SessionManager(store).getContext("s1", "ivr_prewrite_brief").isEmpty(),
            "一次性消费语义不能因为持久化而复活");
    }

    @Test
    void expire_clearsBothSides() {
        FakeStore store = new FakeStore();
        SessionManager before = new SessionManager(store);
        before.ensureSession("s1", "u1", "user");
        before.setContext("s1", DOC_KEY, "x.pdf");
        before.expire("s1");

        assertFalse(new SessionManager(store).sessionExists("s1"));
    }

    @Test
    void sessionNotEnsured_setContextStillNotPersistedToL2() {
        FakeStore store = new FakeStore();

        new SessionManager(store).setContext("没ensure过", DOC_KEY, "x.pdf");

        assertTrue(store.data.isEmpty(), "原语义：会话不存在则静默丢弃（调用方须先 ensureSession）");
    }

    @Test
    void sessionInL2_backfillBeforeWrite_noLoss() {
        FakeStore store = new FakeStore();
        new SessionManager(store).ensureSession("s1", "u1", "user");

        // 新实例（L1 空）直接写：须先 hydrate 才认得这个会话
        SessionManager after = new SessionManager(store);
        after.setContext("s1", DOC_KEY, "x.pdf");

        assertEquals(1, after.listDocRefs("s1").size());
        assertEquals(1, new SessionManager(store).listDocRefs("s1").size(), "写入须落 L2");
    }

    // ── REDIS_URL 解析 ──

    @Test
    void redisUrlParse_variousForms() {
        RedisSessionStore.Endpoint plain = RedisSessionStore.parse("redis://localhost:6379");
        assertEquals("localhost", plain.host);
        assertEquals(6379, plain.port);
        assertNull(plain.password);

        RedisSessionStore.Endpoint withDb = RedisSessionStore.parse("redis://127.0.0.1:6380/2");
        assertEquals("127.0.0.1", withDb.host);
        assertEquals(6380, withDb.port);

        RedisSessionStore.Endpoint pwd = RedisSessionStore.parse("redis://:__YOUR_PASSWORD__@example.internal:6379");
        assertEquals("example.internal", pwd.host);
        assertEquals("__YOUR_PASSWORD__", pwd.password);
        assertNull(pwd.user);

        RedisSessionStore.Endpoint userPwd = RedisSessionStore.parse(
                "redis://__YOUR_DB_USER__:__YOUR_PASSWORD__@example.internal");
        assertEquals("__YOUR_DB_USER__", userPwd.user);
        assertEquals("__YOUR_PASSWORD__", userPwd.password);
        assertEquals(6379, userPwd.port, "缺端口回落 6379");

        assertFalse(RedisSessionStore.parse("redis://:__YOUR_PASSWORD__@example.internal:6379").masked().contains(
                "__YOUR_PASSWORD__"),
            "日志里不能出现密码");
    }

    /**
     * 空串凭证必须归一成 {@code null}——否则 {@link RedisSessionStore#fromEnv()} 会走带凭证的构造，
     * Jedis 真的发 {@code AUTH ""} → {@code WRONGPASS} → 整个 L2 静默降级成纯内存（功能等于没做）。
     * 2026-10-12 在灰度真 Redis 上实测抓到（假 store 不连网，单测抓不到）。
     */
    @Test
    void redisUrlParse_blankCredentialsNormalizedToNull() {
        RedisSessionStore.Endpoint e1 = RedisSessionStore.parse("redis://:@localhost:6379");
        assertNull(e1.user, "空 user 必须是 null（否则 Jedis 发 AUTH \"\"）");
        assertNull(e1.password, "空 password 必须是 null");

        RedisSessionStore.Endpoint e2 = RedisSessionStore.parse("redis://localhost:6379");
        assertNull(e2.user);
        assertNull(e2.password);

        RedisSessionStore.Endpoint e3 = RedisSessionStore.parse("redis://:__YOUR_PASSWORD__@localhost:6379");
        assertNull(e3.user, "只给密码时 user 为 null");
        assertEquals("__YOUR_PASSWORD__", e3.password);
    }

    @Test
    void keyLayout_sessionIdSuffixWithColon_noPrefixCollision() {
        assertEquals("lead:sctx:t_demo07:doc:x", RedisSessionStore.key("t_demo07", "doc:x"));
        assertEquals("lead:sctx:t_demo07:", RedisSessionStore.keyPrefix("t_demo07"));
        assertFalse(RedisSessionStore.key("t_demo07x", "doc:x").startsWith(RedisSessionStore.keyPrefix("t_demo07")),
            "t_demo07 的前缀不能匹配到 t_demo07x 的 key");
    }
}
