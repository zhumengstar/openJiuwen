/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import com.openjiuwen.client.api.AgentClient;
import com.openjiuwen.client.api.AgentClients;
import com.openjiuwen.client.api.ClassifiedError;
import com.openjiuwen.client.api.ContinueInputRequest;
import com.openjiuwen.client.api.ConversationLimitExceededException;
import com.openjiuwen.client.api.ErrorCodes;
import com.openjiuwen.client.api.Handle;
import com.openjiuwen.client.api.InvocationCall;
import com.openjiuwen.client.api.InvocationEvent;
import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.InvocationNotResumableException;
import com.openjiuwen.client.api.InvocationRequest;
import com.openjiuwen.client.api.InvocationSnapshot;
import com.openjiuwen.client.api.TaskState;
import com.openjiuwen.client.api.ToolConfirmation;
import com.openjiuwen.client.api.ToolConfirmationResponse;
import com.openjiuwen.client.spi.Governance;
import com.openjiuwen.client.state.spi.ClientStateStore;
import com.openjiuwen.client.tool.spi.LocalToolDescriptor;
import com.openjiuwen.client.tool.spi.LocalToolRegistry;
import com.openjiuwen.client.tool.spi.ToolExecutionContext;
import com.openjiuwen.client.tool.spi.ToolExecutionRecord;
import com.openjiuwen.client.tool.spi.ToolExposurePolicy;
import com.openjiuwen.client.tool.spi.ToolView;
import com.openjiuwen.client.transport.spi.CredentialProvider;
import com.openjiuwen.client.transport.spi.ToolWireSpec;
import com.openjiuwen.client.transport.spi.CallTreeTransportProvider;
import com.openjiuwen.client.transport.spi.InvocationOutputTransportProvider;
import com.openjiuwen.client.transport.spi.TransportProvider;
import com.openjiuwen.client.api.calltree.CallTreeSnapshot;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/**
 * {@link AgentClient} 的默认实现（FEAT-006/007 内核编排）。
 *
 * <p>关键职责：
 * <ul>
 * <li>维护 {@code invocationRef → taskRef} 的映射（业务只见 invocationRef，taskRef 内部使用）。</li>
 * <li>计算生效的工具暴露策略并投影为 ToolView / wire clientTools。</li>
 * <li>把 client_tool 类型的 INPUT_REQUIRED 自动就地执行并续传，业务侧只观测到连续事件流。</li>
 * <li>对续传做"每 toolCallId 只提交一次"的防抖，与调度器的"最多执行一次"配合。</li>
 * <li>登记护栏确认、按需计时，把业务或超时的回答经同一 Task 续发（FEAT-041）。</li>
 * </ul>
 *
 * @since 2026-07-27
 */
public final class DefaultAgentClient implements AgentClient {
    /** 超时自动拒绝时交给模型的说明。 */
    static final String CONFIRMATION_TIMEOUT_FEEDBACK = "用户未在规定时间内确认，已自动拒绝本次工具调用";

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(DefaultAgentClient.class.getName());

    private static final int MAX_RETAINED_TERMINAL_INVOCATIONS = 256;

    private final TransportProvider transport;
    private final LocalToolRegistry registry;
    private final ClientStateStore store;
    private final ToolDispatcher dispatcher;
    private final ObservationTextRenderer renderer;
    private final ExecutorService toolExecutor;
    private final CredentialProvider credentials;
    private final int maxDistinctConversations;
    private final Object conversationAdmissionLock = new Object();
    private final java.util.Set<String> admittedConversations = new java.util.HashSet<>();

    private final ConcurrentMap<String, ToolExposurePolicy> conversationExposure = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, InvocationState> invocations = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CallImpl> calls = new ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<String> terminalInvocations =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Set<String> resumeGuard = ConcurrentHashMap.newKeySet();
    private final ConfirmationRegistry confirmations = new ConfirmationRegistry();
    private final ConfirmationTimer confirmationTimer;

    /**
     * 构造默认客户端实例。
     *
     * @param transport 传输提供者
     * @param registry 本地工具注册表
     * @param store 客户端状态存储
     * @param policyGuard 策略门禁
     * @param approvalProvider 审批提供者
     * @param toolExecutor 工具执行线程池
     * @param mapper JSON 编解码器
     * @param credentials 凭证提供者
     * @param maxDistinctConversations Client 生命周期内不同 conversationId 累计上限
     */
    public DefaultAgentClient(TransportProvider transport,
                              LocalToolRegistry registry,
                              ClientStateStore store,
                              Governance.PolicyGuard policyGuard,
                              Governance.ApprovalProvider approvalProvider,
                              ExecutorService toolExecutor,
                              ObjectMapper mapper,
                              CredentialProvider credentials,
                              int maxDistinctConversations) {
        this(transport, registry, store, policyGuard, approvalProvider, toolExecutor, mapper, credentials,
                maxDistinctConversations, null);
    }

    /**
     * 构造默认客户端实例，并指定护栏确认超时。
     *
     * @param transport 传输提供者
     * @param registry 本地工具注册表
     * @param store 客户端状态存储
     * @param policyGuard 策略门禁
     * @param approvalProvider 审批提供者
     * @param toolExecutor 工具执行线程池
     * @param mapper JSON 编解码器
     * @param credentials 凭证提供者
     * @param maxDistinctConversations Client 生命周期内不同 conversationId 累计上限
     * @param toolConfirmationTimeout 护栏确认超时阈值；null 表示不启用
     */
    public DefaultAgentClient(TransportProvider transport,
                              LocalToolRegistry registry,
                              ClientStateStore store,
                              Governance.PolicyGuard policyGuard,
                              Governance.ApprovalProvider approvalProvider,
                              ExecutorService toolExecutor,
                              ObjectMapper mapper,
                              CredentialProvider credentials,
                              int maxDistinctConversations,
                              Duration toolConfirmationTimeout) {
        if (maxDistinctConversations < 1) {
            throw new IllegalArgumentException("maxDistinctConversations must be positive");
        }
        this.transport = transport;
        this.registry = registry;
        this.store = store;
        this.toolExecutor = toolExecutor;
        this.credentials = credentials;
        this.maxDistinctConversations = maxDistinctConversations;
        this.renderer = new ObservationTextRenderer(mapper);
        this.dispatcher = new ToolDispatcher(registry, store, policyGuard, approvalProvider, toolExecutor);
        if (toolConfirmationTimeout != null
                && (toolConfirmationTimeout.isZero() || toolConfirmationTimeout.isNegative())) {
            throw new IllegalArgumentException("toolConfirmationTimeout must be positive");
        }
        this.confirmationTimer = new ConfirmationTimer(toolConfirmationTimeout);
    }

    /**
     * 兼容旧版直接构造方式，使用默认不同 conversationId 上限。
     *
     * @param transport 传输提供者
     * @param registry 本地工具注册表
     * @param store 客户端状态存储
     * @param policyGuard 策略门禁
     * @param approvalProvider 审批提供者
     * @param toolExecutor 工具执行线程池
     * @param mapper JSON 编解码器
     * @param credentials 凭证提供者
     */
    public DefaultAgentClient(TransportProvider transport,
                              LocalToolRegistry registry,
                              ClientStateStore store,
                              Governance.PolicyGuard policyGuard,
                              Governance.ApprovalProvider approvalProvider,
                              ExecutorService toolExecutor,
                              ObjectMapper mapper,
                              CredentialProvider credentials) {
        this(transport, registry, store, policyGuard, approvalProvider, toolExecutor, mapper, credentials,
                AgentClients.DEFAULT_MAX_DISTINCT_CONVERSATIONS);
    }

    @Override
    public void exposeInConversation(String conversationId, ToolExposurePolicy policy) {
        conversationExposure.put(conversationId, policy);
    }

    @Override
    public LocalToolRegistry tools() {
        return registry;
    }

    @Override
    public InvocationCall invoke(InvocationRequest request) {
        admitConversation(request.conversationId());
        ToolExposurePolicy effective = effectivePolicy(request.conversationId(), request.exposure().orElse(null));
        // 暴露窗口在创建时就已关闭 → ToolView 为空：不宣告自己不会执行的能力，
        // 免得服务端白跑一轮工具请求再被拒。窗口在创建之后才关闭的情形由 driveClientTool 兜底拒绝。
        List<ToolWireSpec> clientTools = effective.isExpired()
                ? List.of()
                : toWireSpecs(registry.toolView(effective));
        String credential = resolveCredential(request.conversationId(), request.credentialToken().orElse(null));

        String invocationRef = request.invocationId();
        InvocationState state = new InvocationState(
                invocationRef, request.conversationId(), request.mode(),
                clientTools, credential, request.idempotencyKey(), false,
                effective.expiresAt().orElse(null), invocationRef);
        invocations.put(invocationRef, state);

        TransportProvider.CreateCommand cmd = new TransportProvider.CreateCommand(
                invocationRef, request.invocationId(), request.idempotencyKey(),
                request.conversationId(), request.agentId().orElse(null), request.mode(), request.input(),
                clientTools, credential, null, request.attributes());

        Flow.Publisher<InvocationEvent> upstream = transport.createAndStream(cmd);
        CallImpl call = new CallImpl(invocationRef, request.conversationId(), callTreePublisher(invocationRef));
        calls.put(invocationRef, call);
        upstream.subscribe(call);
        return call;
    }

    /**
     * 原子准入不同 conversationId；校验位于所有 Transport 调用之前。
     *
     * @param conversationId 会话标识
     */
    private void admitConversation(String conversationId) {
        synchronized (conversationAdmissionLock) {
            if (admittedConversations.contains(conversationId)) {
                return;
            }
            if (admittedConversations.size() >= maxDistinctConversations) {
                throw new ConversationLimitExceededException(conversationId, maxDistinctConversations);
            }
            admittedConversations.add(conversationId);
        }
    }

    @Override
    public CompletionStage<InvocationSnapshot> getInvocation(String invocationRef) {
        InvocationState state = invocations.get(invocationRef);
        if (state == null || state.taskRef == null) {
            // 还没建立 taskRef 映射（创建未确认）或已回收：返回 UNKNOWN，不抛异常。
            return CompletableFuture.completedFuture(InvocationSnapshot.unknown(invocationRef));
        }
        return transport.getTask(state.taskRef, state.credentialToken)
                .thenApply(snap -> withInvocationRef(invocationRef, snap,
                        currentCallTree(invocationRef).orElse(snap != null ? snap.callTree() : null)))
                .thenApply(snap -> {
                    CallImpl call = calls.get(invocationRef);
                    if (call != null && snap != null && (snap.terminal()
                            || snap.state() == TaskState.INPUT_REQUIRED)) {
                        call.completeFromQuery(snap);
                    }
                    return snap;
                });
    }

    @Override
    public long rawResponseDroppedCount() {
        return transport.rawResponseDroppedCount();
    }

    /**
     * 传输层按 taskRef 解析出的 invocationRef 可能是回退值，这里统一改写为业务持有的句柄。
     *
     * @param invocationRef 业务持有的调用句柄
     * @param snap 传输层快照
     * @param callTree 调用树
     * @return 句柄已归正的快照
     */
    private static InvocationSnapshot withInvocationRef(String invocationRef, InvocationSnapshot snap,
            CallTreeSnapshot callTree) {
        if (snap == null) {
            return InvocationSnapshot.unknown(invocationRef);
        }
        if (invocationRef.equals(snap.invocationRef()) && callTree == snap.callTree()) {
            return snap;
        }
        return new InvocationSnapshot(invocationRef, snap.state(), snap.terminal(),
                snap.diagnosticTaskRef(), snap.pendingToolCall(), snap.outputText(),
                snap.errorCode(), snap.message(), snap.recovery(), callTree, snap.pendingConfirmations());
    }

    private Flow.Publisher<CallTreeSnapshot> callTreePublisher(String invocationRef) {
        if (transport instanceof CallTreeTransportProvider trees) {
            return trees.callTree(invocationRef);
        }
        return InvocationCall.superCallTreePublisher();
    }

    private Optional<CallTreeSnapshot> currentCallTree(String invocationRef) {
        if (transport instanceof CallTreeTransportProvider trees) {
            return trees.currentCallTree(invocationRef);
        }
        return Optional.empty();
    }

    private Optional<String> currentOutputText(String invocationRef) {
        if (transport instanceof InvocationOutputTransportProvider outputs) {
            return outputs.currentOutputText(invocationRef);
        }
        return Optional.empty();
    }

    @Override
    public InvocationCall continueInput(ContinueInputRequest request) {
        InvocationState related = invocations.get(request.relatedInvocationRef());
        CallImpl relatedCall = calls.get(request.relatedInvocationRef());
        requireResumableForInput(request.relatedInvocationRef(), related, relatedCall);
        // 006 §3.4.1：建立业务可见的新 invocationRef，映射到同一 taskRef（一个 Task 可被多个 invocationRef 引用）。
        String newInvocationRef = request.invocationId();
        // 续轮 mode 强制继承首轮 invocation 的 mode（FEAT-006 §47）：同一 conversation 内不得流式/非流式横跳，
        // 业务在 continueInput 中声明的 mode 被忽略。续传轮继承原轮的暴露窗口：续接的是同一个服务端 Task，
        // 授权窗口不应因换了个 invocation 而重开。
        InvocationMode inheritedMode = related.mode;
        InvocationState newState = new InvocationState(
                newInvocationRef, request.conversationId(), inheritedMode,
                related.clientTools, related.credentialToken, request.idempotencyKey(), true,
                related.exposureExpiresAt, related.treeInvocationRef);
        newState.taskRef = related.taskRef;
        invocations.put(newInvocationRef, newState);

        // SNAPSHOT_ONLY：传输层据此把响应帧留给本次返回快照，不汇入旧 invocation 的事件流。
        // messageId 取 idempotencyKey（缺省即 invocationId）：网关按 messageId 去重，
        // 用 invocationId 会让调用方显式设置的幂等键失效，续传重试就会产生重复副作用。
        TransportProvider.ResumeCommand cmd = new TransportProvider.ResumeCommand(
                newInvocationRef, related.taskRef, request.idempotencyKey(), null,
                request.input(), inheritedMode, related.clientTools, related.credentialToken,
                related.conversationId, TransportProvider.ResumeDelivery.SNAPSHOT_ONLY);

        // 新 CallImpl：不订阅 transport 旧 Channel，而是由续跑 unary 响应直接驱动其事件流与 completion。
        CallImpl newCall = new CallImpl(newInvocationRef, request.conversationId(),
                callTreePublisher(related.treeInvocationRef), related.treeInvocationRef);
        calls.put(newInvocationRef, newCall);
        // 续轮关联的 Task 已存在，新句柄的 accepted 无需等待最终 GetTask 观察。
        newCall.acceptExistingTask(related.taskRef);

        // 交接：原 invocation 的可观测生命到"等待输入"为止，后续由新 invocationRef 承载（006 §3.4.1）。
        // 不做交接，原句柄的 completion() 会永远悬挂——它的事件流已不会再收到任何帧。
        relatedCall.settleAtInputPoint();

        transport.resumeToolResult(cmd).whenComplete((snap, ex) -> {
            if (ex != null) {
                newCall.failFromResume(ex);
            } else {
                newCall.completeFromResume(snap);
            }
        });
        return newCall;
    }

    /**
     * continueInput 的本地预检：不可续接时抛出明确错误，不静默发续跑。
     *
     * @param relatedRef 关联调用句柄
     * @param related 关联调用内部状态，可为 null
     * @param relatedCall 关联调用句柄实现，可为 null
     */
    private void requireResumableForInput(String relatedRef, InvocationState related, CallImpl relatedCall) {
        if (related == null || relatedCall == null || related.taskRef == null) {
            throw new InvocationNotResumableException(relatedRef,
                    "cannot continue input: unknown related invocation or task mapping not established yet: "
                            + relatedRef);
        }
        // feat-011 §6.9 AC-S4-4：SDK 本地预检 relatedInvocationRef 须处于 INPUT_REQUIRED 且无 client_tool；
        // 不可续接（已终态 / 正处 client_tool 待执行）→ 明确错误，不静默发续跑。
        if (relatedCall.lastState != TaskState.INPUT_REQUIRED) {
            throw new InvocationNotResumableException(relatedRef,
                    "cannot continue input: related invocation is not in INPUT_REQUIRED (state="
                            + relatedCall.lastState + "): " + relatedRef);
        }
        if (confirmations.hasPending(relatedRef)) {
            // 文本续发会被服务端当作非确认输入重新评估，只会再弹一次确认。
            throw new InvocationNotResumableException(relatedRef,
                    "cannot continue input: related invocation is waiting for a tool confirmation, "
                            + "use respondToConfirmation instead: " + relatedRef);
        }
        if (relatedCall.hasPendingClientTool()) {
            throw new InvocationNotResumableException(relatedRef,
                    "cannot continue input: related invocation is waiting for a client_tool result, "
                            + "use the SDK auto-resume path instead: " + relatedRef);
        }
    }

    @Override
    public CompletionStage<Void> respondToConfirmation(ToolConfirmationResponse response) {
        String invocationRef = response.invocationRef();
        String toolCallId = response.toolCallId();
        PendingConfirmation pending = requireAnswerable(invocationRef, toolCallId);
        if (!pending.confirmation().offers(response.action())) {
            throw new IllegalArgumentException(ErrorCodes.CONFIRMATION_ACTION_NOT_OFFERED
                    + ": action " + response.action() + " is not offered for toolCallId " + toolCallId
                    + ", offered " + pending.confirmation().actions());
        }
        InvocationState state = invocations.get(invocationRef);
        if (state == null || state.taskRef == null || calls.get(invocationRef) == null) {
            throw confirmationError(invocationRef, ErrorCodes.CONFIRMATION_CONTEXT_CLOSED,
                    "invocation is closed: " + invocationRef);
        }
        if (!pending.claim(PendingConfirmation.Claimant.USER)) {
            // 与超时或并发提交竞争失败：按竞争后的状态报错。
            throw stateError(pending);
        }
        confirmationTimer.cancel(invocationRef, toolCallId);
        return submitConfirmation(state, pending, response.action(),
                response.feedback().orElse(null), response.idempotencyKey());
    }

    private PendingConfirmation requireAnswerable(String invocationRef, String toolCallId) {
        if (confirmations.isClosed()) {
            throw confirmationError(invocationRef, ErrorCodes.CONFIRMATION_CONTEXT_CLOSED, "client is closed");
        }
        PendingConfirmation pending = confirmations.find(invocationRef, toolCallId).orElse(null);
        if (pending == null) {
            throw confirmationError(invocationRef, ErrorCodes.CONFIRMATION_NOT_PENDING,
                    "no tool confirmation is pending for toolCallId " + toolCallId + " on " + invocationRef);
        }
        if (pending.state() != PendingConfirmation.State.PENDING) {
            throw stateError(pending);
        }
        return pending;
    }

    private static InvocationNotResumableException stateError(PendingConfirmation pending) {
        String toolCallId = pending.confirmation().toolCallId();
        if (pending.state() == PendingConfirmation.State.CLOSED) {
            return confirmationError(pending.invocationRef(), ErrorCodes.CONFIRMATION_CONTEXT_CLOSED,
                    "tool confirmation context is closed for toolCallId " + toolCallId);
        }
        return confirmationError(pending.invocationRef(), ErrorCodes.CONFIRMATION_ALREADY_ANSWERED,
                "tool confirmation for toolCallId " + toolCallId + " was already answered by "
                        + pending.answeredBy());
    }

    private static InvocationNotResumableException confirmationError(String invocationRef, String code,
            String message) {
        return new InvocationNotResumableException(invocationRef, code, code + ": " + message);
    }

    /**
     * 经同一 Task 续发确认，投递方式与端侧工具续跑一致。
     *
     * <p>返回值表示续发已被服务端接收：有事件流的调用以原事件流上出现下一个进展事件为准，
     * 快照驱动的调用以续跑响应为准。它不代表确认已生效——服务端没有受理回执，确认是否生效看后续事件：
     * 继续执行即生效，服务端再次要求回答同一工具调用则会重新投递确认事件。
     *
     * @param state 调用状态
     * @param claimed 已抢到单飞门的确认上下文
     * @param action 确认动作
     * @param feedback 拒绝或取消说明，可为 null
     * @param messageId 续发消息标识
     * @return 续发被服务端接收时完成
     */
    private CompletionStage<Void> submitConfirmation(InvocationState state, PendingConfirmation claimed,
            ToolConfirmation.ConfirmAction action, String feedback, String messageId) {
        String toolCallId = claimed.confirmation().toolCallId();
        Map<String, Object> confirmation = new LinkedHashMap<>();
        confirmation.put("action", wireAction(action));
        confirmation.put("tool_call_id", toolCallId);
        if (feedback != null && action != ToolConfirmation.ConfirmAction.RESUME) {
            confirmation.put("feedback", feedback);
        }
        TransportProvider.ResumeDelivery delivery = state.snapshotDriven
                ? TransportProvider.ResumeDelivery.SNAPSHOT_ONLY
                : TransportProvider.ResumeDelivery.EXISTING_STREAM;
        TransportProvider.ResumeCommand cmd = new TransportProvider.ResumeCommand(
                state.invocationRef, state.taskRef, messageId, toolCallId, wireAction(action), state.mode,
                state.clientTools, state.credentialToken, state.conversationId, delivery, confirmation);
        CompletableFuture<Void> submitted = new CompletableFuture<>();
        CallImpl call = calls.get(state.invocationRef);
        if (call != null && !state.snapshotDriven) {
            call.awaitProgress(submitted);
        }
        transport.resumeToolResult(cmd).whenComplete((snap, ex) -> {
            if (ex != null) {
                submitted.completeExceptionally(ex);
                onSubmitFailed(state, claimed);
                return;
            }
            submitted.complete(null);
            onSubmitResponded(state, claimed, snap);
        });
        return submitted;
    }

    /**
     * 续发失败：请求可能根本没送达，服务端仍在等这条确认。以服务端为准，查一次 Task，
     * 仍在等则由登记规则换上新的上下文重新投递，业务可以再次回答；查询失败则等下一次查询或恢复。
     *
     * @param state 调用状态
     * @param claimed 这次提交抢到的上下文
     */
    private void onSubmitFailed(InvocationState state, PendingConfirmation claimed) {
        claimed.markSubmitFailed();
        getInvocation(state.invocationRef);
    }

    /**
     * 续发有了响应：服务端仍在要求回答同一工具调用（没受理这份确认，或请求没落到挂起的确认上）时重新投递，
     * 否则视为已回答。
     *
     * @param state 调用状态
     * @param claimed 这次提交抢到的上下文
     * @param snap 续发响应快照
     */
    private void onSubmitResponded(InvocationState state, PendingConfirmation claimed, InvocationSnapshot snap) {
        String toolCallId = claimed.confirmation().toolCallId();
        Optional<ToolConfirmation> stillAsked = (snap == null || snap.state() != TaskState.INPUT_REQUIRED)
                ? Optional.empty()
                : snap.pendingConfirmations().stream().filter(c -> toolCallId.equals(c.toolCallId())).findFirst();
        if (state.snapshotDriven) {
            // 快照驱动：先置为已回答，再由快照投递路径按登记规则重新打开，事件顺序与首次一致。
            claimed.markAnswered();
            driveFromSnapshot(state.invocationRef, snap);
            return;
        }
        CallImpl call = calls.get(state.invocationRef);
        if (stillAsked.isPresent() && call != null) {
            call.reopen(claimed, stillAsked.get());
        } else {
            claimed.markAnswered();
        }
    }

    private static String wireAction(ToolConfirmation.ConfirmAction action) {
        return switch (action) {
            case RESUME -> "allow";
            case REJECT -> "reject";
            case CANCEL -> "cancel";
        };
    }

    /**
     * 确认到时仍未回答：抢到门后按拒绝提交，并在原调用事件流上告知业务。
     *
     * @param invocationRef 调用句柄
     * @param toolCallId 工具调用标识
     */
    private void onConfirmationTimeout(String invocationRef, String toolCallId) {
        InvocationState state = invocations.get(invocationRef);
        CallImpl call = calls.get(invocationRef);
        if (state == null || call == null) {
            return;
        }
        Optional<PendingConfirmation> claimed =
                confirmations.claim(invocationRef, toolCallId, PendingConfirmation.Claimant.TIMEOUT);
        if (claimed.isEmpty()) {
            return;
        }
        // 计时线程由全客户端共享：投递只入队（不阻塞），实际发送交给别的线程或事件线程。
        // 入队先于续发，业务看到的顺序才是"先超时通知、后续跑进展"。
        call.forwardAsync(new InvocationEvent.ToolConfirmationTimedOut(invocationRef, toolCallId,
                confirmationTimer.timeout()));
        submitConfirmation(state, claimed.get(), ToolConfirmation.ConfirmAction.REJECT,
                CONFIRMATION_TIMEOUT_FEEDBACK, "confirm-timeout-" + UUID.randomUUID())
                .whenComplete((ignored, ex) -> {
                    if (ex != null) {
                        call.forwardAsync(new InvocationEvent.ProtocolDiagnostic(invocationRef,
                                ErrorCodes.CONFIRMATION_TIMEOUT_SUBMIT_FAILED,
                                "automatic reject for toolCallId " + toolCallId + " failed: " + ex.getMessage()));
                    }
                });
    }

    @Override
    public void close() {
        confirmations.closeAll();
        confirmationTimer.close();
        transport.close();
        toolExecutor.shutdownNow();
    }

    /**
     * 解析本次请求应附带的凭证：单次覆盖优先，否则回退到客户端级 CredentialProvider。
     *
     * @param conversationId 会话标识
     * @param perRequestToken 单次请求级凭证覆盖
     * @return 对应结果
     */
    private String resolveCredential(String conversationId, String perRequestToken) {
        if (perRequestToken != null && !perRequestToken.isEmpty()) {
            return perRequestToken;
        }
        return Optional.ofNullable(credentials)
                .map(c -> c.tokenFor(conversationId))
                .orElse(null);
    }

    /**
     * effectivePolicy。
     *
     * @param conversationId String
     * @param invocationPolicy ToolExposurePolicy
     * @return effectivePolicy
     */

    private ToolExposurePolicy effectivePolicy(String conversationId, ToolExposurePolicy invocationPolicy) {
        ToolExposurePolicy conv = conversationExposure.get(conversationId);
        if (conv == null && invocationPolicy == null) {
            return ToolExposurePolicy.none();
        }
        if (conv == null) {
            return invocationPolicy;
        }
        if (invocationPolicy == null) {
            return conv;
        }
        return conv.and(invocationPolicy);
    }

    /**
     * toWireSpecs。
     *
     * @param view ToolView
     * @return toWireSpecs
     */

    private static List<ToolWireSpec> toWireSpecs(ToolView view) {
        List<ToolWireSpec> out = new ArrayList<>();
        for (LocalToolDescriptor d : view.tools()) {
            out.add(new ToolWireSpec(d.wireName(), d.description(), d.inputSchema()));
        }
        return List.copyOf(out);
    }

    private void driveClientTool(InvocationState state, InvocationEvent.ToolCall call) {
        // 007 §2「只能执行当前**可用**的工具」+「上下文过期须形成结构化记录」：
        // 暴露窗口已关闭 → 结构化拒绝并回传，绝不执行。回传而非静默丢弃，否则服务端 Task 会一直挂在等待点。
        if (state.exposureExpired()) {
            submitToolResult(state, call.toolCallId(), ToolExecutionRecord.rejected(
                    call.toolCallId(), "context_expired",
                    "tool exposure window closed at " + state.exposureExpiresAt));
            return;
        }
        // 把本次 invocation 上报的 ToolView 工具名集合传入 ctx，供 ToolDispatcher 做可见性校验（007 §3.2 步骤 3）。
        java.util.Set<String> visibleNames = new java.util.HashSet<>();
        for (ToolWireSpec spec : state.clientTools) {
            visibleNames.add(spec.name());
        }
        ToolExecutionContext ctx = new ToolExecutionContext(
                state.conversationId, state.invocationRef, state.invocationRef,
                call.deadline(), Map.of(), visibleNames);
        dispatcher.dispatch(call, ctx)
                .orTimeout(10, TimeUnit.SECONDS)
                .thenAccept(record -> submitToolResult(state, call.toolCallId(), record))
                .whenComplete((ignored, ex) -> {
                    if (ex == null) {
                        return;
                    }
                    // dispatch timed out or failed (e.g., stale inFlight entry from a previous run,
                    // toolExecutor saturated, tool execution hung) — clear the stale entry so the next
                    // dispatch for the same toolCallId gets a fresh pipeline.
                    dispatcher.clearInFlight(call.toolCallId());
                    if (state.resumeToolAtInputPoint) {
                        // 方案 A：续轮 INPUT_REQUIRED 等待点上的端侧工具超时/失败不应拉死整个调用。
                        // 把工具失败回退为 error record 走 submitToolResult，让服务端 Task 继续挂在
                        // INPUT_REQUIRED、Call 保持开放，业务仍可再次 continueInput。
                        String errMsg = (ex.getMessage() != null) ? ex.getMessage() : ex.getClass().getSimpleName();
                        submitToolResult(state, call.toolCallId(),
                                com.openjiuwen.client.tool.spi.ToolExecutionRecord.error(
                                        call.toolCallId(), "tool_execution_error", errMsg));
                    } else {
                        // 首次创建调用场景：工具失败直接失败整个调用，避免业务悬挂。
                        failCall(state.invocationRef, ex);
                    }
                });
    }

    private void submitToolResult(InvocationState state, String toolCallId,
                                  com.openjiuwen.client.tool.spi.ToolExecutionRecord record) {
        // 工具续传已了结（无论下面哪条 return 路径），清掉续轮等待点标记，避免污染下一次工具请求。
        state.resumeToolAtInputPoint = false;
        if (store.isSubmitted(toolCallId)) {
            return;
        }
        if (!resumeGuard.add(toolCallId)) {
            return; // 已有一次续传在途，避免重复提交
        }
        String observationText = renderer.render(record);
        // 由 continueInput 新建的 invocation 没有传输通道，其工具续跑只能靠返回快照驱动；
        // 由 invoke 创建的 invocation 则把帧汇回自己的事件流，业务侧仍是一条连续流。
        TransportProvider.ResumeDelivery delivery = state.snapshotDriven
                ? TransportProvider.ResumeDelivery.SNAPSHOT_ONLY
                : TransportProvider.ResumeDelivery.EXISTING_STREAM;
        TransportProvider.ResumeCommand cmd = new TransportProvider.ResumeCommand(
                state.invocationRef, state.taskRef, "msg-" + UUID.randomUUID(), toolCallId,
                observationText, state.mode, state.clientTools, state.credentialToken, state.conversationId,
                delivery);
        transport.resumeToolResult(cmd).whenComplete((snap, ex) -> {
            if (ex != null) {
                resumeGuard.remove(toolCallId); // 允许失败后重试
                if (state.snapshotDriven) {
                    failCall(state.invocationRef, ex);
                }
                return;
            }
            store.markSubmitted(toolCallId);
            if (state.snapshotDriven) {
                driveFromSnapshot(state.invocationRef, snap);
            }
        });
    }

    /**
     * 把续跑响应快照驱动到指定 invocation 的事件流（仅快照驱动型 invocation 使用）。
     *
     * @param invocationRef 调用句柄
     * @param snap 续跑响应快照
     */
    private void driveFromSnapshot(String invocationRef, InvocationSnapshot snap) {
        CallImpl call = calls.get(invocationRef);
        if (call != null) {
            call.completeFromResume(snap);
        }
    }

    /**
     * 把续跑失败结算到指定 invocation。
     *
     * @param invocationRef 调用句柄
     * @param ex 异常
     */
    private void failCall(String invocationRef, Throwable ex) {
        CallImpl call = calls.get(invocationRef);
        if (call != null) {
            call.failFromResume(ex);
        }
    }

    /**
     * 每个 invocationRef 的内部状态（含 taskRef 映射与上报的 ToolView）。
     */
    private static final class InvocationState {
        final String invocationRef;
        final String conversationId;
        final InvocationMode mode;
        final List<ToolWireSpec> clientTools;
        final String credentialToken;

        /** 幂等键：进展不确定时作为恢复线索交给业务（UNKNOWN 恢复须复用同键）。 */
        final String idempotencyKey;

        /**
         * true 表示该 invocation 由 {@code continueInput} 新建，没有传输事件流通道，
         * 其后续事件只能由续跑响应快照驱动。
         */
        final boolean snapshotDriven;

        /**
         * 本次调用生效的暴露窗口截止时刻；null 表示不过期。
         *
         * <p>在创建时定格：服务端事后请求端侧工具，须按<b>当时</b>的授权判定，
         * 而不是按此后可能已被业务改动的会话级策略。
         */
        final Instant exposureExpiresAt;
        final String treeInvocationRef;
        volatile String taskRef;

        /**
         * 标记当前是否处于"续轮 INPUT_REQUIRED 等待点 + SDK 正在自动驱动端侧工具"语义。
         *
         * <p>置位后，{@code driveClientTool} 的超时/异常分支不再 {@code failCall} 拉死整个调用，
         * 而是把工具失败回退为 {@link ToolExecutionRecord#error} 走 {@code submitToolResult}，
         * 让服务端 Task 继续挂在 INPUT_REQUIRED、Call 保持开放，业务仍可再次 {@code continueInput}。
         * 仅在 {@link #completeFromResume} 的续轮 INPUT_REQUIRED + pendingToolCall 分支置位，工具续传完成后清零。
         */
        volatile boolean resumeToolAtInputPoint;

        InvocationState(String invocationRef, String conversationId, InvocationMode mode,
                        List<ToolWireSpec> clientTools, String credentialToken, String idempotencyKey,
                        boolean snapshotDriven) {
            this(invocationRef, conversationId, mode, clientTools, credentialToken, idempotencyKey,
                    snapshotDriven, null, invocationRef);
        }

        InvocationState(String invocationRef, String conversationId, InvocationMode mode,
                        List<ToolWireSpec> clientTools, String credentialToken, String idempotencyKey,
                        boolean snapshotDriven, Instant exposureExpiresAt, String treeInvocationRef) {
            this.invocationRef = invocationRef;
            this.conversationId = conversationId;
            this.mode = mode;
            this.clientTools = clientTools;
            this.credentialToken = credentialToken;
            this.idempotencyKey = idempotencyKey;
            this.snapshotDriven = snapshotDriven;
            this.exposureExpiresAt = exposureExpiresAt;
            this.treeInvocationRef = treeInvocationRef;
        }

        boolean exposureExpired() {
            return exposureExpiresAt != null && !Instant.now().isBefore(exposureExpiresAt);
        }
    }

    /**
     * 一次调用的句柄实现：订阅 transport 上游事件，处理 client_tool 自动驱动，
     * 把面向业务的事件转发到自有 SubmissionPublisher，并在终态完成 completion。
     */
    private final class CallImpl implements InvocationCall, Flow.Subscriber<InvocationEvent> {
        /** 每批向上游申请的事件数；消费到批次的一半时补充，保持有界在途量。 */
        private static final int DEMAND_BATCH = 32;

        private final String invocationRef;
        private final String conversationId;
        private final Flow.Publisher<CallTreeSnapshot> callTreePublisher;
        private final String treeInvocationRef;
        private final java.util.concurrent.SubmissionPublisher<InvocationEvent> downstream =
                new java.util.concurrent.SubmissionPublisher<>();
        private final CompletableFuture<InvocationSnapshot> completion = new CompletableFuture<>();
        private final CompletableFuture<Handle> accepted = new CompletableFuture<>();
        private final StringBuilder output = new StringBuilder();
        private final java.util.concurrent.atomic.AtomicBoolean finished =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean pendingClientTool =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        private volatile Flow.Subscription subscription;
        private volatile TaskState lastState = TaskState.SUBMITTED;

        /** 计时线程交办、待投递的事件；由事件线程或结算前补投，保持与服务端事件的先后顺序。 */
        private final java.util.Queue<InvocationEvent> deferred = new java.util.concurrent.ConcurrentLinkedQueue<>();

        /** 已提交、等待服务端下一个进展事件的确认回答。 */
        private final java.util.Queue<CompletableFuture<Void>> awaitingProgress =
                new java.util.concurrent.ConcurrentLinkedQueue<>();

        /** 进展不确定的原因；非空表示本次调用以"不确定"结算而非终态。 */
        private volatile String uncertainReason;
        private int consumedSinceRequest;

        CallImpl(String invocationRef, String conversationId, Flow.Publisher<CallTreeSnapshot> callTreePublisher) {
            this(invocationRef, conversationId, callTreePublisher, invocationRef);
        }

        CallImpl(String invocationRef, String conversationId, Flow.Publisher<CallTreeSnapshot> callTreePublisher,
                String treeInvocationRef) {
            this.invocationRef = invocationRef;
            this.conversationId = conversationId;
            this.callTreePublisher = callTreePublisher;
            this.treeInvocationRef = treeInvocationRef;
        }

        @Override
        public String invocationRef() {
            return invocationRef;
        }

        @Override
        public String conversationId() {
            return conversationId;
        }

        @Override
        public CompletionStage<Handle> accepted() {
            return accepted;
        }

        @Override
        public Flow.Publisher<InvocationEvent> events() {
            return downstream;
        }

        @Override
        public Flow.Publisher<CallTreeSnapshot> callTree() {
            return callTreePublisher;
        }

        @Override
        public CompletionStage<InvocationSnapshot> completion() {
            return completion;
        }

        @Override
        public void close() {
            // 幂等关闭：取消上游订阅、关闭下游 publisher。不影响服务端 Task 状态，不抛异常。
            try {
                if (subscription != null) {
                    subscription.cancel();
                }
            } catch (IllegalStateException | NullPointerException ignore) {
                // AutoCloseable 契约：close 不抛异常。
            }
            transport.closeObservation(treeInvocationRef);
            retireConfirmations();
            if (!finished.get()) {
                finishExceptionally(new CancellationException(
                        "local observation closed by caller; server Task was not cancelled"));
            }
            calls.remove(invocationRef, this);
            invocations.remove(invocationRef);
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            // 有界 demand：不再 request(Long.MAX_VALUE)，让上游可感知本地消费速度。
            subscription.request(DEMAND_BATCH);
        }

        @Override
        public void onNext(InvocationEvent event) {
            replenishDemand();
            // 先补投计时线程交办的事件，业务看到的顺序与服务端进展一致。
            drainDeferred();
            // JDK 17 基线：不使用 switch 的类型模式匹配（Java 21 才转正），改用 instanceof 模式。
            if (event instanceof InvocationEvent.Accepted a) {
                onAccepted(a);
            } else if (event instanceof InvocationEvent.StatusChanged s) {
                onStatusChanged(s);
            } else if (event instanceof InvocationEvent.ContentDelta d) {
                output.append(d.text());
                forward(d);
            } else if (event instanceof InvocationEvent.InputRequired ir) {
                onInputRequired(ir);
            } else if (event instanceof InvocationEvent.ToolConfirmationRequired tc) {
                lastState = TaskState.INPUT_REQUIRED;
                // 新的确认说明服务端处理过此前的提交；已提交、尚无结果的同一工具调用再次到达是重复，不算进展。
                String toolCallId = tc.confirmation().toolCallId();
                if (!confirmations.isAwaitingResult(invocationRef, toolCallId)) {
                    ackProgress(toolCallId);
                }
                onConfirmation(tc.confirmation());
            } else if (event instanceof InvocationEvent.ToolConfirmationTimedOut timedOut) {
                forward(timedOut);
            } else if (event instanceof InvocationEvent.ProtocolDiagnostic diagnostic) {
                forward(diagnostic);
            } else if (event instanceof InvocationEvent.ProgressUncertain pu) {
                // 记录恢复线索。Gateway 正常关流时由 onComplete 按既有契约结算；
                // Runtime 会紧随一个 onError，使 completion 异常完成，不伪造 Task 终态。
                lastState = (pu.lastKnownState() != null) ? pu.lastKnownState() : TaskState.UNKNOWN;
                uncertainReason = pu.reason();
                forward(pu);
            } else if (event instanceof InvocationEvent.Completed c) {
                onCompleted(c);
            } else if (event instanceof InvocationEvent.Failed f) {
                ackProgress(null);
                forward(f);
                settle(TaskState.FAILED, f.errorCode(), f.message());
            } else {
                // 理论不可达：所有 InvocationEvent 子类型均已覆盖。
                throw new IllegalStateException("unexpected event: " + event);
            }
        }

        private void onAccepted(InvocationEvent.Accepted a) {
            InvocationState state = invocations.get(invocationRef);
            if (state != null) {
                state.taskRef = a.diagnosticTaskRef();
            }
            // 结算 accepted() future（Handle 携带诊断用 taskRef）。
            if (!accepted.isDone()) {
                accepted.complete(new Handle(invocationRef, conversationId, a.diagnosticTaskRef()));
            }
            forward(a);
        }

        private void onStatusChanged(InvocationEvent.StatusChanged s) {
            lastState = s.state();
            if (s.state() != TaskState.INPUT_REQUIRED) {
                ackProgress(null);
            }
            forward(s);
            if (s.terminal()) {
                settle(s.state(), null, null);
            }
        }

        private void onInputRequired(InvocationEvent.InputRequired ir) {
            InvocationState state = invocations.get(invocationRef);
            InvocationEvent.ToolCall tc = ir.toolCall();
            if (tc != null && state != null) {
                // client_tool：由 SDK 自动就地执行并续传，不打扰业务。
                pendingClientTool.set(true);
                driveClientTool(state, tc);
            } else {
                // 需要用户补充输入：转发给业务，由其调用 continueInput。
                lastState = TaskState.INPUT_REQUIRED;
                forward(ir);
            }
        }

        private void onCompleted(InvocationEvent.Completed c) {
            ackProgress(null);
            if (c.outputText() != null) {
                output.setLength(0);
                output.append(c.outputText());
            }
            forward(c);
            settle(TaskState.COMPLETED, null, null);
        }

        @Override
        public void onError(Throwable throwable) {
            if (accepted.isDone() && !accepted.isCompletedExceptionally()) {
                // Task 已受理后这里只能说明 Client 失去观察能力，不能伪造服务端 FAILED 终态。
                finishExceptionally(throwable);
            } else {
                // taskId 尚未取得时创建本身失败，保持既有“创建失败快照”契约。
                String code = ClassifiedError.codeOf(throwable);
                forward(new InvocationEvent.Failed(invocationRef, code, throwable.getMessage(),
                        ClassifiedError.retryableOf(throwable)));
                settle(TaskState.FAILED, code, throwable.getMessage());
            }
        }

        @Override
        public void onComplete() {
            // 上游流结束但未到终态：以最后已知状态兜底完成（不制造额外失败，也不悬挂）。
            if (!finished.get()) {
                settle(lastState, null, null);
            }
        }

        private void replenishDemand() {
            Flow.Subscription s = subscription;
            if (s == null) {
                return;
            }
            if (++consumedSinceRequest >= DEMAND_BATCH / 2) {
                consumedSinceRequest = 0;
                s.request(DEMAND_BATCH / 2);
            }
        }

        /**
         * 登记并投递一条护栏确认。重复到达（首次事件与恢复快照都带）只投递一次；
         * 提交后服务端又要求回答同一工具调用、或提交失败而服务端仍在等时，重新投递。
         *
         * @param confirmation 编解码器产出的确认内容
         */
        private void onConfirmation(ToolConfirmation confirmation) {
            ToolConfirmation effective = withDeadline(confirmation);
            if (confirmations.register(invocationRef, effective)) {
                deliver(effective);
            }
        }

        /**
         * 续发响应表明服务端仍在等这次提交所回答的确认：换上新的上下文并重新投递。
         *
         * @param claimed 这次提交抢到的上下文
         * @param confirmation 服务端当前下发的确认内容
         */
        void reopen(PendingConfirmation claimed, ToolConfirmation confirmation) {
            ToolConfirmation effective = withDeadline(confirmation);
            if (confirmations.reopen(claimed, effective)) {
                deliver(effective);
            }
        }

        private ToolConfirmation withDeadline(ToolConfirmation confirmation) {
            return confirmationTimer.enabled()
                    ? confirmation.withDeadline(confirmation.receivedAt().plus(confirmationTimer.timeout()))
                    : confirmation;
        }

        private void deliver(ToolConfirmation confirmation) {
            forward(new InvocationEvent.ToolConfirmationRequired(invocationRef, confirmation));
            if (confirmationTimer.enabled()) {
                String toolCallId = confirmation.toolCallId();
                confirmationTimer.schedule(invocationRef, toolCallId,
                        () -> onConfirmationTimeout(invocationRef, toolCallId));
            }
        }

        /**
         * 登记一个等待服务端下一个进展事件的确认回答。
         *
         * @param submitted 回答的受理结果
         */
        void awaitProgress(CompletableFuture<Void> submitted) {
            awaitingProgress.add(submitted);
        }

        private void failAwaitingProgress(Throwable failure) {
            CompletableFuture<Void> submitted;
            while ((submitted = awaitingProgress.poll()) != null) {
                submitted.completeExceptionally(failure);
            }
        }

        private void ackProgress(String exceptToolCallId) {
            confirmations.markProgress(invocationRef, exceptToolCallId);
            CompletableFuture<Void> submitted;
            while ((submitted = awaitingProgress.poll()) != null) {
                submitted.complete(null);
            }
        }

        private void retireConfirmations() {
            confirmations.closeInvocation(invocationRef);
            confirmationTimer.cancelInvocation(invocationRef);
        }

        /**
         * 有待处理 client_tool 返回 true。
         *
         * @return 有待处理 client_tool 返回 true
         */
        boolean hasPendingClientTool() {
            return pendingClientTool.get();
        }

        /**
         * 在"等待输入"点结算本调用：业务已通过 {@code continueInput} 把后续交给新的 invocationRef，
         * 本句柄不会再收到任何事件。以非终态 INPUT_REQUIRED 结算，避免调用方悬挂。
         */
        void settleAtInputPoint() {
            settle(TaskState.INPUT_REQUIRED, null, null);
        }

        void acceptExistingTask(String taskRef) {
            if (!accepted.isDone()) {
                accepted.complete(new Handle(invocationRef, conversationId, taskRef));
                forward(new InvocationEvent.Accepted(invocationRef, taskRef, conversationId));
            }
        }

        /**
         * continueInput 续跑 unary 响应成功：把响应快照转为面向业务的事件投递到新 Call 的事件流，
         * 并据此完成 completion（006 §3.4.1：新 invocationRef 的 events/completion 复用同一 Task 后续投影）。
         *
         * @param snap 续跑响应快照
         */
        void completeFromResume(InvocationSnapshot snap) {
            if (finished.get()) {
                return;
            }
            InvocationState state = invocations.get(invocationRef);
            String taskRef = (state != null && state.taskRef != null)
                    ? state.taskRef : snap.diagnosticTaskRef();
            if (!accepted.isDone()) {
                accepted.complete(new Handle(invocationRef, conversationId, taskRef));
                forward(new InvocationEvent.Accepted(invocationRef, taskRef, conversationId));
            }
            TaskState st = (snap.state() != null) ? snap.state() : TaskState.UNKNOWN;
            lastState = st;
            String text = snap.outputText();
            // 必须累积到 output：settle 用它组装 completion() 结算快照的 outputText。
            // 只 forward 事件而不累积，会让快照驱动的 invocation（continueInput 及其内部工具续跑）
            // 拿到 outputText=null 的 completion，业务侧表现为"续轮结果为空"。
            if (text != null) {
                output.setLength(0);
                output.append(text);
            }
            if (st == TaskState.INPUT_REQUIRED) {
                handleResumeInputRequired(state, snap, text);
                return;
            }
            if (forwardResumeStateEvent(st, snap, text)) {
                // ASYNC 非终态：保持 Call 未完成，等待业务后续 getInvocation，不结算。
                return;
            }
            settle(st, snap.errorCode(), snap.message());
        }

        void completeFromQuery(InvocationSnapshot snap) {
            if (finished.get()) {
                return;
            }
            completeFromResume(snap);
        }

        /**
         * 续跑响应到达 INPUT_REQUIRED：投递等待点事件，并按是否有 client_tool 分流。
         *
         * @param state 内部状态，可为 null
         * @param snap 续跑响应快照
         * @param text 累积后的输出文本
         */
        private void handleResumeInputRequired(InvocationState state, InvocationSnapshot snap, String text) {
            // 等待点之前的正文单独作为增量投递；终态分支不这样做，避免与 Completed 携带的文本重复。
            if (text != null && !text.isEmpty()) {
                forward(new InvocationEvent.ContentDelta(invocationRef, text));
            }
            forward(new InvocationEvent.StatusChanged(invocationRef, TaskState.INPUT_REQUIRED, false));
            if (!snap.pendingConfirmations().isEmpty()) {
                // 护栏确认：等业务或超时回答，调用保持打开。
                snap.pendingConfirmations().forEach(this::onConfirmation);
                return;
            }
            InvocationEvent.ToolCall tc = snap.pendingToolCall();
            if (tc != null && state != null) {
                // 续轮里服务端又要求端侧工具：仍由 SDK 自动执行并续传，业务不感知（FRZ-1）。
                // 置位 resumeToolAtInputPoint：此处工具若超时/失败，按方案 A 回退工具结果而非拉死 Call，
                // 让服务端 Task 继续挂在 INPUT_REQUIRED，业务仍可再次 continueInput。
                pendingClientTool.set(true);
                state.resumeToolAtInputPoint = true;
                driveClientTool(state, tc);
            } else {
                forward(new InvocationEvent.InputRequired(invocationRef, null, null));
                settle(TaskState.INPUT_REQUIRED, null, null);
            }
        }

        /**
         * 续跑响应到达非 INPUT_REQUIRED 状态：按状态类型投递对应事件。
         *
         * @param st 任务状态
         * @param snap 续跑响应快照
         * @param text 累积后的输出文本
         * @return ASYNC 非终态返回 true（保持 Call 未完成，跳过 settle）；其余返回 false
         */
        private boolean forwardResumeStateEvent(TaskState st, InvocationSnapshot snap, String text) {
            if (st == TaskState.COMPLETED) {
                forward(new InvocationEvent.Completed(invocationRef, text));
                return false;
            }
            if (st == TaskState.FAILED) {
                String code = (snap.errorCode() != null) ? snap.errorCode() : ErrorCodes.AGENT_ERROR;
                forward(new InvocationEvent.Failed(invocationRef, code, snap.message()));
                return false;
            }
            if (st.isTerminal()) {
                forward(new InvocationEvent.StatusChanged(invocationRef, st, true));
                return false;
            }
            forward(new InvocationEvent.StatusChanged(invocationRef, st, false));
            if (text != null && !text.isEmpty()) {
                forward(new InvocationEvent.ContentDelta(invocationRef, text));
            }
            InvocationState state = invocations.get(invocationRef);
            if (state != null && state.mode == InvocationMode.ASYNC) {
                return true;
            }
            uncertainReason = "strict unary SendMessage returned non-terminal state " + st;
            forward(new InvocationEvent.ProgressUncertain(invocationRef, st, uncertainReason));
            return false;
        }

        /**
         * continueInput 续跑失败：以 transport_error 终态完成新 Call。
         *
         * @param ex 异常
         */
        void failFromResume(Throwable ex) {
            if (accepted.isDone() && !accepted.isCompletedExceptionally()) {
                // 续轮关联的 Task 已受理；续传/观察失败不等于服务端 Task FAILED。
                finishExceptionally(ex);
                return;
            }
            String code = ClassifiedError.codeOf(ex);
            forward(new InvocationEvent.Failed(invocationRef, code, ex.getMessage(),
                    ClassifiedError.retryableOf(ex)));
            settle(TaskState.FAILED, code, ex.getMessage());
        }

        /**
         * 交办一条事件，由事件线程或另一个线程投递，调用方不受业务消费速度影响。
         *
         * <p>用于计时线程这种共享资源上的投递：业务订阅者积压时，投递（含发布者内部加锁）会一直等下去，
         * 在计时线程上做会拖死同一客户端所有调用的超时兜底。事件在下一个服务端事件之前、
         * 以及调用结算之前一定会被补投，不会因为服务端很快给出后续进展而丢失。
         *
         * @param event 事件
         */
        void forwardAsync(InvocationEvent event) {
            deferred.add(event);
            CompletableFuture.runAsync(this::drainDeferred).exceptionally(failure -> {
                LOG.warning("failed to deliver " + event.getClass().getSimpleName() + " on " + invocationRef
                        + ": " + failure.getMessage());
                return null;
            });
        }

        private void drainDeferred() {
            InvocationEvent event;
            while ((event = deferred.poll()) != null) {
                forward(event);
            }
        }

        private void forward(InvocationEvent event) {
            try {
                downstream.submit(event);
            } catch (IllegalStateException ignored) {
                // 关闭与查询补发事件可能并发发生；调用快照仍应正常完成。
            }
        }

        private void settle(TaskState state, String errorCode, String message) {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            TaskState settled = (state != null) ? state : TaskState.UNKNOWN;
            // 兜底：若未收到 Accepted 就终态，以异常完成 accepted，避免业务永远阻塞。
            if (!accepted.isDone()) {
                accepted.completeExceptionally(new IllegalStateException(
                        "call terminated before accepted: state=" + settled
                                + (errorCode != null ? ", errorCode=" + errorCode : "")));
            }
            InvocationState is = invocations.get(invocationRef);
            String taskRef = (is != null) ? is.taskRef : null;
            String materializedOutput = currentOutputText(treeInvocationRef)
                    .orElse(output.length() > 0 ? output.toString() : null);
            InvocationSnapshot snapshot = new InvocationSnapshot(
                    invocationRef, settled, settled.isTerminal(), taskRef, null,
                    materializedOutput, errorCode, message,
                    recoveryHint(is, taskRef).orElse(null), currentCallTree(treeInvocationRef).orElse(null),
                    confirmations.pending(invocationRef));
            retireConfirmations();
            drainDeferred();
            // 终态也是"服务端有进展"：等待受理结果的提交回调不能悬挂。
            ackProgress(null);
            completion.complete(snapshot);
            downstream.close();
            if (subscription != null) {
                subscription.cancel();
            }
            if (settled.isTerminal()) {
                calls.remove(invocationRef, this);
                retainTerminalInvocation(invocationRef);
            }
        }

        private void finishExceptionally(Throwable failure) {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            if (!accepted.isDone()) {
                accepted.completeExceptionally(failure);
            }
            retireConfirmations();
            drainDeferred();
            // 调用以异常结束：等待受理结果的提交回调跟着异常完成，不留悬挂的 future。
            failAwaitingProgress(failure);
            completion.completeExceptionally(failure);
            downstream.closeExceptionally(failure);
            if (subscription != null) {
                subscription.cancel();
            }
            calls.remove(invocationRef, this);
            retainTerminalInvocation(invocationRef);
        }

        /**
         * 进展不确定时给出结构化恢复线索：告诉业务"该查还是该以同键重发"，而不是让它自己猜。
         *
         * @param is 内部状态，可为 null
         * @param taskRef 诊断任务引用，可为 null
         * @return 恢复线索；进展确定时为空
         */
        private Optional<InvocationSnapshot.Recovery> recoveryHint(InvocationState is, String taskRef) {
            String reason = uncertainReason;
            if (reason == null) {
                return Optional.empty();
            }
            // 已有 taskRef → Task 确已创建，重发会造重复，只能查询；
            // 无 taskRef → 创建未被确认，须以同幂等键、同正文重发，由网关幂等回放取回原 Task。
            InvocationSnapshot.Recovery.Action action;
            if (taskRef != null) {
                action = InvocationSnapshot.Recovery.Action.QUERY_INVOCATION;
            } else if (reason.contains("runtime create outcome unknown")) {
                action = InvocationSnapshot.Recovery.Action.MANUAL_RECONCILIATION;
            } else {
                action = InvocationSnapshot.Recovery.Action.RETRY_CREATE_SAME_KEY;
            }
            return Optional.of(new InvocationSnapshot.Recovery(reason, conversationId,
                    (is != null) ? is.idempotencyKey : null, action));
        }
    }

    private void retainTerminalInvocation(String invocationRef) {
        terminalInvocations.add(invocationRef);
        while (terminalInvocations.size() > MAX_RETAINED_TERMINAL_INVOCATIONS) {
            String expired = terminalInvocations.poll();
            if (expired != null) {
                invocations.remove(expired);
            }
        }
    }
}
