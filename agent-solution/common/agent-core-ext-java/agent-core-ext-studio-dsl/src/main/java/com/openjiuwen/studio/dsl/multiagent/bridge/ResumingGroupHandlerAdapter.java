/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.bridge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.conversation.ConversationHistoryStore;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Resuming bridge for server hosts (FEAT-031 §5): a {@link HierarchicalAgentGroup} stops itself
 * once a request's stream is drained (finally parity), so a host that serves multiple requests
 * must restart the group per request — either fresh, or from the paused state saved under the
 * conversation id. This adapter implements that per-request lifecycle on top of the passive
 * {@link MultiAgentGroupHandlerAdapter}: it builds a fresh group before each run (members are
 * lazily instantiated, so a new group carries a new controller agent with a clean context —
 * reusing one instance across requests would leak the previous run's taskEnd/workflow state
 * into the next) and captures its state afterwards via the {@link GroupStateStore} SPI.
 *
 * <p>Override signatures must stay on {@code AgentSessionApi} — the runtime (RunnerImpl)
 * resolves {@code invoke/stream} reflectively against that exact type. The group-internal
 * {@code AgentGroupSession} overloads are overridden as well so a caller holding a real
 * group session still goes through the lifecycle.</p>
 *
 * <p>Like the base adapter, this class deliberately carries no dependency on the runtime
 * module: the host performs the {@code new JiuwenCoreAgentHandler(adapter)} wiring itself.</p>
 *
 * <p>A session-aware overload ({@code Function<AgentSessionApi, HierarchicalAgentGroup>})
 * forwards the request session to the factory for graph executors.</p>
 *
 * @since 0.1.1
 */
public class ResumingGroupHandlerAdapter extends MultiAgentGroupHandlerAdapter {
    private static final Logger LOG = Logger.getLogger(ResumingGroupHandlerAdapter.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Function<AgentSessionApi, HierarchicalAgentGroup> groupFactory;
    private final GroupStateStore store;
    private final ConversationHistoryStore historyStore;

    // W2: 组按 conversationId 隔离 — 适配器是宿主单例 bean，之前单个 group 字段会让
    // 并发请求（不同会话）共享同一组/队列/中断栈，跨会话状态互相污染。
    private final Map<String, HierarchicalAgentGroup> groupsByConversation = new ConcurrentHashMap<>();
    private final Set<String> resumedConversations = ConcurrentHashMap.newKeySet();

    // 仅供继承契约 getGroup()（宿主内省）读取；请求路径一律使用 ensureStarted 返回的
    // 局部引用。并发会话交错时该字段只是“最近一次启动的组”，任何 stream/save 逻辑都
    // 不得读它，否则 A 的请求可能流式消费/持久化 B 的组状态。
    private volatile HierarchicalAgentGroup group;

    /**
     * Per-request-lifecycle adapter over a session-aware group factory (the group needs the
     * request's {@code AgentSessionApi} to build a graph executor per request — see
     * {@code WorkflowGraphControllerWorkflowExecutor}).
     *
     * @param groupFactory builds a fresh, not-yet-started group from the request session
     * @param store        conversation-scoped group state store (SPI — persistence chosen by the host)
     * @since 0.1.2
     */
    public ResumingGroupHandlerAdapter(Function<AgentSessionApi, HierarchicalAgentGroup> groupFactory,
                                       GroupStateStore store) {
        this(groupFactory, store, null);
    }

    /**
     * Per-request-lifecycle adapter with conversation-history persistence.
     *
     * <p>The history store is the Java host equivalent of the Python platform's
     * {@code agentBuilder:conversation} message list: the previous turn's history is injected as
     * {@code conversation_history} before the group starts, and the controller's aggregated
     * history (7000 intermediate frame) is saved after the run. Pass {@code null} to disable
     * (request-carried history only, the pre-0.1.3 behavior).</p>
     *
     * @param groupFactory builds a fresh, not-yet-started group from the request session
     * @param store        conversation-scoped group state store (SPI — persistence chosen by the host)
     * @param historyStore conversation-history store, may be {@code null}
     * @since 0.1.3
     */
    public ResumingGroupHandlerAdapter(Function<AgentSessionApi, HierarchicalAgentGroup> groupFactory,
                                       GroupStateStore store,
                                       ConversationHistoryStore historyStore) {
        super();
        this.groupFactory = Objects.requireNonNull(groupFactory, "groupFactory");
        this.store = store;
        this.historyStore = historyStore;
    }

    /**
     * Session-agnostic variant — the factory ignores the request session.
     *
     * @param groupFactory builds a fresh, not-yet-started group (host wiring)
     * @param store        conversation-scoped group state store
     * @since 0.1.1
     */
    public ResumingGroupHandlerAdapter(Supplier<HierarchicalAgentGroup> groupFactory, GroupStateStore store) {
        this(session -> groupFactory.get(), store);
    }

    /**
     * Session-agnostic variant with conversation-history persistence.
     *
     * @param groupFactory builds a fresh, not-yet-started group (host wiring)
     * @param store        conversation-scoped group state store
     * @param historyStore conversation-history store, may be {@code null}
     * @since 0.1.3
     */
    public ResumingGroupHandlerAdapter(Supplier<HierarchicalAgentGroup> groupFactory, GroupStateStore store,
                                       ConversationHistoryStore historyStore) {
        this(session -> groupFactory.get(), store, historyStore);
    }

    /**
     * Agent-like invoke for the serve runtime — restarts the group for this request, drains
     * the group stream and returns the last data frame, then captures the group state.
     *
     * @param inputs user input or message payload
     * @param session runtime session (plain {@code AgentSessionApi} at the FEAT-002 boundary)
     * @return last stream data frame, null when the group produced nothing
     * @since 0.1.1
     */
    @Override
    public Object invoke(Object inputs, AgentSessionApi session) {
        HierarchicalAgentGroup requestGroup = ensureStarted(session);
        HistoryRecorder recorder = new HistoryRecorder(conversationIdOf(session), queryOf(inputs));
        Object last = null;
        Iterator<Object> frames = groupAstream(requestGroup, enrichWithHistory(inputs, session), session);
        try {
            while (frames.hasNext()) {
                Object frame = frames.next();
                recorder.observe(frame);
                last = frame;
            }
        } finally {
            closeQuietly(frames);
            recorder.finish();
        }
        saveStateAfterRun(requestGroup, session);
        return last;
    }

    /**
     * Agent-like stream for the serve runtime — restarts the group for this request and returns
     * the group stream data frame iterator; the group state (and conversation history, when a
     * {@link ConversationHistoryStore} is wired) is captured once the iterator is exhausted or
     * closed (see {@link SavingIterator}).
     *
     * @param inputs user input or message payload
     * @param session runtime session (plain {@code AgentSessionApi} at the FEAT-002 boundary)
     * @return stream data frame iterator
     * @since 0.1.1
     */
    @Override
    public Iterator<Object> stream(Object inputs, AgentSessionApi session) {
        HierarchicalAgentGroup requestGroup = ensureStarted(session);
        HistoryRecorder recorder = new HistoryRecorder(conversationIdOf(session), queryOf(inputs));
        Iterator<Object> recorded = new RecordingIterator(
                groupAstream(requestGroup, enrichWithHistory(inputs, session), session), recorder);
        return new SavingIterator(recorded, session, requestGroup);
    }

    /**
     * Agent-like invoke over a real group session — same per-request lifecycle as the
     * {@code AgentSessionApi} overload.
     *
     * @param inputs user input or message payload
     * @param session group session, may be null
     * @return last stream data frame, null when the group produced nothing
     * @since 0.1.1
     */
    @Override
    public Object invoke(Object inputs, AgentGroupSession session) {
        // AgentGroupSession extends AgentSessionApi — a widening assignment (no cast needed)
        // disambiguates overload resolution towards the per-request lifecycle entry point
        AgentSessionApi agentSession = session;
        return invoke(inputs, agentSession);
    }

    /**
     * Agent-like stream over a real group session — same per-request lifecycle as the
     * {@code AgentSessionApi} overload.
     *
     * @param inputs user input or message payload
     * @param session group session, may be null
     * @return stream data frame iterator
     * @since 0.1.1
     */
    @Override
    public Iterator<Object> stream(Object inputs, AgentGroupSession session) {
        // AgentGroupSession extends AgentSessionApi — a widening assignment (no cast needed)
        // disambiguates overload resolution towards the per-request lifecycle entry point
        AgentSessionApi agentSession = session;
        return stream(inputs, agentSession);
    }

    /**
     * The group serving the current request (freshly built or resumed from saved state).
     *
     * @return the wrapped group, null before the first run
     * @since 0.1.1
     */
    @Override
    public HierarchicalAgentGroup getGroup() {
        return group;
    }

    /**
     * Run the group with the conversation-level {@code runtime_context} injected — the
     * controller member only forwards dispatch-map keys other than {@code inputs} to the
     * {@code ControllerAgent} runtimeData, and the control agent's cycle protection
     * ({@code force_default_workflow}) and the planner's {@code agent_workflow_context}
     * parsing both need {@code runtime_context.agent_workflow_context} on the top level of
     * the dispatch map. An empty context map is the injection point — it must be present.
     *
     * @param requestGroup group selected for this request (request-local, never the shared field)
     * @param inputs  raw user input (String or payload map)
     * @param session runtime session (may be null in plain unit usage)
     * @return the group stream data frame iterator
     * @since 0.1.1
     */
    private Iterator<Object> groupAstream(
            HierarchicalAgentGroup requestGroup, Object inputs, AgentSessionApi session) {
        Map<String, Object> runtimeContext = runtimeContextForRequest(inputs, session);
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("runtime_context", runtimeContext);
        return requestGroup.astream(normalize(inputs), adapt(session).orElse(null), kwargs);
    }

    /**
     * Build the runtime context and mark a restored (paused) conversation with the Python
     * resume contract {@code workflow_req_params.intent=LATEST} — the planner then reuses the
     * pending workflow intent for both JSON form replies and natural-language questioner
     * replies instead of re-running controller intent detection.
     *
     * @param inputs raw user input
     * @param session runtime session (nullable)
     * @return runtime context map
     */
    private Map<String, Object> runtimeContextForRequest(Object inputs, AgentSessionApi session) {
        Map<String, Object> runtimeContext = buildRuntimeContext(inputs, session);
        if (!resumedConversations.contains(conversationIdOf(session))) {
            return runtimeContext;
        }
        if (runtimeContext.get("agent_workflow_context") instanceof Map<?, ?> rawContext) {
            @SuppressWarnings("unchecked")
            Map<String, Object> agentWorkflowContext = (Map<String, Object>) rawContext;
            Map<String, Object> requestParams = new LinkedHashMap<>();
            requestParams.put("intent", "LATEST");
            agentWorkflowContext.put("workflow_req_params", requestParams);
        }
        return runtimeContext;
    }

    /**
     * Build the conversation-level {@code runtime_context} for one request — the Python host's
     * {@code build_agent_input} parity ({@code serve/controllers/execution/utils.py:350-362}):
     * the request's {@code conversation_history} is carried into {@code
     * agent_workflow_context["workflow_chat_history"]}, which the control agent filters per
     * {@code agent_id} and the controller agent pours into the member context
     * ({@code controller/agent/agent.py:490-497}).
     *
     * <p>{@code agent_workflow_context} must stay a mutable map: the control agent's
     * {@code prepareAgentInputs} writes {@code workflow_chat_history} /
     * {@code force_default_workflow} into it (an immutable map raises
     * {@code UnsupportedOperationException} → "Agent execution failed: null").</p>
     *
     * @param inputs  raw user input (String or payload map carrying {@code conversation_history})
     * @param session runtime session (may be null in plain unit usage)
     * @return the runtime context map for the dispatch kwargs
     * @since 0.1.1
     */
    static Map<String, Object> buildRuntimeContext(Object inputs, AgentSessionApi session) {
        Map<String, Object> runtimeContext = new LinkedHashMap<>();
        runtimeContext.put("conversation_id", conversationIdOf(session));
        Map<String, Object> agentWorkflowContext = new LinkedHashMap<>();
        // M-4: oracle build_agent_input — 请求 conversation_history 透传(serve/utils.py:357-362)
        if (inputs instanceof Map<?, ?> map && map.get("conversation_history") instanceof List<?> history) {
            agentWorkflowContext.put("workflow_chat_history", history);
        }
        runtimeContext.put("agent_workflow_context", agentWorkflowContext);
        return runtimeContext;
    }

    /**
     * Conversation id sentinel for null sessions — the Python host uses the empty string
     * directly as the Redis state key ({@code ir_converter.py:1549}); ConcurrentHashMap rejects
     * null keys, so null normalizes to {@code ""}.
     *
     * @param session runtime session, may be null (plain unit usage); its session id may be null too
     * @return the session id, or {@code ""} when the session or its id is null
     * @since 0.1.1
     */
    static String conversationIdOf(AgentSessionApi session) {
        String id = session == null ? null : session.getSessionId();
        return id == null ? "" : id;
    }

    /**
     * Normalize the runtime input into the group's dispatch payload shape
     * ({@code Map.of("query", ...)}) — the controller agent's {@code queryOf} expects the
     * user input under the {@code query} key of the inputs map.
     *
     * @param rawInputs runtime input (String or map)
     * @return the normalized dispatch inputs map
     * @since 0.1.1
     */
    private static Map<String, Object> normalize(Object rawInputs) {
        if (rawInputs instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of("query", String.valueOf(rawInputs));
    }

    /**
     * Inject the persisted conversation history into the request payload (Python platform
     * parity: {@code _load_conversation_data} → {@code params.conversation_history}).
     *
     * <p>Request-carried history wins ({@code putIfAbsent}) so explicit callers can override the
     * store. Without a store, or with an empty/blank conversation, the inputs pass through
     * untouched (pre-0.1.3 behavior).</p>
     *
     * @param inputs  raw user input (String or payload map)
     * @param session runtime session carrying the conversation id
     * @return enriched inputs (map) or the original object when no history applies
     * @since 0.1.3
     */
    private Object enrichWithHistory(Object inputs, AgentSessionApi session) {
        String conversationId = conversationIdOf(session);
        if (historyStore == null || conversationId.isBlank()) {
            return inputs;
        }
        List<Map<String, Object>> history;
        try {
            history = historyStore.load(conversationId);
        } catch (RuntimeException e) { // NOSONAR: java:S2221 - 恢复路径兜底：宿主历史存储 SPI 的运行时异常不得阻断对话（存储契约要求 soft-fail）
            LOG.log(Level.WARNING, "Failed to load conversation history: " + e.getMessage(), e);
            return inputs;
        }
        if (history == null || history.isEmpty()) {
            return inputs;
        }
        Map<String, Object> enriched = new LinkedHashMap<>();
        if (!(inputs instanceof Map<?, ?>) && inputs != null) {
            enriched.put("query", String.valueOf(inputs));
        }
        if (inputs instanceof Map<?, ?> map) {
            map.forEach((k, v) -> enriched.put(String.valueOf(k), v));
        }
        enriched.putIfAbsent("conversation_history", history);
        return enriched;
    }

    /**
     * Raw user query of this request (String input or {@code query} payload key).
     *
     * @param inputs user input
     * @return query text, empty when absent
     * @since 0.1.3
     */
    static String queryOf(Object inputs) {
        if (inputs instanceof Map<?, ?> map) {
            Object query = map.get("query");
            return query == null ? "" : String.valueOf(query);
        }
        return inputs == null ? "" : String.valueOf(inputs);
    }

    /**
     * Records one run's aggregated history for persistence: the controller's 7000 intermediate
     * frame carries the full chat history (Python {@code update_message_context} writes the
     * aggregated {@code messageContext} back into the payload), so the last such frame is the
     * authoritative snapshot. Falls back to {@code [user query, assistant answer]} when a host
     * graph never emits an intermediate frame.
     *
     * @since 0.1.3
     */
    private final class HistoryRecorder {
        private final String conversationId;
        private final String query;
        private List<Map<String, Object>> aggregated;
        private String finalAnswer;
        private boolean finished;

        private HistoryRecorder(String conversationId, String query) {
            this.conversationId = conversationId;
            this.query = query == null ? "" : query;
        }

        private void observe(Object frame) {
            if (frame instanceof OutputSchema output && Constant.INTERACTION.equals(output.getType())) {
                String question = questionOf(output).orElse("");
                // The interaction frame carries the group's generic interrupt text when the real
                // questioner prompt already arrived as a controller_interrupt stream frame —
                // never let the generic text overwrite a captured question.
                if (!question.isBlank()
                        && (finalAnswer == null || finalAnswer.isBlank())) {
                    finalAnswer = question;
                }
                return;
            }
            if (!(frame instanceof StreamData data) || !(data.getData() instanceof Map<?, ?> payload)) {
                return;
            }
            if (data.getCode() == StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue()) {
                Object answer = payload.get("answer");
                if (answer instanceof List<?> list) {
                    aggregated = normalizeHistory(list);
                }
                return;
            }
            String answer = answerOf(payload).orElse("");
            if (!answer.isBlank()) {
                finalAnswer = answer;
            }
        }

        private Optional<String> questionOf(OutputSchema output) {
            if (!(output.getPayload() instanceof InteractionOutput interaction)) {
                return Optional.empty();
            }
            Object value = interaction.getValue();
            if (value instanceof Map<?, ?> ask && ask.get("question") != null) {
                return Optional.of(String.valueOf(ask.get("question")));
            }
            return Optional.ofNullable(value).map(String::valueOf);
        }

        private void finish() {
            if (finished) {
                return;
            }
            finished = true;
            if (historyStore == null || conversationId.isBlank()) {
                return;
            }
            try {
                List<Map<String, Object>> snapshot = aggregated == null
                        ? new ArrayList<>() : new ArrayList<>(aggregated);
                if (snapshot.isEmpty()) {
                    snapshot = new ArrayList<>(historyStore.load(conversationId));
                }
                String agentId = agentIdOf(snapshot).orElse("");
                // The 7000 frame may be emitted before the final answer is accumulated; make
                // sure this turn's user query and assistant answer are both persisted.
                if (!query.isBlank() && !contains(snapshot, "user", query)) {
                    snapshot.add(messageOf("user", query, agentId));
                }
                if (finalAnswer != null && !finalAnswer.isBlank()
                        && !contains(snapshot, "assistant", finalAnswer)) {
                    snapshot.add(messageOf("assistant", finalAnswer, agentId));
                }
                if (!snapshot.isEmpty()) {
                    historyStore.save(conversationId, snapshot);
                }
            } catch (RuntimeException e) { // NOSONAR: java:S2221 - 恢复路径兜底：历史持久化失败不得阻断本轮流式收尾（契约要求 soft-fail）
                LOG.log(Level.WARNING, "Failed to save conversation history: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Iterator wrapper that feeds frames into the {@link HistoryRecorder}; the history snapshot is
     * written when the delegate is exhausted or the stream is closed early (client disconnect).
     *
     * @since 0.1.3
     */
    private final class RecordingIterator implements Iterator<Object>, Closeable {
        private final Iterator<Object> delegate;
        private final HistoryRecorder recorder;

        private RecordingIterator(Iterator<Object> delegate, HistoryRecorder recorder) {
            this.delegate = delegate;
            this.recorder = recorder;
        }

        @Override
        public boolean hasNext() {
            boolean more = delegate.hasNext();
            if (!more) {
                recorder.finish();
            }
            return more;
        }

        @Override
        public Object next() {
            Object frame = delegate.next();
            recorder.observe(frame);
            return frame;
        }

        @Override
        public void close() throws IOException {
            recorder.finish();
            if (delegate instanceof Closeable closeable) {
                closeable.close();
            }
        }
    }

    /**
     * Python {@code FieldDataProcessor.generate_memory_history_messages} persistence format:
     * {@code role} (non-user rows become assistant), string {@code content}, {@code agent_id},
     * and {@code enable_history=false} when set. Per-turn fields such as {@code intent} are
     * deliberately dropped — the platform conversation store never persists them. Keeping the
     * stale intent made {@code ContextManager.getMessageByIntent} match a PREVIOUS turn's user
     * message on the next request instead of the current one (multi-turn prompt drift).
     *
     * @param rawHistory controller intermediate-frame history
     * @return persistable history entries
     */
    private static List<Map<String, Object>> normalizeHistory(List<?> rawHistory) {
        List<Map<String, Object>> history = new ArrayList<>();
        for (Object item : rawHistory) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            Object role = entry.get("role");
            String roleText = role == null ? "" : String.valueOf(role).toLowerCase(Locale.ROOT);
            String persistedRole = "user".equals(roleText) ? "user" : "assistant";
            Object content = entry.get("content");
            if (content == null) {
                continue;
            }
            String text = content instanceof String string ? string : jsonOf(content);
            if (text.isBlank()) {
                continue;
            }
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("role", persistedRole);
            message.put("content", text);
            Object agentId = entry.get("agent_id");
            if (agentId != null && !String.valueOf(agentId).isBlank()) {
                message.put("agent_id", String.valueOf(agentId));
            }
            Object enableHistory = entry.get("enable_history");
            if (Boolean.FALSE.equals(enableHistory)
                    || "false".equalsIgnoreCase(String.valueOf(enableHistory))) {
                message.put("enable_history", false);
            }
            history.add(message);
        }
        return history;
    }

    private static String jsonOf(Object content) {
        try {
            return JSON.writeValueAsString(content);
        } catch (JsonProcessingException e) {
            return String.valueOf(content);
        }
    }

    private static Optional<String> answerOf(Map<?, ?> payload) {
        Optional<String> direct = textOf(payload, "answer");
        if (direct.isPresent()) {
            return direct;
        }
        Optional<String> question = textOf(payload, "question");
        if (question.isPresent()) {
            return question;
        }
        Object nested = payload.get("data");
        if (nested instanceof Map<?, ?> data) {
            Optional<String> answer = textOf(data, "answer");
            if (answer.isPresent()) {
                return answer;
            }
            return textOf(data, "question");
        }
        return Optional.empty();
    }

    private static Optional<String> textOf(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        return value instanceof String text && !text.isBlank() ? Optional.of(text) : Optional.empty();
    }

    private static Map<String, Object> messageOf(String role, String content) {
        return messageOf(role, content, null);
    }

    private static Map<String, Object> messageOf(String role, String content, String agentId) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        if (agentId != null && !agentId.isBlank()) {
            message.put("agent_id", agentId);
        }
        return message;
    }

    private static boolean contains(List<Map<String, Object>> history, String role, String content) {
        for (Map<String, Object> entry : history) {
            if (entry != null
                    && role.equals(String.valueOf(entry.get("role")))
                    && content.equals(String.valueOf(entry.get("content")))) {
                return true;
            }
        }
        return false;
    }

    private static Optional<String> agentIdOf(List<Map<String, Object>> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Map<String, Object> entry = history.get(i);
            Object agentId = entry == null ? null : entry.get("agent_id");
            if (agentId != null && !String.valueOf(agentId).isBlank()) {
                return Optional.of(String.valueOf(agentId));
            }
        }
        return Optional.empty();
    }

    /**
     * Restart the group for this request: the previous group stops itself once its stream is
     * drained, so a fresh group is built per request — members are lazily instantiated, which
     * yields a new controller agent with a clean context (no cross-request state leak). The
     * paused state saved under the conversation id is restored into the fresh group.
     *
     * @param session runtime session (may be null in plain unit usage)
     * @return the group started for this request (request-local)
     * @since 0.1.1
     */
    private HierarchicalAgentGroup ensureStarted(AgentSessionApi session) {
        String conversationId = conversationIdOf(session);
        HierarchicalAgentGroup existing = groupsByConversation.get(conversationId);
        if (existing != null && existing.isRunning()) {
            // 同会话的在途请求复用运行中的组（中断/恢复语义依赖组内状态）；跨会话
            // 请求由 map 隔离，不再共用同一组。
            group = existing;
            return existing;
        }
        if (existing != null) {
            groupsByConversation.remove(conversationId); // 已停止 — 丢弃陈旧引用
        }
        HierarchicalAgentGroup created = groupFactory.apply(session);
        group = created;
        var savedState = store.take(conversationId);
        created.start(savedState);
        if (savedState != null) {
            resumedConversations.add(conversationId);
        } else {
            resumedConversations.remove(conversationId);
        }
        groupsByConversation.put(conversationId, created);
        return created;
    }

    /**
     * Capture the group state once the run ended: a finished task leaves nothing behind, a
     * paused one is stored under the conversation id for the next request to resume.
     *
     * @param requestGroup group that served this request (request-local)
     * @param session runtime session (may be null in plain unit usage)
     * @since 0.1.1
     */
    private void saveStateAfterRun(HierarchicalAgentGroup requestGroup, AgentSessionApi session) {
        String conversationId = conversationIdOf(session);
        if (requestGroup.isTaskEnd()) {
            store.remove(conversationId);
            groupsByConversation.remove(conversationId);
            resumedConversations.remove(conversationId);
        } else {
            store.save(conversationId, requestGroup.getState());
        }
    }

    /**
     * Iterator wrapper that snapshots the group state once the delegate is exhausted. The
     * group stops on drain (finally parity), so the state is captured after the run ended.
     *
     * @since 0.1.1
     */
    private final class SavingIterator implements Iterator<Object>, Closeable {
        private final Iterator<Object> delegate;
        private final AgentSessionApi session;
        private final HierarchicalAgentGroup requestGroup;
        private boolean saved;

        private SavingIterator(
                Iterator<Object> delegate, AgentSessionApi session, HierarchicalAgentGroup requestGroup) {
            this.delegate = delegate;
            this.session = session;
            this.requestGroup = requestGroup;
        }

        @Override
        public boolean hasNext() {
            boolean more = delegate.hasNext();
            if (!more && !saved) {
                saved = true;
                saveStateAfterRun(requestGroup, session);
            }
            return more;
        }

        @Override
        public Object next() {
            if (!hasNext()) {
                throw new NoSuchElementException("Group stream exhausted");
            }
            return delegate.next();
        }

        @Override
        public void close() throws IOException {
            // W2: 客户端断连/流被放弃时宿主直接 close()，不会走到 hasNext()==false —
            // 不在 close 里保存，take() 已取走的旧状态就彻底丢失，下个请求从零开始。
            if (!saved) {
                saved = true;
                saveStateAfterRun(requestGroup, session);
            }
            if (delegate instanceof Closeable closeable) {
                closeable.close();
            }
        }
    }
}
