/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * SessionManager — 会话管理（框架方案 §9.4 / 统一网关）。
 * 
 * <p>会话创建/恢复/过期，会话级短期记忆，跨 Agent 上下文共享。
 * 
 * <p>场景 B（单用户串行多 Agent）：一次会话中所有 Agent 的输出写入同一个 session context，
 * 后续 Agent 通过 SessionContext.getPreviousAgentOutput() 读取。
 * 
 * <h2>数据规范（MySQL 持久化 / Redis 缓存）</h2>
 * <pre>
 * -- 会话元数据表（MySQL，长期持久化；Redis 作 L1 缓存 + TTL）
 * CREATE TABLE sessions (
 *   session_id   VARCHAR(128) PRIMARY KEY,
 *   user_id      VARCHAR(128) NOT NULL,
 *   role         VARCHAR(64),
 *   created_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   last_active  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 *   INDEX idx_user (user_id)
 * ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
 * 
 * -- 会话上下文（key-value，跨 Agent 共享字段如 previous_agent_output）
 * CREATE TABLE session_context (
 *   id          BIGINT AUTO_INCREMENT PRIMARY KEY,
 *   session_id  VARCHAR(128) NOT NULL,
 *   field_name  VARCHAR(128) NOT NULL,
 *   field_value TEXT,
 *   INDEX idx_session (session_id),
 *   FOREIGN KEY (session_id) REFERENCES sessions(session_id) ON DELETE CASCADE
 * ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
 * </pre>
 * Redis：session:{sessionId} → Hash（userId/role/context 字段），TTL 30 分钟，读时刷新。
 * 
 * <p><b>已接 L2（2026-10-12）</b>：L1 = 下面的内存 map（热路径），L2 = {@link SessionStore}
 * （{@link RedisSessionStore}，Redis TTL 30 分钟 + 读时刷新）。L1 未命中 → 读 L2 并回填 L1，
 * 于是 **lead 重启不再丢会话上下文**——丢的是「用户传的模板/材料附件引用」（{@code doc:*}，
 * 丢了 {@code read_template} 报「未上传模板文件」，用户以为上传失败要重传）与
 * {@code __interrupt_endpoint}（丢了 HITL {@code resume} 报「无待确认的中断」）。
 * 
 * <p>Redis 不可用时 {@code store == null}，行为**与改造前逐字一致**（纯内存）。
 * 写路径全部经 {@code setContext}/{@code removeContext}，L1 与 L2 同步更新，L1 命中即为权威。
 * 
 * <p>注意 {@code previous_agent_output} 也一并持久化（口径统一：context 就是短期记忆，整份落 L2），
 * 体积由 TTL 兜住；它与 {@code OrchestratorController.resolvePreviousReport} 的「从 conversation
 * 拼装」DB 兜底是互补关系，后者覆盖「L2 也过期了」的历史会话场景。
 *
 * @since v1.0.0
 */
@Component
public class SessionManager {
    /** 会话 TTL（分钟）：L2 的 Redis TTL 与 L1 的内存清扫共用这个口径。 */
    public static final long SESSION_TTL_MINUTES = 30L;
    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);

    /** L1：进程内热层。 */
    private final ConcurrentMap<String, SessionData> sessions = new ConcurrentHashMap<>();

    /** L2：跨重启层；{@code null} = Redis 不可用（降级为纯内存，行为与改造前一致）。 */
    private final SessionStore store;

    public SessionManager() {
        this(RedisSessionStore.fromEnv().orElse(null));
    }

    /**
     * 测试注入（{@code null} = 纯内存）。 
     *
     * @param store 存储。
     */
    SessionManager(SessionStore store) {
        this.store = store;
        log.info("SessionManager init: L2={}", store == null ? "none (memory-only)" : store.getClass().getSimpleName());
    }

    /**
     * 创建会话。 
     *
     * @param userId 用户ID。
     * @param role 岗位。
     * @return 返回创建会话的结果。
     */
    public String createSession(String userId, String role) {
        String sessionId = "sess_" + UUID.randomUUID();
        sessions.put(sessionId, new SessionData(userId, role));
        if (store != null) {
            store.ensure(sessionId, userId, role);
        }
        return sessionId;
    }

    /**
     * 确保会话存在（用指定 id，conversationId 复用为 sessionId 时用）。
     * <p>已存在则保留原会话（不覆盖 userId/role）；不存在则用传入 id 创建。
     * <p>用户侧前端把 conversationId 作为 sessionId 传入 chat，本方法保证跨 Agent 上下文
     * 字段（previous_agent_output/uploadedDocuments/__interrupt_endpoint）挂在同一 id 下，
     * 与持久化的 conversation 共享 key。
     *
     * @param sessionId 指定会话 id（为空则回退到随机生成）
     * @param userId 用户ID。
     * @param role 岗位。
     * @return 实际使用的会话 id
     */
    public String ensureSession(String sessionId, String userId, String role) {
        if (sessionId != null && !sessionId.isBlank()) {
            sessions.putIfAbsent(sessionId, new SessionData(userId, role));
            if (store != null) {
                store.ensure(sessionId, userId, role);
            }
            return sessionId;
        }
        return createSession(userId, role);
    }

    /**
     * 恢复会话（验证存在）。L1 未命中时查 L2——重启后仍能认出来。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    public boolean sessionExists(String sessionId) {
        if (sessions.containsKey(sessionId)) {
            return true;
        }
        return store != null && store.exists(sessionId);
    }

    /**
     * 写入会话上下文字段（供 Agent 读取）。
     *  <p>会话不存在则**静默丢弃**（原有语义不变：调用方须先 {@code ensureSession}；
     *  /api/upload 的注释记的就是踩过这个坑）。会话只在 L2 时会被 {@link #hydrate} 拉回 L1，写入照常生效。
     *  <p>⚠ 丢弃时**不写 L2**：否则 L2 里凭空多出一个「只有上下文字段、没有存在标记」的会话，
     *  下次 {@link #hydrate} 又会把它捞回来，等于绕过「须先 ensureSession」这条约定
     *  （{@code sessionExists} 还会莫名其妙变 true）。 
     *
     * @param sessionId 会话ID。
     * @param field 字段。
     * @param value 值。
     */
    public void setContext(String sessionId, String field, String value) {
        Optional<SessionData> sOpt = hydrate(sessionId);
        if (sOpt.isEmpty()) {
            return;
        }
        SessionData s = sOpt.get();
        s.context.put(field, value);
        s.lastActiveAt = System.currentTimeMillis();
        if (store != null) {
            store.put(sessionId, field, value);
        }
    }

    /**
     * 读取会话上下文字段。L1 未命中 → 从 L2 回填。 
     *
     * @param sessionId 会话ID。
     * @param field 字段。
     * @return 返回上下文。
     */
    public Optional<Object> getContext(String sessionId, String field) {
        Optional<SessionData> s = hydrate(sessionId);
        if (s.isEmpty()) {
            return Optional.empty();
        }
        s.get().lastActiveAt = System.currentTimeMillis(); // 读时刷新（对齐 Redis refreshOnRead）
        return Optional.ofNullable(s.get().context.get(field));
    }

    /**
     * 删除会话上下文字段（一次性消费语义）。
     *  <p>用于 ivr_prewrite_brief 等启动配置：buildSendMessage 读取并注入后立即移除，
     *  保证只对首条携带该配置的消息生效，避免配置残留导致后续消息误用。 
     *
     * @param sessionId 会话ID。
     * @param field 字段。
     */
    public void removeContext(String sessionId, String field) {
        Optional<SessionData> s = hydrate(sessionId);
        if (s.isEmpty()) {
            return;
        }
        s.get().context.remove(field);
        s.get().lastActiveAt = System.currentTimeMillis();
        if (store != null) {
            store.remove(sessionId, field);
        }
    }

    /**
     * 过期会话（L1 + L2 都清）。 
     *
     * @param sessionId 会话ID。
     */
    public void expire(String sessionId) {
        sessions.remove(sessionId);
        if (store != null) {
            store.delete(sessionId);
        }
    }

    /**
     * 列出会话中已上传文档引用（key 以 "doc:" 开头，value 是文件名）。
     *  供 OrchestratorController 构造 A2A context.uploadedDocuments 用。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    public java.util.List<Map<String, String>> listDocRefs(String sessionId) {
        java.util.List<Map<String, String>> docs = new java.util.ArrayList<>();
        Optional<SessionData> s = hydrate(sessionId);
        if (s.isEmpty()) {
            return docs;
        }
        for (Map.Entry<String, String> e : s.get().context.entrySet()) {
            if (e.getKey().startsWith("doc:")) {
                String ref = e.getKey().substring(4); // 去掉 "doc:" 前缀
                docs.add(Map.of("name", e.getValue(), "ref", ref));
            }
        }
        return docs;
    }

    /**
     * 会话最后活跃时间（ms，供 TTL 清理用）。L2 里的会话 L1 回填后即有值。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    public long getLastActiveAt(String sessionId) {
        SessionData s = sessions.get(sessionId);
        return s == null ? 0 : s.lastActiveAt;
    }

    /**
     * L1 未命中时从 L2 回填（**唯一**的跨层读取入口）。
     * 
     * <p>回填后 L1 即为权威：写路径（{@code setContext}/{@code removeContext}）都同步维护 L1，
     * 所以只要 L1 有该会话，就不必再查 L2。
     *
     * @param sessionId 会话ID。
     * @return L1 里的会话；L1/L2 都没有 → {@link Optional#empty()}
     */
    private Optional<SessionData> hydrate(String sessionId) {
        SessionData s = sessions.get(sessionId);
        if (s != null) {
            return Optional.of(s);
        }
        if (store == null) {
            return Optional.empty();
        }
        Map<String, String> all = store.all(sessionId);
        if (all.isEmpty()) {
            return Optional.empty();
        }
        SessionData fresh = new SessionData(all.get(RedisSessionStore.META_USER),
            all.get(RedisSessionStore.META_ROLE));
        for (Map.Entry<String, String> e : all.entrySet()) {
            String k = e.getKey();
            if (RedisSessionStore.META_MARK.equals(k) || RedisSessionStore.META_USER.equals(k)
                || RedisSessionStore.META_ROLE.equals(k)) {
                continue;
            }
            fresh.context.put(k, e.getValue());
        }
        sessions.put(sessionId, fresh);
        log.info("session context backfilled from L2: session={}, fieldCount={}", sessionId, fresh.context.size());
        return Optional.of(fresh);
    }

    /**
     * L1 清扫：剔除空闲超过 {@link #SESSION_TTL_MINUTES} 的会话。
     *
     * <p><b>存量缺陷修补</b>：改造前 {@code expire} 全仓无人调用，{@code sessions} 是**无界增长**的
     * （每个会话的 context 永久驻留，含 {@code previous_agent_output} 的报告全文）。
     *
     * <p><b>只在 L2 可用时清扫</b>——有 L2 兜底，L1 剔除后还能回填；Redis 不可用时保持原样
     * （宁可不修这个泄漏，也不能把「重启才丢」变成「空闲 30 分钟就丢」）。
     */
    @Scheduled(fixedDelay = 5 * 60_000L)
    void sweepIdleL1() {
        if (store == null) {
            return;
        }
        long deadline = System.currentTimeMillis() - SESSION_TTL_MINUTES * 60_000L;
        int removed = 0;
        for (Map.Entry<String, SessionData> e : sessions.entrySet()) {
            if (e.getValue().lastActiveAt < deadline && sessions.remove(e.getKey(), e.getValue())) {
                removed++;
            }
        }
        if (removed > 0) {
            log.info("L1 sweep: removed {} sessions idle over {} minutes (still backfillable from L2)",
                    SESSION_TTL_MINUTES, removed);
        }
    }

    private static class SessionData {
        final String userId;
        final String role;
        final ConcurrentMap<String, String> context = new ConcurrentHashMap<>();
        volatile long lastActiveAt = System.currentTimeMillis();

        SessionData(String userId, String role) {
            this.userId = userId;
            this.role = role;
        }
    }
}
