/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.instance;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.core.Member;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Member lazy loading + active-instance caching (L2 §4.7, Python
 * {@code core/member_instance_manager.py:MemberInstanceManager}).
 *
 * <p>Optional {@code ir_path} instance caching (Python {@code cache_agent_queue}) is gated by the
 * {@code AGENT_CACHE_ENABLE} flag (system property first, then environment variable, Python
 * parity) AND the config being published (L2 §6.4); the cache itself is a bounded in-memory LRU
 * (Python uses a Redis+memory LRU served by FEAT-003 infrastructure).</p>
 *
 * <p>④-1: 泵线程（{@code StandaloneRunner.processSendMessage} 的懒加载）与调用线程
 * （{@code RunState.saveRunnerState} 的快照）会并发访问本类，故所有触碰共享状态
 * （{@code memberFactories}/{@code memberRegistrations}/{@code activeMembers}/{@code irPathCache}）
 * 的方法均以实例监视器串行化；仅读环境开关的方法不加锁。</p>
 *
 * @since 0.1.1
 */
public class MemberInstanceManager {
    /**
     * Env/property key gating {@code ir_path} instance caching (Python
     * {@code AGENT_CACHE_ENABLE_KEY}, default false).
     *
     * @since 0.1.1
     */
    public static final String AGENT_CACHE_ENABLE_KEY = "AGENT_CACHE_ENABLE";

    /**
     * Default LRU capacity mirroring a small {@code cache.max_agent_cache_num}.
     *
     * @since 0.1.1
     */
    public static final int DEFAULT_AGENT_CACHE_CAPACITY = 16;

    private static final Logger LOG = Logger.getLogger(MemberInstanceManager.class.getName());

    private final Map<String, MemberFactory> memberFactories = new LinkedHashMap<>();
    private final Map<String, MemberRegistration> memberRegistrations = new LinkedHashMap<>();
    private final Map<String, Member> activeMembers = new LinkedHashMap<>();
    private final Map<String, MemberAgent> irPathCache =
            new LinkedHashMap<>(DEFAULT_AGENT_CACHE_CAPACITY, 0.75f, true);

    /**
     * Python {@code register_member_factory} parity — registers a reusable factory under a type
     * name.
     *
     * @param memberType type name
     * @param factory factory
     * @since 0.1.1
     */
    public synchronized void registerMemberFactory(String memberType, MemberFactory factory) {
        memberFactories.put(memberType, factory);
    }

    /**
     * Python {@code register_member_type} parity — records the registration used by
     * {@link #lazyLoadMember(String)}. The factory is derived from the config when present.
     *
     * @param memberId member id
     * @param config member agent config
     * @since 0.1.1
     */
    public synchronized void registerMemberType(String memberId, AgentConfig config) {
        memberRegistrations.put(memberId, new MemberRegistration(config == null ? null : config.getFactory(),
                config));
    }

    /**
     * Registers a member type with an explicit factory overriding the config's own.
     *
     * @param memberId member id
     * @param factory factory building the agent
     * @param config member agent config
     * @since 0.1.1
     */
    public synchronized void registerMemberType(String memberId, MemberFactory factory, AgentConfig config) {
        memberRegistrations.put(memberId, new MemberRegistration(factory, config));
    }

    /**
     * Python {@code get_member_instance} parity — cached active instance, else lazy load, else
     * empty.
     *
     * @param memberId member id
     * @return member instance or empty when unregistered
     * @since 0.1.1
     */
    public synchronized Optional<Member> getMemberInstance(String memberId) {
        Member active = activeMembers.get(memberId);
        if (active != null) {
            return Optional.of(active);
        }
        if (memberRegistrations.containsKey(memberId)) {
            return Optional.of(lazyLoadMember(memberId));
        }
        return Optional.empty();
    }

    /**
     * Python {@code remove_member} parity — removes the active instance only. The registration is
     * kept so the member can be lazily reloaded afterwards (oracle
     * {@code member_instance_manager.py:51-63}).
     *
     * @param memberId member id
     * @return true when an active instance was removed
     * @since 0.1.1
     */
    public synchronized boolean removeMember(String memberId) {
        return activeMembers.remove(memberId) != null;
    }

    /**
     * Python {@code list_members} parity — active member id → member type name. Only instantiated
     * members are listed; registrations without an active instance do not appear.
     *
     * @return active member descriptions
     * @since 0.1.1
     */
    public synchronized Map<String, String> listMembers() {
        Map<String, String> members = new LinkedHashMap<>();
        activeMembers.forEach((memberId, member) -> members.put(memberId, member.getClass().getSimpleName()));
        return members;
    }

    /**
     * Python {@code get_active_members} parity.
     *
     * @return active member instances
     * @since 0.1.1
     */
    public synchronized Map<String, Member> getActiveMembers() {
        return new LinkedHashMap<>(activeMembers);
    }

    /**
     * Python {@code _lazy_load_member} parity — optionally reuses a cached agent instance by
     * {@code ir_path} (when {@code AGENT_CACHE_ENABLE} is on AND the config is published), builds
     * one via the factory otherwise, wraps it into a {@link Member} and caches it as active.
     *
     * <p>④-1: 运行于实例监视器内（自 {@link #getMemberInstance(String)} 调用时重入），直接调用
     * （子类/测试）同样受保护。</p>
     *
     * @param memberId member id
     * @return freshly loaded member
     * @since 0.1.1
     */
    protected synchronized Member lazyLoadMember(String memberId) {
        try {
            MemberRegistration registration = memberRegistrations.get(memberId);
            AgentConfig config = registration.config();
            boolean cacheEnabled = cacheEnabled() && config != null && config.isPublished();
            MemberAgent agentInstance = null;
            if (cacheEnabled) {
                synchronized (irPathCache) {
                    agentInstance = irPathCache.get(config.getIrPath());
                }
            }
            if (agentInstance == null) {
                if (registration.factory() == null) {
                    throw new BaseError(StatusCode.ERROR,
                            "Failed to load member " + memberId + ": Undefined config or member class!",
                            null, null, Map.of());
                }
                agentInstance = registration.factory().apply(config);
                if (cacheEnabled) {
                    synchronized (irPathCache) {
                        irPathCache.put(config.getIrPath(), agentInstance);
                    }
                }
            }
            Member member = new Member(memberId, agentInstance);
            activeMembers.put(memberId, member);
            return member;
        } catch (BaseError e) {
            throw e;
        } catch (RuntimeException e) {
            String message = "Failed to load member " + memberId + ": " + e.getClass().getSimpleName()
                    + ": " + e.getMessage();
            LOG.severe(message);
            throw new BaseError(StatusCode.ERROR, message, null, e, Map.of());
        }
    }

    private boolean cacheEnabled() {
        String value = System.getProperty(AGENT_CACHE_ENABLE_KEY);
        if (value == null || value.isBlank()) {
            value = System.getenv(AGENT_CACHE_ENABLE_KEY);
        }
        return "true".equalsIgnoreCase(value == null ? "false" : value.trim());
    }

    /**
     * Registration record ({@code {member_factory, config}} Python dict parity).
     *
     * @param factory agent factory, may be null
     * @param config member agent config
     * @since 0.1.1
     */
    private record MemberRegistration(Function<AgentConfig, MemberAgent> factory, AgentConfig config) {}

    /**
     * Exposed for tests — currently cached {@code ir_path} keys.
     *
     * @return cached ir paths
     * @since 0.1.1
     */
    public Set<String> cachedIrPaths() {
        synchronized (irPathCache) {
            return new LinkedHashSet<>(irPathCache.keySet());
        }
    }
}
