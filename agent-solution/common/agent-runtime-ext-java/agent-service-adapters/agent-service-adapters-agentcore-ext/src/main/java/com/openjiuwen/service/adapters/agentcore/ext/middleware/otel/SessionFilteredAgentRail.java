/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.extensions.tracerotel.OtelRail;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventBridge;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventCollector;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * AgentSessionApi-filtered delegating rail. The engine fires callbacks on every rail registered on
 * the shared agent instance regardless of session, so this rail only delegates to its
 * private {@link OtelRail} when the callback's session matches the bound conversation id.
 * It also carries the http root span: {@code beforeInvoke} makes it current (so the chain
 * root joins the same trace) and {@code afterInvoke} closes the bridge scope after the
 * delegate finished the chain span. Every hook is fully guarded and never throws.
 *
 * @since 2026-08-07
 */
public class SessionFilteredAgentRail extends AgentRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(SessionFilteredAgentRail.class);
    private static final Set<String> WARNED_SESSIONS = ConcurrentHashMap.newKeySet();

    private final String conversationId;
    private final Pattern derivedSuffix;
    private final String subPrefix;
    private final OtelRail delegate;
    private final Span httpSpan;
    private final EgressContextStash.Local localStash;
    private final AuditEventCollector localAudit;
    private final TraceContextCarrier localCarrier;
    private final String agentId;
    private final String agentInstanceUuid;

    /**
     * Immutable request context snapshot used when a callback is resumed on a
     * different worker thread. OTel Context is thread-local, while model/tool
     * callbacks may be dispatched asynchronously by the agent runtime.
     */
    private volatile Context invocationContext;
    private Scope bridgeScope;
    private volatile String pendingQuery;

    public SessionFilteredAgentRail(String conversationId, OtelRail delegate, Span httpSpan) {
        this(conversationId, delegate, httpSpan, null, null, null, null, null);
    }

    /**
     * Binds fixed local observation dependencies without changing session matching or rail semantics.
     *
     * @param conversationId bound conversation id
     * @param delegate observation rail
     * @param httpSpan HTTP parent span, or null
     * @param localStash instance egress context stash, or null for legacy mode
     * @param localAudit instance audit collector, or null
     * @param localCarrier instance trace carrier, or null
     * @param agentId agent logical identity (AgentCard id), or null/blank for legacy mode
     */
    public SessionFilteredAgentRail(String conversationId, OtelRail delegate, Span httpSpan,
            EgressContextStash.Local localStash, AuditEventCollector localAudit, TraceContextCarrier localCarrier,
            String agentId) {
        this(conversationId, delegate, httpSpan, localStash, localAudit, localCarrier, agentId, null);
    }

    /**
     * Binds fixed local observation dependencies and per-object agent identity.
     *
     * @param conversationId bound conversation id
     * @param delegate observation rail
     * @param httpSpan HTTP parent span, or null
     * @param localStash instance egress context stash, or null for legacy mode
     * @param localAudit instance audit collector, or null
     * @param localCarrier instance trace carrier, or null
     * @param agentId agent logical identity (AgentCard id), or null/blank for legacy mode
     * @param agentInstanceUuid UUID allocated for the hosted agent object, or null/blank for legacy mode
     */
    SessionFilteredAgentRail(String conversationId, OtelRail delegate, Span httpSpan,
            EgressContextStash.Local localStash, AuditEventCollector localAudit, TraceContextCarrier localCarrier,
            String agentId, String agentInstanceUuid) {
        this.conversationId = conversationId;
        this.delegate = delegate;
        this.httpSpan = httpSpan;
        this.localStash = localStash;
        this.localAudit = localAudit;
        this.localCarrier = localCarrier;
        this.agentId = agentId;
        this.agentInstanceUuid = agentInstanceUuid;
        this.derivedSuffix = Pattern.compile("^" + Pattern.quote(conversationId) + "_[0-9]+$");
        this.subPrefix = conversationId + "_sub_";
        setPriority(0);
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        safe(ctx, () -> {
            if (httpSpan != null || localStash != null || hasAgentId() || hasAgentInstanceUuid()) {
                Context parent = httpSpan == null ? Context.current() : httpSpan.storeInContext(Context.root());
                if (localStash != null) {
                    parent = parent.with(TurnIndexSpanProcessor.HOSTED_OBSERVATION, true);
                    // A target without trajectory must not inherit another target's carrier.
                    parent = parent.with(TurnIndexSpanProcessor.LOCAL_CARRIER, localCarrier);
                }
                if (hasAgentId()) {
                    parent = parent.with(AgentInstanceIdSpanProcessor.CTX_AGENT_ID, agentId);
                }
                if (hasAgentInstanceUuid()) {
                    parent = parent.with(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID, agentInstanceUuid);
                }
                // Keep a snapshot in addition to the worker-thread scope. The
                // scope is sufficient only while callbacks stay on this thread;
                // the snapshot lets every later callback restore the Agent
                // identity before OtelRail creates its span.
                invocationContext = parent;
                bridgeScope = parent.makeCurrent();
            }
            if (ctx.getInputs() instanceof InvokeInputs inputs) {
                pendingQuery = inputs.getQuery() == null ? null : String.valueOf(inputs.getQuery());
            }
            delegate.beforeInvoke(ctx);
        });
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        safe(ctx, () -> {
            try {
                withInvocationContext(() -> delegate.afterInvoke(ctx));
            } finally {
                Scope scope = bridgeScope;
                bridgeScope = null;
                invocationContext = null;
                if (scope != null) {
                    scope.close();
                }
            }
            auditExchange(ctx);
        });
        // 注意：不在此清理 EgressContextStash——中断型委托（a2a_delegate）的出站发生在
        // 本次 invoke 结束之后（orchestrator/coordinator 驱动），此时清理会丢失父上下文。
        // 清理点在 http 请求收尾（HttpRequestSpanFilter 移除桥接条目处）。
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        safe(ctx, () -> withInvocationContext(() -> delegate.beforeModelCall(ctx)));
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        safe(ctx, () -> withInvocationContext(() -> delegate.afterModelCall(ctx)));
    }

    @Override
    public void onModelException(AgentCallbackContext ctx) {
        safe(ctx, () -> withInvocationContext(() -> delegate.onModelException(ctx)));
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        safe(ctx, () -> {
            withInvocationContext(() -> {
                // 委托调用随后在 coordinator 线程出站（无线程上下文），暂存 chain 上下文
                // 供 OtelRemoteAgentCallerDecorator 以会话 id 取回，使 dispatch span 同 trace
                if (localStash == null) {
                    EgressContextStash.put(conversationId, Context.current());
                } else {
                    localStash.put(conversationId, Context.current());
                }
                delegate.beforeToolCall(ctx);
            });
        });
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        safe(ctx, () -> withInvocationContext(() -> delegate.afterToolCall(ctx)));
        auditTool(ctx, "finish");
    }

    @Override
    public void onToolException(AgentCallbackContext ctx) {
        safe(ctx, () -> withInvocationContext(() -> delegate.onToolException(ctx)));
        auditTool(ctx, "error");
    }

    private boolean hasAgentId() {
        return agentId != null && !agentId.isBlank();
    }

    private boolean hasAgentInstanceUuid() {
        return agentInstanceUuid != null && !agentInstanceUuid.isBlank();
    }

    /**
     * Runs a callback with the request's OTel context restored on the current
     * thread. {@code Context} is immutable and safe to retain; only the
     * temporary scope is thread-bound.
     *
     * @param action callback body to run under the request context; when no request
     *               context was captured it runs on the ambient context unchanged
     */
    private void withInvocationContext(Runnable action) {
        Context context = invocationContext;
        if (context == null) {
            action.run();
            return;
        }
        try (Scope ignored = context.makeCurrent()) {
            action.run();
        }
    }

    // 审计问答摘要：bridge 未注册（trajectory 未启用）时 no-op；rail 按请求绑定，实例字段安全
    private void auditExchange(AgentCallbackContext ctx) {
        try {
            AgentSessionApi session = ctx.getSession();
            if (session == null || session.getSessionId() == null
                    || !(ctx.getInputs() instanceof InvokeInputs inputs)) {
                return;
            }
            Object result = inputs.getResult();
            String answer = result != null ? String.valueOf(result) : "";
            if (localStash == null) {
                AuditEventBridge.recordExchange(session.getSessionId(), pendingQuery, answer);
                return;
            }
            if (localAudit != null) {
                localAudit.recordExchange(session.getSessionId(), pendingQuery, answer);
            }
        } catch (IllegalStateException | NullPointerException | ClassCastException e) {
            LOGGER.warn("audit exchange event failed: {}", e.getClass().getSimpleName());
        }
    }

    // 审计工具事件：rail 无耗时来源，elapsedMs 取 0（不虚报）；未启用 trajectory 时桥为 no-op
    private void auditTool(AgentCallbackContext ctx, String status) {
        try {
            // 与委托一致先判会话匹配——共享 agent 上每个 rail 都会收到全部会话的回调，
            // 不匹配直接跳过（否则一次工具调用被 N 个绑定 rail 重复记录）
            if (!matches(ctx)) {
                return;
            }
            AgentSessionApi session = ctx.getSession();
            if (session == null || session.getSessionId() == null
                    || !(ctx.getInputs() instanceof ToolCallInputs inputs)) {
                return;
            }
            if (localStash == null) {
                AuditEventBridge.recordToolCall(session.getSessionId(), inputs.getToolName(), status, 0L);
                AuditEventBridge.recordToolDecision(session.getSessionId(), inputs.getToolName(), status, 0L,
                        summarize(inputs.getToolArgs()));
                return;
            }
            if (localAudit != null) {
                localAudit.recordToolCall(session.getSessionId(), inputs.getToolName(), status, 0L);
                localAudit.recordToolDecision(session.getSessionId(), inputs.getToolName(), status, 0L,
                        summarize(inputs.getToolArgs()));
            }
        } catch (IllegalStateException | NullPointerException | ClassCastException e) {
            LOGGER.warn("audit tool event failed: {}", e.getClass().getSimpleName());
        }
    }

    private static String summarize(Object args) {
        if (args == null) {
            return "";
        }
        String text = String.valueOf(args);
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    private void safe(AgentCallbackContext ctx, Runnable action) {
        try {
            if (!matches(ctx)) {
                return;
            }
            action.run();
        } catch (IllegalStateException | IllegalArgumentException | NullPointerException
                | ClassCastException | UnsupportedOperationException e) {
            // 故障隔离：覆盖 OTel/Jackson 常见运行时异常，rail 失效不阻断 agent 执行
            LOGGER.warn("otel rail delegation failed: {}", e.getClass().getSimpleName());
        }
    }

    private boolean matches(AgentCallbackContext ctx) {
        AgentSessionApi session = ctx.getSession();
        if (session == null || session.getSessionId() == null) {
            return false;
        }
        String sessionId = session.getSessionId();
        boolean matched = conversationId.equals(sessionId)
                || sessionId.startsWith(subPrefix)
                || derivedSuffix.matcher(sessionId).matches();
        if (!matched && WARNED_SESSIONS.add(conversationId + " <- " + sessionId)) {
            LOGGER.warn("otel rail session mismatch: bound={} callback={}", conversationId, sessionId);
        }
        return matched;
    }
}
