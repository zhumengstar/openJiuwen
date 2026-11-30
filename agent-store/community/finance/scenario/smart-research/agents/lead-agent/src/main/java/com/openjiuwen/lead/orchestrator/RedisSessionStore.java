/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link SessionStore} 的 Redis 实现（Jedis 连接池）。
 * 
 * <p><b>为什么用 Redis 而不是 MySQL</b>（选型记录，2026-10-12）：会话上下文是**30 分钟生命周期的
 * 短期记忆**，不是业务数据——语义上就是缓存。Redis 自带 TTL（顺带修掉「{@code sessions} 无界增长、
 * 没人调 expire」这个存量缺陷），且不打 MySQL 主库（Hikari 只有 10 连接，本来就是闸门瓶颈；
 * {@code previous_agent_output} 是报告全文，每次写一次 DB 往返不划算）。基建也全是现成的：
 * Jedis 7.0.0 已由 agent-core 带进 lead 的 classpath，{@code checkpointer-redis} 已在跑，
 * 同款范式见 {@code lead.config.CheckpointerConfig}。
 * 
 * <p><b>为什么不复用 agent-core 的 {@code extensions.store.kv.RedisStore}</b>：那个类是「反射包住任意
 * redis 客户端对象」的通用壳，{@code RedisKVStoreProvider} 造的是**单个 Jedis 连接**（非池化、非线程安全），
 * 而 {@code SessionManager} 是 Spring 单例、会被并发调用。此处直接用 {@link JedisPool} 保证线程安全，
 * 且我们的面很小（6 个操作），手写比逆向反射配置更可控。
 * 
 * <p><b>key 布局</b>：{@code lead:sctx:{sessionId}:{field}}。前缀与 agent-core checkpointer 的 key 空间
 * （走 {@code TenantKVStoreKeyResolver}）区分开，不撞。{@code sessionId} 后紧跟冒号，所以
 * {@code t_demo07} 与 {@code t_demo07x} 不会互相匹配。
 * 
 * <p><b>降级</b>：{@link #fromEnv()} 连不上/解析失败 → 返回 {@link Optional#empty()}，{@code SessionManager} 退化为
 * 纯内存（与今天行为一致，不阻塞启动）；运行期单次操作失败 → 记 warn + 当次操作退化为无操作，
 * **不把异常抛给 chat/upload 热路径**。
 *
 * @since v1.0.0
 */
public class RedisSessionStore implements SessionStore {
    /** key 前缀（与 agent-core checkpointer 的 key 空间区分）。 */
    static final String KEY_PREFIX = "lead:sctx:";

    /** 存在标记（{@code ensure} 必写）——{@code exists} 查它，避免为判存在做前缀扫描。 */
    static final String META_MARK = "__meta__";
    static final String META_USER = "__user__";
    static final String META_ROLE = "__role__";

    /** TTL（秒）：与 {@link SessionManager#SESSION_TTL_MINUTES} 同源。 */
    static final int TTL_SECONDS = (int) (SessionManager.SESSION_TTL_MINUTES * 60);
    private static final Logger log = LoggerFactory.getLogger(RedisSessionStore.class);

    private final JedisPool pool;

    RedisSessionStore(JedisPool pool) {
        this.pool = pool;
    }

    /**
     * 从 {@code REDIS_URL} 构造（缺省 {@code redis://localhost:6379}，与 {@code CheckpointerConfig} 同源）。
     *
     * @return 可用的 store；连不上 → {@link Optional#empty()}（调用方降级为纯内存）
     */
    public static Optional<SessionStore> fromEnv() {
        String url = System.getenv("REDIS_URL");
        if (url == null || url.isBlank()) {
            url = "redis://localhost:6379";
        }
        Endpoint ep = parse(url);
        try {
            JedisPoolConfig conf = new JedisPoolConfig();
            conf.setMaxTotal(8);
            conf.setMaxIdle(4);
            // ⚠ 无凭证时必须走「不带凭证」的构造：Jedis 的 (…, user, password) 重载一旦收到**空串**
            // 就会真的发 `AUTH ""` → WRONGPASS → 整个 L2 静默降级成纯内存（2026-10-12 真 Redis 实测抓到）。
            JedisPool pool = (ep.user == null && ep.password == null)
                ? new JedisPool(conf, ep.host, ep.port)
                : new JedisPool(new HostAndPort(ep.host, ep.port),
                    DefaultJedisClientConfig.builder().user(ep.user).password(ep.password).build());
            try (Jedis j = pool.getResource()) {
                j.ping();   // 启动即验连；失败走下面 catch → 降级
            }
            log.info("session context L2 connected to Redis ({}), TTL={}s", ep.masked(), TTL_SECONDS);
            return Optional.of(new RedisSessionStore(pool));
        } catch (JedisException e) {
            log.error("session context L2 Redis connect failed ({}), fallback to memory-only "
                    + "-- lead restart still loses session context: {}",
                ep.masked(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * {@code redis://[user][:password]@host[:port][/db]} → 连接参数；空串凭证归一为 {@code null}。 
     *
     * @param url URL。
     * @return 返回解析的结果。
     */
    static Endpoint parse(String url) {
        String rest = url;
        int scheme = rest.indexOf("://");
        if (scheme >= 0) {
            rest = rest.substring(scheme + 3);
        }
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            rest = rest.substring(0, slash); // 丢掉 /db（JedisPool 默认 db 0）
        }
        String user = null;
        String password = null;
        int at = rest.lastIndexOf('@');
        if (at >= 0) {
            String cred = rest.substring(0, at);
            rest = rest.substring(at + 1);
            int colon = cred.indexOf(':');
            if (colon >= 0) {
                user = cred.substring(0, colon);
                password = cred.substring(colon + 1);
            } else {
                password = cred;
            }
            // 空串 = 没给（Jedis 收到空串会真发 AUTH ""，见 fromEnv 注释）
            if (user != null && user.isBlank()) {
                user = null;
            }
            if (password != null && password.isBlank()) {
                password = null;
            }
        }
        int port = 6379;
        int colon = rest.lastIndexOf(':');
        String host = rest;
        if (colon >= 0) {
            host = rest.substring(0, colon);
            try {
                port = Integer.parseInt(rest.substring(colon + 1));
            } catch (NumberFormatException ignored) {
                port = 6379;
            }
        }
        if (host.isBlank()) {
            host = "localhost";
        }
        return new Endpoint(host, port, user, password);
    }

    /** 连接参数（密码不落日志）。 */
    static final class Endpoint {
        final String host;
        final int port;
        final String user;
        final String password;

        Endpoint(String host, int port, String user, String cred) {
            this.host = host;
            this.port = port;
            this.user = user;
            this.password = cred;
        }

        String masked() {
            return host + ":" + port + (password == null ? "" : "（带密码）");
        }
    }

    static String key(String sessionId, String field) {
        return KEY_PREFIX + sessionId + ":" + field;
    }

    static String keyPrefix(String sessionId) {
        return KEY_PREFIX + sessionId + ":";
    }

    @Override
    public void ensure(String sessionId, String userId, String role) {
        try (Jedis j = pool.getResource()) {
            j.setex(key(sessionId, META_MARK), TTL_SECONDS, "1");
            if (userId != null) {
                j.setex(key(sessionId, META_USER), TTL_SECONDS, userId);
            }
            if (role != null) {
                j.setex(key(sessionId, META_ROLE), TTL_SECONDS, role);
            }
        } catch (JedisException e) {
            log.warn("session L2 ensure failed (fallback to memory): session={}, err={}", sessionId, e.getMessage());
        }
    }

    @Override
    public boolean exists(String sessionId) {
        try (Jedis j = pool.getResource()) {
            return j.exists(key(sessionId, META_MARK));
        } catch (JedisException e) {
            log.warn("session L2 exists failed: session={}, err={}", sessionId, e.getMessage());
            return false;
        }
    }

    @Override
    public void put(String sessionId, String field, String value) {
        if (value == null) {
            // Redis 不接受 null；「置空」在语义上等于删除（对齐 SessionManager 里 __interrupt_endpoint 被置 null 的用法）
            remove(sessionId, field);
            return;
        }
        try (Jedis j = pool.getResource()) {
            j.setex(key(sessionId, field), TTL_SECONDS, value);
        } catch (JedisException e) {
            log.warn("session L2 write failed (fallback to memory): session={}, field={}, err={}",
                sessionId, field, e.getMessage());
        }
    }

    @Override
    public String get(String sessionId, String field) {
        try (Jedis j = pool.getResource()) {
            String k = key(sessionId, field);
            String v = j.get(k);
            if (v != null) {
                j.expire(k, TTL_SECONDS);   // 读时刷新（对齐类注释里的 refreshOnRead）
            }
            return v;
        } catch (JedisException e) {
            log.warn("session L2 read failed: session={}, field={}, err={}", sessionId, field, e.getMessage());
            // G.MET.06 豁免：SessionStore#get 为 agent-core 外部 SPI（返回 String），null = 未命中
            return null;
        }
    }

    @Override
    public Map<String, String> all(String sessionId) {
        Map<String, String> out = new LinkedHashMap<>();
        String prefix = keyPrefix(sessionId);
        try (Jedis j = pool.getResource()) {
            List<String> keys = new ArrayList<>();
            String cursor = ScanParams.SCAN_POINTER_START;
            ScanParams params = new ScanParams().match(prefix + "*").count(200);
            do {
                ScanResult<String> res = j.scan(cursor, params);
                keys.addAll(res.getResult());
                cursor = res.getCursor();
            } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
            if (keys.isEmpty()) {
                return out;
            }
            for (String k : keys) {
                String v = j.get(k);
                if (v != null) {
                    out.put(k.substring(prefix.length()), v);
                }
            }
        } catch (JedisException e) {
            log.warn("session L2 list failed: session={}, err={}", sessionId, e.getMessage());
        }
        return out;
    }

    @Override
    public void remove(String sessionId, String field) {
        try (Jedis j = pool.getResource()) {
            j.del(key(sessionId, field));
        } catch (JedisException e) {
            log.warn("session L2 delete failed: session={}, field={}, err={}", sessionId, field, e.getMessage());
        }
    }

    @Override
    public void delete(String sessionId) {
        try (Jedis j = pool.getResource()) {
            String prefix = keyPrefix(sessionId);
            String cursor = ScanParams.SCAN_POINTER_START;
            ScanParams params = new ScanParams().match(prefix + "*").count(200);
            do {
                ScanResult<String> res = j.scan(cursor, params);
                for (String k : res.getResult()) {
                    j.del(k);
                }
                cursor = res.getCursor();
            } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
        } catch (JedisException e) {
            log.warn("session L2 clear failed: session={}, err={}", sessionId, e.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            pool.close();
        } catch (JedisException ignored) {
            // 关闭失败不影响退出
        }
    }
}
