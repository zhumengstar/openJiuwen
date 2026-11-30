/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server;

import com.openjiuwen.core.common.security.UserConfig;
import com.openjiuwen.swarm.common.Config;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Swarm agent service entry point.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/app_agentserver.py} (339 LoC). The Java
 * port replaces the asyncio + argparse entry with a Spring Boot
 * application. Start-up lifecycle hooks the Python module installs
 * before any {@code jiuwenswarm.*} import are wired here:
 *
 * <ul>
 *   <li><b>Dotenv early load</b> — {@link com.openjiuwen.swarm.common.Config}
 *       reads {@code ~/.jiuwenswarm-java/config/.env} (and a
 *       {@code JIUWENSWARM_DATA_DIR}-aware override) on first access,
 *       so the dotenv contract is preserved without an explicit
 *       pre-import hook.</li>
 *   <li><b>Logging</b> — Spring Boot's {@code logback-spring.xml}
 *       drives log levels. The CLI flag {@code --logging.level.*}
 *       (or the {@code LOGGING_LEVEL_*} env var) is the operator
 *       switch; matches the Python
 *       {@code configure_log(config/logging.yaml)} path.</li>
 *   <li><b>Signal handling</b> — Spring Boot already traps
 *       {@code SIGINT} / {@code SIGTERM} and initiates a graceful
 *       {@link PreDestroy} via the SmartLifecycle chain. The
 *       JVM-shutdown hook is the operational replacement for Python's
 *       {@code loop.add_signal_handler(SIGINT, _on_signal)}.</li>
 * </ul>
 *
 * <p>The 9,148-LoC {@code agent_ws_server.py} is <b>not</b> ported
 * file-by-file. Its responsibilities (asyncio + websockets + E2A
 * framing + session routing) are implemented by the existing
 * Spring-WebSocket stack — see
 * {@code jiuwenswarm.server.e2a.E2AWireHandler},
 * {@code E2AWireConfiguration}, and
 * {@code E2ARequestDispatcher}. See
 * {@code docs/global-implementation-roadmap.md} for the remaining
 * translation contract and dependency order.
 *
 * @since 0.2.0
 */
@SpringBootApplication(exclude = {
        // agent-runtime-java 0.1.2 autoconfigurations are compiled against agent-core-java
        // 0.1.15(830) where MemoryProvider was an interface; the current core made it an
        // abstract class, so class-introspecting those configs fails at startup
        // (IncompatibleClassChangeError). JiuwenSwarm wires the AgentCore handler itself
        // (SwarmAgentConfiguration) and JiuwenCoreAgentHandler null-guards the missing
        // middleware registrar, so the memory/middleware adapters are not needed here.
        // Revisit when agent-runtime-java publishes a build aligned with the current core.
        com.openjiuwen.service.adapters.agentcore.autoconfigure.MemoryAdaptersAutoConfiguration.class,
        com.openjiuwen.service.adapters.agentcore.autoconfigure.MiddlewareAdaptersAutoConfiguration.class,
})
public class SwarmAgentApplication {

    private static final Logger LOG = LoggerFactory.getLogger(SwarmAgentApplication.class);

    private static final AtomicBoolean SHUTDOWN_HOOK_INSTALLED = new AtomicBoolean(false);

    public static void main(String[] args) {
        if (!Boolean.parseBoolean(System.getProperty("openjiuwen.example.quietLog", "false"))) {
            UserConfig.setIsSensitive(false);
        }
        SpringApplication app = new SpringApplication(SwarmAgentApplication.class);
        ConfigurableApplicationContext ctx = app.run(args);
        installShutdownHook(ctx);
    }

    /**
     * Print a startup banner with the resolved model and the
     * configured mode. Mirrors Python's
     * {@code [App] Gateway server started: ws://...} line.
     */
    @PostConstruct
    void banner() {
        try {
            String model = firstNonBlank(Config.getConfigRaw(), "models", "defaults", "0", "model_client_config", "model_name");
            LOG.info("[SwarmAgent] started; resolved model={}  mode=agent/work",
                    model == null ? "<not configured>" : model);
            // Activate the KVC application owner from config. Fail-open: any
            // problem keeps KVC disabled with zero runtime cost.
            com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheServerLifecycle.activateFromConfig();
            installTeamKvCacheBridge();
        } catch (RuntimeException ex) {
            LOG.debug("[SwarmAgent] banner skipped: {}", ex.getMessage());
        }
    }

    /**
     * Install the server-side Team KVC gate and dispatch channel so
     * {@code TeamKvCacheHooks} reaches the lifecycle bridge.
     */
    private void installTeamKvCacheBridge() {
        com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheApplicationOwner owner =
                com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheServerLifecycle.owner();
        if (owner == null) {
            return;
        }
        com.openjiuwen.swarm.agents.harness.team.TeamKvCacheGate.setEnabledSupplier(
                () -> owner.state()
                        == com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheApplicationOwner.State.ENABLED);
        com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge bridge =
                new com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge(owner);
        com.openjiuwen.swarm.agents.harness.team.TeamKvCacheHooks.setDispatcher((action, sessionId) -> {
            // Team events follow live config changes like the web session path.
            bridge.refreshFromConfig();
            if (action == com.openjiuwen.swarm.agents.harness.team.TeamKvCacheHooks.TeamKvcSignal.PREFETCH) {
                return "scheduled".equals(bridge.sessionPreparing(sessionId, sessionId, true, true));
            }
            bridge.sessionInactive(sessionId, true);
            return true;
        });
        com.openjiuwen.swarm.agents.harness.team.TeamKvCacheHooks.setMemberDispatcher(
                com.openjiuwen.swarm.server.runtime.session.kvcache.TeamMemberKvcDispatch::dispatch);
    }

    /**
     * JVM-shutdown hook. Mirrors Python's
     * {@code _run(... finally: ... logger.info("[AgentServer] stopped")}.
     * Spring Boot normally calls {@code SmartLifecycle.stop} on
     * SIGTERM, so this is the belt-and-braces path for non-Spring
     * signal handlers (e.g. {@code kill -9} on macOS signals).
     */
    @PreDestroy
    void shutdown() {
        LOG.info("[SwarmAgent] stopping");
        try {
            // Two-phase KVC shutdown: suspend first (zero remote I/O, chat
            // teardown never waits), then the bounded final close.
            com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheServerLifecycle.suspend();
            com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheServerLifecycle
                    .close().join();
        } catch (RuntimeException ex) {
            LOG.warn("[SwarmAgent] KVC shutdown failed: {}", ex.getMessage());
        }
    }

    private static void installShutdownHook(ConfigurableApplicationContext ctx) {
        if (!SHUTDOWN_HOOK_INSTALLED.compareAndSet(false, true)) {
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                if (ctx.isActive()) {
                    ctx.close();
                }
                LOG.info("[SwarmAgent] stopped");
            } catch (RuntimeException ex) {
                LOG.warn("[SwarmAgent] shutdown hook failed: {}", ex.getMessage());
            }
        }, "swarm-agent-shutdown"));
    }

    @SuppressWarnings("unchecked")
    private static String firstNonBlank(Object root, String... path) {
        Object current = root;
        for (String key : path) {
            if (!(current instanceof Map<?, ?> m)) {
                return null;
            }
            current = ((Map<String, Object>) m).get(key);
            if (current == null) {
                return null;
            }
        }
        String s = current.toString();
        return s == null || s.isBlank() ? null : s;
    }

    @SuppressWarnings("unused")
    private static String safeLower(Object o) {
        return o == null ? "" : o.toString().toLowerCase(Locale.ROOT);
    }
}
