/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ChatCommand;
import com.wealthpilot.agent.registry.McpRegistry;
import com.wealthpilot.agent.registry.ModelRegistry;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.Message;
import com.wealthpilot.domain.repository.MessageRepository;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * per-session DeepAgent 运行时（移植 Python backend/app/agent/runtime.py 的 AgentRuntime）。
 *
 * <p>缓存：Caffeine {@code Cache<sessionId, DeepAgent>}（maximumSize / expireAfterAccess 由
 * WealthpilotProperties.Agent 提供；removalListener 移交 closeExecutor 异步静默 shutdown/close，
 * 在飞流结束后才关）。同一 sessionId 复用 agent 保留 L1 会话记忆（conversation_id），
 * 会话删除/热更新时 invalidate。</p>
 *
 * <p>chat() 返回冷流：订阅时先 mcpRegistry.ensureRegistered(false)（带失败熔断，且在缓存
 * 临界区之外——对齐 Python get_pair 不因 MCP 故障阻塞会话构建），再在 buildLock 下建 agent，
 * 每轮 new AgentSessionApi，agent.stream 泵送 chunk 经 AgentEventMapper 转 AgentEvent，
 * subscribeOn(agentStreamScheduler) 让阻塞迭代跑在专用线程。onCancel → requestAbort()
 * （轮粒度生效）+ stop 标志置位（G.CON.10 禁 interrupt：静默期阻塞在 hasNext() 的泵线程
 * 由 SDK 流完成/模型超时解除阻塞后于轮边界退出并释放池线程）；
 * 不注册 onDispose——Reactor 3.6.5 字节码实证 BaseSink.complete() → disposeResource(false)
 * 无条件触发 onDispose，正常完成也会 abort 缓存共享的 agent，会误杀同会话并发第二轮。</p>
 *
 * <p>缓存移除（驱逐/删除/热更新）：removalListener 把 shutdown/close 移交独立守护线程
 * closeExecutor 异步执行（调用线程零阻塞），且对仍有在飞流的 agent 延迟到流结束后再关
 * ——对齐 Python drop_agent/drop_all_agents 只解除引用、不打断在途对话（runtime.py:248/321）；
 * SDK shutdown() → TaskScheduler.stop() 会 interrupt 在跑任务线程并 awaitTermination(5s)+join
 * （字节码实证），绝不能在 Tomcat/管理/缓存维护线程上内联执行。</p>
 *
 * <p><b>架构前提（Phase 3 spike 实证）</b>：DeepAgentConfig 必须
 * {@code .enableTaskLoop(true)}，否则 SDK 的 stream() 不按 task-loop 逐轮驱动（0.1.14 完全不
 * 调用模型只吐裸信封；0.1.15 退化为单轮 streamInvokeOnce）。</p>
 *
 * @since 0.1.0
 */
@Slf4j
public class DeepAgentRuntime implements AgentRuntime {
    private final ModelRegistry modelRegistry;
    private final McpRegistry mcpRegistry;
    private final SystemPromptBuilder systemPromptBuilder;
    private final AgentEventMapper agentEventMapper;
    private final AgentStreamFactory agentStreamFactory;
    private final WealthpilotProperties properties;
    private final MessageRepository messageRepository;
    private final Scheduler agentStreamScheduler;

    /**
     * sessionId → 复用的 DeepAgent（保留 L1 会话记忆）
     */
    private final Cache<String, DeepAgent> agents;

    /**
     * 串行化 agent 构建（同键单飞由 Caffeine get(key,fn) 保证；MCP 注册已移出此临界区，见 pump）
     */
    private final ReentrantLock buildLock = new ReentrantLock();

    /**
     * agent → 在飞流计数：缓存移除时延迟 shutdown/close，不打断在途对话（Python drop 语义）
     */
    private final Map<DeepAgent, AtomicInteger> inFlightStreams = new ConcurrentHashMap<>();

    /** 移除回调的异步执行线程（单守护线程）：shutdown/close 含 awaitTermination/join，最长 ~10s/agent，
     */
    private final ScheduledExecutorService closeExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                // G.CON.12：禁裸 new Thread——defaultThreadFactory 生产线程后重命名/置 daemon
                Thread t = Executors.defaultThreadFactory().newThread(r);
                t.setName("deep-agent-closer");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, e) ->
                        log.warn("deep-agent-closer 线程异常退出", e));
                return t;
            });

    /**
     * 在飞流未结束时延迟关闭的重试间隔（包级可写：测试缩短等待）
     */
    long deferredCloseDelayMillis = 5_000L;

    /**
     * 延迟关闭重试上限（5s×240=20min），防在飞计数泄漏导致永不关闭
     */
    private static final int MAX_DEFERRED_CLOSE_ATTEMPTS = 240;

    public DeepAgentRuntime(ModelRegistry modelRegistry,
                            McpRegistry mcpRegistry,
                            SystemPromptBuilder systemPromptBuilder,
                            AgentEventMapper agentEventMapper,
                            AgentStreamFactory agentStreamFactory,
                            WealthpilotProperties properties,
                            MessageRepository messageRepository,
                            Scheduler agentStreamScheduler) {
        this.modelRegistry = modelRegistry;
        this.mcpRegistry = mcpRegistry;
        this.systemPromptBuilder = systemPromptBuilder;
        this.agentEventMapper = agentEventMapper;
        this.agentStreamFactory = agentStreamFactory;
        this.properties = properties;
        this.messageRepository = messageRepository;
        this.agentStreamScheduler = agentStreamScheduler;

        WealthpilotProperties.Agent agentProps = properties.getAgent();
        this.agents = Caffeine.newBuilder()
                .maximumSize(agentProps.getAgentCacheMaxSize())
                .expireAfterAccess(Duration.ofHours(agentProps.getAgentCacheIdleHours()))

                // 移除回调同步派发（Runnable::run），但 listener 体内只做一次 closeExecutor
                // 移交立即返回：触发缓存变更的调用线程零阻塞（发现4/8）
                .executor(Runnable::run)
                .removalListener((String key, DeepAgent agent, RemovalCause cause) -> onAgentRemoved(key, agent))
                .build();
    }

    /**
     * chat.
     *
     * @param cmd cmd
     * @return result
     */
    @Override
    public Flux<AgentEvent> chat(ChatCommand cmd) {
        if (cmd == null || cmd.sessionId() == null || cmd.sessionId().isBlank()) {
            return Flux.error(new IllegalArgumentException("ChatCommand with sessionId is required"));
        }
        return Flux.<AgentEvent>create(sink -> pump(cmd, sink), FluxSink.OverflowStrategy.BUFFER)
                .subscribeOn(agentStreamScheduler);
    }

    /**
     * 泵送循环：建 agent → 每轮 new Session → stream → map → sink.next；stop 标志/异常退出。
     *
     * @param cmd cmd
     * @param sink sink
     */
    private void pump(ChatCommand cmd, FluxSink<AgentEvent> sink) {
        AtomicBoolean stop = new AtomicBoolean(false);
        DeepAgent agent;
        try {
            // MCP 注册移出缓存临界区（发现5）：ensureRegistered 内含最长 30s/台的网络 join，
            // 不能持 Caffeine hash-bin 锁 + buildLock 执行（MCP 不可达时车队式阻塞 → 池耗尽 503）。
            // 非 force：注册失败进入冷却窗口后直接跳过，按当前快照构建（对齐 Python get_pair
            // 不做注册；SDK streamInternal → ensureInitialized → registerPendingMcps 还会自行补注册）。
            mcpRegistry.ensureRegistered(false);

            // Caffeine get(key,fn) 原子计算：同一 sessionId 只建一次
            agent = agents.get(cmd.sessionId(), key -> buildAgent(cmd));
        } catch (Throwable t) {
            sink.error(t);
            return;
        }

        // 在飞流登记：缓存移除时 closeExecutor 据此延迟 shutdown/close（Python drop 不打断在途对话）。
        // compute 原子执行，防「A 轮结束 remove 与 B 轮登记」交错产生孤儿计数（B 流失跟踪）
        inFlightStreams.compute(agent, (k, v) -> {
            AtomicInteger counter = (v == null) ? new AtomicInteger() : v;
            counter.incrementAndGet();
            return counter;
        });

        // 客户端断连/取消 → requestAbort（SDK 仅轮边界生效）+ 置 stop 标志（G.CON.10 禁
        // interrupt：不主动打断阻塞中的 hasNext()，见 abort() 注释）。
        // 不注册 onDispose（发现6）：Reactor 正常完成也触发 onDispose，会对缓存共享 agent
        // 误置 aborted 标志，杀死同会话并发的第二轮流。
        sink.onCancel(() -> abort(stop, agent));
        try {
            // SDK 0.1.15：DeepAgentSession 已删除，顶层会话用具体类 AgentSessionApi
            //（构造 (sessionId, env, card) 与 0.1.14 DeepAgentSession 一一对应）
            AgentSessionApi session =
                    new AgentSessionApi("wp_" + cmd.sessionId(), Map.of(), agent.getCard());
            Map<String, Object> inputs = new LinkedHashMap<>();
            inputs.put("query", resolveQuery(cmd));
            inputs.put("conversation_id", cmd.sessionId());
            inputs.put("user_id", "customer-" + cmd.customerId());

            Iterator<Object> it = agent.stream(inputs, session, List.of(StreamMode.OUTPUT));
            while (!stop.get() && it.hasNext()) {
                Object chunk = it.next();
                agentEventMapper.map(chunk).ifPresent(sink::next);
            }
            sink.complete();
        } catch (Throwable t) {
            if (stop.get()) {
                // 取消路径：abort 后 SDK 在边界完成流/抛出属预期，sink 已取消（error 为 no-op）
                log.debug("DeepAgentRuntime chat for session {} aborted: {}", cmd.sessionId(), t.toString());
            } else {
                log.error("DeepAgentRuntime chat failed for session {}", cmd.sessionId(), t);
            }
            sink.error(t);
        } finally {
            // 清除残留中断标志，避免污染池化线程的下一个任务（SDK 侧 shutdown 仍会 interrupt 其任务线程）
            Thread.interrupted();
            inFlightStreams.compute(agent, (k, v) ->
                    (v == null || v.decrementAndGet() <= 0) ? null : v);
        }
    }

    private void abort(AtomicBoolean stop, DeepAgent agent) {
        stop.set(true);
        try {
            agent.requestAbort();
        } catch (RuntimeException e) {
            log.debug("requestAbort failed (ignored): {}", e.toString());
        }
        // G.CON.10：不得调用 Thread.interrupt()——取消语义收敛为「标志位协作」：
        // requestAbort 只在轮边界生效（SDK 字节码：LoopCoordinator 仅置 aborted 标志，无 interrupt；
        // abort(sessionId) 也只是 requestAbort+置位）。静默期阻塞在 hasNext() 队列 take() 的泵线程
        // 无法被我们主动解除阻塞，由 SDK 流完成/模型超时（client timeout 上界）解除后，
        // while (!stop) 边界即退出并释放 agent-sse 池线程；期间 sink 已取消，迟到 chunk 直接丢弃。
    }

    /**
     * buildLock 下建 agent（MCP 注册已在 pump 里、缓存临界区之外完成——见 pump 注释/发现5）。
     *
     * @param cmd cmd
     * @return result
     */
    private DeepAgent buildAgent(ChatCommand cmd) {
        buildLock.lock();
        try {
            WealthpilotProperties.Agent agentProps = properties.getAgent();
            DeepAgentConfig config = DeepAgentConfig.builder()
                    .model(modelRegistry.main())
                    .systemPrompt(systemPromptBuilder.build(
                            cmd.customerId(), cmd.customerName(), cmd.sessionId()))
                    .mcps(mcpRegistry.configs())

                    // 技能目录：skillDirectories 与 skills 两键等效（spike 第 2 节），按计划用 skillDirectories
                    .skillDirectories(List.of(agentProps.getSkillsDir()))
                    .maxIterations(agentProps.getMaxIterations())
                    .rails(List.<Object>of(new CustomerConsistencyRail(cmd.customerId())))

                    // spike 架构前提：不开 task-loop，stream() 不调用模型
                    .enableTaskLoop(true)
                    .build();
            DeepAgent agent = agentStreamFactory.create(config);
            log.info("Built DeepAgent for session {} (customer {})", cmd.sessionId(), cmd.customerId());
            return agent;
        } finally {
            buildLock.unlock();
        }
    }

    /**
     * history-injection 档位（auto|always|never）。auto 固化为 spike 结论 never
     * （conversation_id 接通 SDK 长记忆，无需 DB 历史前置）。
     * always 为兜底：query 前置「[本会话最近对话]」历史块（最近 10 条、排除本轮 user、每条截 500）。
     *
     * @param cmd cmd
     * @return result
     */
    private String resolveQuery(ChatCommand cmd) {
        String mode = properties.getAgent().getHistoryInjection();
        if (mode != null && "always".equalsIgnoreCase(mode)) {
            return prependHistory(cmd);
        }

        // auto / never：仅传 conversation_id，SDK 自动注入历史
        return cmd.message();
    }

    /**
     * L1 兜底（计划 Phase 3「L1 兜底方案」）：always 档时从 DB 前置历史块。
     *
     * @param cmd cmd
     * @return result
     */
    private String prependHistory(ChatCommand cmd) {
        List<Message> history =
                new ArrayList<>(messageRepository.findBySessionIdOrderByCreatedAtAsc(cmd.sessionId()));

        // 排除本轮刚落库的 user 消息（controller 在 chat 前已 addMessage("user",...)）
        if (!history.isEmpty() && "user".equals(history.get(history.size() - 1).getRole())) {
            history.remove(history.size() - 1);
        }
        int from = Math.max(0, history.size() - 10);
        List<Message> recent = history.subList(from, history.size());
        StringBuilder sb = new StringBuilder("[本会话最近对话]\n");
        for (Message m : recent) {
            String content = m.getContent() == null ? "" : m.getContent();
            if (content.length() > 500) {
                content = content.substring(0, 500);
            }
            sb.append(m.getRole()).append(": ").append(content).append('\n');
        }
        sb.append("\n[当前消息]\n").append(cmd.message());
        return sb.toString();
    }

    /**
     * warmUp.
     */
    @Override
    public void warmUp() {
        // Python lifespan warm_up：预注册 MCP 连接（失败在 McpRegistry 内抛，由调用方告警不阻塞启动）
        mcpRegistry.ensureRegistered();
    }

    /**
     * reloadModel.
     */
    @Override
    public void reloadModel() {
        modelRegistry.reload();
        dropAllAgents();
    }

    /**
     * reloadMcps.
     */
    @Override
    public void reloadMcps() {
        mcpRegistry.reload();
        mcpRegistry.ensureRegistered();
        dropAllAgents();
    }

    /**
     * dropAllAgents.
     */
    @Override
    public void dropAllAgents() {
        agents.invalidateAll();
    }

    /**
     * dropAgent.
     *
     * @param sessionId sessionId
     */
    @Override
    public void dropAgent(String sessionId) {
        if (sessionId != null) {
            agents.invalidate(sessionId);
        }
    }

    /**
     * 容器关闭：停掉 close 执行线程（daemon 兜底 JVM 退出；缓存内 agent 随进程退出，等效 Python）。
     */
    public void close() {
        closeExecutor.shutdown();
    }

    /**
     * removalListener：仅移交 closeExecutor（调用线程零阻塞——发现4/8）。
     *
     * @param key key
     * @param agent agent
     */
    private void onAgentRemoved(String key, DeepAgent agent) {
        if (agent == null) {
            return;
        }
        try {
            closeExecutor.execute(() -> closeWhenIdle(key, agent, 0));
        } catch (RejectedExecutionException e) {
            // 容器已关闭：daemon 线程随之退出，接受不 close（进程退出兜底）
            log.debug("closeExecutor rejected close of agent {} (ignored): {}", key, e.toString());
        }
    }

    /**
     * 在飞流结束后才 shutdown/close（Python drop_agent/drop_all_agents 只解除引用，
     * 在途生成器持旧 agent 正常跑完——runtime.py:248/321；SDK shutdown() 会 interrupt
     * 在跑任务线程，不能对在飞 agent 调用）。仍在飞 → 延迟重试，超上限后强制关闭。
     *
     * @param key key
     * @param agent agent
     * @param attempt attempt
     */
    private void closeWhenIdle(String key, DeepAgent agent, int attempt) {
        AtomicInteger inFlight = inFlightStreams.get(agent);
        if (inFlight != null && inFlight.get() > 0) {
            if (attempt < MAX_DEFERRED_CLOSE_ATTEMPTS) {
                closeExecutor.schedule(() -> closeWhenIdle(key, agent, attempt + 1),
                        deferredCloseDelayMillis, TimeUnit.MILLISECONDS);
                return;
            }
            log.warn("Agent {} still in flight after {} deferred-close attempts, closing anyway",
                    key, attempt);
        }
        closeQuietly(key, agent);
    }

    /**
     * 静默 destroy/close（对齐计划「try/catch 静默」）；仅在 closeExecutor 线程上执行。
     *
     * @param key key
     * @param agent agent
     */
    private void closeQuietly(String key, DeepAgent agent) {
        try {
            agent.destroy(); // 0.1.15：shutdown() 更名为 destroy()
        } catch (RuntimeException e) {
            log.debug("destroy agent {} failed (ignored): {}", key, e.toString());
        }
        try {
            agent.close();
        } catch (RuntimeException e) {
            log.debug("close agent {} failed (ignored): {}", key, e.toString());
        }
    }
}
