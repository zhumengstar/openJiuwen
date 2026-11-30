/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import javax.sql.DataSource;

/**
 * session_memory 读写仓储（FEAT-069 §3.3/§4.4）——执行引擎压缩摘要
 * upsert 主写；自写自读（任务发起时现读，不缓存）。
 *
 * <p>每会话一行（session_id UNIQUE），后写覆盖。列结构按 TS 001 迁移
 * parity（id/session_id/content/token_count/last_token_position/
 * created_at/updated_at）——该表无 tenant_id 列（TS 039 未覆盖），L2 §3.3
 * 签名中的 tenantId 落键与 §5.1「不改列」冲突，按 parity 不落列（出入已
 * 登记）。</p>
 *
 * <p>单调守卫（L2 §3.3 v3）：updated_at 绑定入队时间戳 enqueuedAt（chunk
 * 消费时刻）而非写库时刻，谓词 {@code WHERE session_memory.updated_at <=
 * EXCLUDED.updated_at}。进程内写序由单队列 FIFO＋原位重试结构性保证，
 * 守卫防的是两个队列结构防不住的场景——①跨主体交叠：DA 运维直改后
 * updated_at=now() 新于滞留 agent 写的入队时刻，谓词拒绝、纠错不被覆盖；
 * ②跨 writer 重启：队列保序只活在进程生命周期内，谓词在数据库内、崩溃
 * 重启后仍成立（多实例化时唯一预先兼容的排序部件）。TS 原版无守卫
 * （updated_at=now()），靠 single-flight 提取防乱序——守卫是 L2 裁定的
 * 增强面，覆盖 TS 防不住的跨主体与跨重启交叠。</p>
 *
 * @since 0.1.4
 */
public class DaSessionMemoryRepo {
    /** upsert SQL（PG 方言 ON CONFLICT DO UPDATE＋守卫谓词——H2 不承载，
     * 测试经形状契约断言守卫不失效：updated_at 绑入队时刻参数、禁 now()）。 */
    static final String UPSERT_SQL = "INSERT INTO session_memory (id, session_id, content, "
            + "token_count, updated_at) VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT (session_id) DO UPDATE SET content = EXCLUDED.content, "
            + "token_count = EXCLUDED.token_count, updated_at = EXCLUDED.updated_at "
            + "WHERE session_memory.updated_at <= EXCLUDED.updated_at";

    private final JdbcTemplate jdbc;

    /**
     * 构造仓储。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaSessionMemoryRepo(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * 会话记忆 upsert（ON CONFLICT 后写覆盖＋单调守卫——滞留旧写不覆盖
     * 新摘要与运维直改）。
     *
     * @param sessionId 会话 id
     * @param content 摘要内容（TEXT 列——NUL 字节须在上游消毒）
     * @param tokenCount token 计数（可空）
     * @param enqueuedAt 入队时刻（单调守卫的时间轴——不得传写库时刻 now()）
     */
    public void upsert(final String sessionId, final String content, final Integer tokenCount,
            final Instant enqueuedAt) {
        jdbc.update(UPSERT_SQL,
                UUID.randomUUID().toString(), sessionId, content, tokenCount,
                Timestamp.from(enqueuedAt));
    }

    /**
     * 删除更新时间早于截止的行（保留期自洁用）。
     *
     * @param cutoff 截止时刻
     * @return 删除行数
     */
    public int deleteOlderThan(final Instant cutoff) {
        return jdbc.update("DELETE FROM session_memory WHERE updated_at < ?", Timestamp.from(cutoff));
    }
}
