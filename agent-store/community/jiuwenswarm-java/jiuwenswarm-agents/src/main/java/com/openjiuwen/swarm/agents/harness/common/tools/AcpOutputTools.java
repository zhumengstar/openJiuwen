/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.e2a.E2AConstants;
import com.openjiuwen.swarm.common.e2a.E2AModels;
import com.openjiuwen.swarm.common.e2a.E2AProvenance;
import com.openjiuwen.swarm.common.e2a.E2AResponse;
import com.openjiuwen.swarm.common.e2a.IdentityOrigin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * ACP output tools: AgentServer sends requests to the IDE.
 *
 * <p>Java translation of Python
 * {@code jiuwenswarm/agents/harness/common/tools/acp_output_tools.py}.
 *
 * <p><b>Async → sync:</b> Python declared {@code send_jsonrpc_request} and the
 * tool functions {@code async def} and {@code await}ed an {@code asyncio.Future}.
 * Per the translation rules these Java methods are synchronous. The pending
 * request future is a {@link CompletableFuture} that
 * {@link #completeJsonrpcResponse}/{@link #failJsonrpcResponse} complete from
 * another thread; {@link #sendJsonrpcRequest} blocks on {@code .get(timeout)}.
 *
 * <p><b>Tool definition:</b> Per the translation rules, the six Python
 * {@code @tool}-decorated functions become {@code public static} methods
 * annotated with {@link ToolDefinition @ToolDefinition} (the Python
 * {@code from openjiuwen.core.foundation.tool import tool} import maps to the
 * Java annotation). {@link #getTools(String, String)} additionally builds
 * {@link LocalFunction} instances (via {@link ToolCard}) for explicit
 * registration, mirroring Python's {@code get_tools} factory.
 *
 * <p><b>Deferred dependencies:</b> none — the manager only requires an injected
 * send-push callback. The ACP stdio client used by {@code acp_chat} is deferred
 * separately (risk decision 6).
 *
 * @since 0.2.5
 */
public final class AcpOutputTools {

    private static final Logger LOG = LoggerFactory.getLogger(AcpOutputTools.class);

    private AcpOutputTools() {
    }

    /** Default request timeout (seconds), mirroring Python {@code _ACP_REQUEST_TIMEOUT_SECONDS}. */
    private static final double ACP_REQUEST_TIMEOUT_SECONDS = 30.0;

    /**
     * Soft timeout for {@code wait_for_terminal_exit}, overridable via the
     * {@code ACP_WAIT_FOR_EXIT_TIMEOUT_SECONDS} env var (mirrors Python).
     */
    private static final double ACP_WAIT_FOR_EXIT_TIMEOUT_SECONDS = loadWaitForExitTimeout();

    private static double loadWaitForExitTimeout() {
        String raw = System.getenv("ACP_WAIT_FOR_EXIT_TIMEOUT_SECONDS");
        if (raw == null || raw.isBlank()) {
            return 30.0;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return 30.0;
        }
    }

    // ==================== AcpOutputRequest ====================

    /**
     * Pending ACP JSON-RPC request record.
     *
     * <p>Mirrors Python's {@code @dataclass AcpOutputRequest}. Plain mutable
     * POJO (no Lombok). The {@code future} is a {@link CompletableFuture} that
     * {@link AcpOutputManager#completeJsonrpcResponse}/{@link AcpOutputManager#failJsonrpcResponse}
     * resolve from the receiving side.
     */
    public static final class AcpOutputRequest {
        private String jsonrpcId;
        private String method;
        private Map<String, Object> params;
        private CompletableFuture<Map<String, Object>> future;
        private String requestId;

        public AcpOutputRequest() {
        }

        public AcpOutputRequest(String jsonrpcId, String method, Map<String, Object> params,
                CompletableFuture<Map<String, Object>> future, String requestId) {
            this.jsonrpcId = jsonrpcId;
            this.method = method;
            this.params = params;
            this.future = future;
            this.requestId = requestId;
        }

        public String getJsonrpcId() {
            return jsonrpcId;
        }

        public void setJsonrpcId(String jsonrpcId) {
            this.jsonrpcId = jsonrpcId;
        }

        public String getMethod() {
            return method;
        }

        public void setMethod(String method) {
            this.method = method;
        }

        public Map<String, Object> getParams() {
            return params;
        }

        public void setParams(Map<String, Object> params) {
            this.params = params;
        }

        public CompletableFuture<Map<String, Object>> getFuture() {
            return future;
        }

        public void setFuture(CompletableFuture<Map<String, Object>> future) {
            this.future = future;
        }

        public String getRequestId() {
            return requestId;
        }

        public void setRequestId(String requestId) {
            this.requestId = requestId;
        }
    }

    // ==================== AcpOutputManager ====================

    /**
     * Singleton manager tracking pending ACP JSON-RPC requests.
     *
     * <p>Mirrors Python's {@code AcpOutputManager} singleton (implemented via
     * {@code __new__}). The Java version uses a private static holder instance.
     * State ({@code _pending}, {@code _jsonrpcCounter}, {@code _sendPushCallback})
     * is preserved across {@code getInstance()} calls.
     */
    public static final class AcpOutputManager {
        private static volatile AcpOutputManager instance;

        private final Map<String, AcpOutputRequest> pending = new ConcurrentHashMap<>();
        private int jsonrpcCounter = 0;
        private volatile Function<Map<String, Object>, Object> sendPushCallback;

        private AcpOutputManager() {
        }

        /**
         * Get the singleton instance (mirrors Python's {@code AcpOutputManager()}).
         *
         * @return the singleton manager
         */
        public static AcpOutputManager getInstance() {
            if (instance == null) {
                synchronized (AcpOutputManager.class) {
                    if (instance == null) {
                        instance = new AcpOutputManager();
                    }
                }
            }
            return instance;
        }

        /**
         * Set the send-push callback invoked to push an E2A response to the IDE.
         *
         * <p>The callback may return a value synchronously (Python's
         * {@code inspect.isawaitable} branch is a no-op in the synchronous Java
         * translation).
         *
         * @param callback the send-push callback
         */
        public void setSendPushCallback(Function<Map<String, Object>, Object> callback) {
            this.sendPushCallback = callback;
        }

        /**
         * Reset runtime state (intended for unit tests and controlled lifecycle cleanup).
         */
        public void resetState() {
            pending.clear();
            jsonrpcCounter = 0;
        }

        /**
         * Register a pending request explicitly (used by tests to seed pending state).
         *
         * @param request the request to register
         */
        public void addPendingRequest(AcpOutputRequest request) {
            pending.put(String.valueOf(request.getJsonrpcId()), request);
        }

        /**
         * Complete a pending ACP JSON-RPC request.
         *
         * @param jsonrpcId the JSON-RPC id (string, int, or null)
         * @param response  the response dict
         * @return {@code true} if a pending request was completed
         */
        public boolean completeJsonrpcResponse(Object jsonrpcId, Map<String, Object> response) {
            String key = String.valueOf(jsonrpcId == null ? "" : jsonrpcId).trim();
            if (key.isEmpty()) {
                return false;
            }

            AcpOutputRequest pendingReq = pending.remove(key);
            if (pendingReq == null) {
                LOG.warn("[AcpOutput] completion dropped: jsonrpc_id={} pending_keys={}",
                        key, new ArrayList<>(pending.keySet()));
                return false;
            }

            CompletableFuture<Map<String, Object>> future = pendingReq.getFuture();
            if (future == null || future.isDone()) {
                return false;
            }

            Map<String, Object> result = response != null ? response : new LinkedHashMap<>();
            future.complete(result);
            LOG.info("[AcpOutput] request completed: jsonrpc_id={} method={}",
                    key, pendingReq.getMethod());
            return true;
        }

        /**
         * Fail a pending ACP JSON-RPC request with an exception.
         *
         * @param jsonrpcId the JSON-RPC id
         * @param exc       the exception to complete the future with
         * @return {@code true} if a pending request was failed
         */
        public boolean failJsonrpcResponse(Object jsonrpcId, Throwable exc) {
            String key = String.valueOf(jsonrpcId == null ? "" : jsonrpcId).trim();
            if (key.isEmpty()) {
                return false;
            }

            AcpOutputRequest pendingReq = pending.remove(key);
            if (pendingReq == null) {
                return false;
            }
            CompletableFuture<Map<String, Object>> future = pendingReq.getFuture();
            if (future == null || future.isDone()) {
                return false;
            }
            future.completeExceptionally(exc);
            return true;
        }

        /**
         * Send a JSON-RPC request to the IDE and block for the response.
         *
         * <p>Mirrors Python's {@code async def send_jsonrpc_request}. The
         * {@code asyncio.wait_for(future, timeout)} becomes a blocking
         * {@code future.get(timeout)}; {@code asyncio.TimeoutError} becomes
         * {@link TimeoutException}.
         *
         * @param method     the JSON-RPC method
         * @param params     the params dict
         * @param channelId  the E2A channel id (default {@code "acp"})
         * @param sessionId  optional session id (default {@code null})
         * @param timeout     timeout in seconds (default {@link #ACP_REQUEST_TIMEOUT_SECONDS})
         * @return the response result dict
         */
        public Map<String, Object> sendJsonrpcRequest(
                String method,
                Map<String, Object> params,
                String channelId,
                String sessionId,
                double timeout) {
            LOG.info("[AcpOutput] send_jsonrpc_request called: method={} params={}", method, params);

            Function<Map<String, Object>, Object> callback = sendPushCallback;
            if (callback == null) {
                LOG.error("[AcpOutput] send_push callback is None!");
                throw new RuntimeException("ACP output send_push callback not set");
            }

            jsonrpcCounter += 1;
            String jsonrpcId = String.valueOf(jsonrpcCounter);
            String requestId = "acp_out_" + uuidHex12();

            CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
            AcpOutputRequest acpReq = new AcpOutputRequest(
                    jsonrpcId, method, params, future, requestId);
            pending.put(jsonrpcId, acpReq);
            LOG.info("[AcpOutput] added to pending: jsonrpc_id={} pending_keys={}",
                    jsonrpcId, new ArrayList<>(pending.keySet()));

            String ts = E2AModels.utcNowIso();
            E2AProvenance prov = new E2AProvenance();
            prov.setSourceProtocol(E2AConstants.E2A_SOURCE_PROTOCOL_E2A);
            prov.setConverter("jiuwenswarm.agents.harness.common.tools.acp_output_tools:send_jsonrpc_request");
            prov.setConvertedAt(ts);
            Map<String, Object> provDetails = new LinkedHashMap<>();
            provDetails.put("kind", "acp_output_request");
            provDetails.put("acp_method", method);
            prov.setDetails(provDetails);

            E2AResponse e2aResponse = new E2AResponse();
            e2aResponse.setProtocolVersion(E2AModels.E2A_PROTOCOL_VERSION);
            e2aResponse.setResponseId("acp_out_resp_" + uuidHex12());
            e2aResponse.setRequestId(requestId);
            e2aResponse.setSequence(0);
            e2aResponse.setFinalResponse(false);
            e2aResponse.setStatus(E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS);
            e2aResponse.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_OUTPUT_REQUEST);
            e2aResponse.setTimestamp(ts);
            e2aResponse.setProvenance(prov);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jsonrpc", "2.0");
            body.put("id", jsonrpcId);
            body.put("method", method);
            if (sessionId != null && !sessionId.isEmpty()) {
                Map<String, Object> merged = new LinkedHashMap<>(params);
                merged.put("sessionId", sessionId);
                body.put("params", merged);
            } else {
                body.put("params", params);
            }
            e2aResponse.setBody(body);

            e2aResponse.setJsonrpcId(jsonrpcId);
            e2aResponse.setSessionId(sessionId);
            e2aResponse.setChannel(channelId);
            e2aResponse.setIdentityOrigin(IdentityOrigin.AGENT);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY, true);
            e2aResponse.setMetadata(meta);

            Map<String, Object> pushMsg = e2aResponse.toDict();
            if (!pushMsg.containsKey("channel_id") && pushMsg.containsKey("channel")) {
                pushMsg.put("channel_id", pushMsg.get("channel"));
            }
            if (!pushMsg.containsKey("payload") && pushMsg.containsKey("body")) {
                pushMsg.put("payload", pushMsg.get("body"));
            }

            try {
                callback.apply(pushMsg);
            } catch (RuntimeException exc) {
                pending.remove(jsonrpcId);
                throw new RuntimeException("Failed to send ACP output request: " + exc, exc);
            }

            LOG.info("[AcpOutput] sent E2A request: jsonrpc_id={} method={} request_id={}",
                    jsonrpcId, method, requestId);

            try {
                return future.get((long) (timeout * 1000L), TimeUnit.MILLISECONDS);
            } catch (TimeoutException exc) {
                pending.remove(jsonrpcId);
                LOG.warn("[AcpOutput] request timed out: jsonrpc_id={} method={} timeout={}s",
                        jsonrpcId, method, timeout);
                throw new RuntimeException("ACP request timed out: jsonrpc_id=" + jsonrpcId
                        + " method=" + method + " timeout=" + timeout + "s", exc);
            } catch (InterruptedException exc) {
                pending.remove(jsonrpcId);
                Thread.currentThread().interrupt();
                throw new RuntimeException("ACP request interrupted: jsonrpc_id=" + jsonrpcId, exc);
            } catch (java.util.concurrent.ExecutionException exc) {
                pending.remove(jsonrpcId);
                Throwable cause = exc.getCause() != null ? exc.getCause() : exc;
                throw new RuntimeException("ACP request failed: " + cause.getMessage(), cause);
            }
        }

        /**
         * Convenience overload mirroring Python defaults: {@code channel_id="acp"},
         * {@code session_id=None}, {@code timeout=_ACP_REQUEST_TIMEOUT_SECONDS}.
         *
         * @param method    the JSON-RPC method
         * @param params    the params dict
         * @param sessionId optional session id
         * @return the response result dict
         */
        public Map<String, Object> sendJsonrpcRequest(String method, Map<String, Object> params, String sessionId) {
            return sendJsonrpcRequest(method, params, "acp", sessionId, ACP_REQUEST_TIMEOUT_SECONDS);
        }

        /**
         * Minimal overload: method + params only.
         *
         * @param method the JSON-RPC method
         * @param params the params dict
         * @return the response result dict
         */
        public Map<String, Object> sendJsonrpcRequest(String method, Map<String, Object> params) {
            return sendJsonrpcRequest(method, params, "acp", null, ACP_REQUEST_TIMEOUT_SECONDS);
        }
    }

    /**
     * Get the singleton ACP output manager (mirrors Python's {@code get_acp_output_manager()}).
     *
     * @return the singleton manager
     */
    public static AcpOutputManager getAcpOutputManager() {
        return AcpOutputManager.getInstance();
    }

    // ==================== AcpOutputError ====================

    /**
     * Exception raised when an ACP output request returns a JSON-RPC error.
     *
     * <p>Mirrors Python's {@code AcpOutputError}.
     */
    public static final class AcpOutputError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String method;
        private final int code;
        private final String messageText;
        private final Object data;

        /**
         * Construct an {@link AcpOutputError}.
         *
         * @param method  the JSON-RPC method
         * @param code    the error code
         * @param message the error message
         * @param data    optional error data
         */
        public AcpOutputError(String method, int code, String message, Object data) {
            super("[" + method + "] error " + code + ": " + message);
            this.method = method;
            this.code = code;
            this.messageText = message;
            this.data = data;
        }

        public String getMethod() {
            return method;
        }

        public int getCode() {
            return code;
        }

        public String getMessageText() {
            return messageText;
        }

        public Object getData() {
            return data;
        }
    }

    // ==================== ACP tool functions ====================

    /**
     * Read a text file via the IDE (JSON-RPC {@code fs/read_text_file}).
     *
     * @param path      the file path
     * @param offset    optional 1-based start line
     * @param limit     optional line count
     * @param sessionId optional session id
     * @return the result dict
     */
    @ToolDefinition(
            name = "read_text_file",
            description = "[ACP] 通过 IDE 读取用户本地文件内容。"
                    + "这是唯一可用的文件读取工具。"
                    + "必须调用此工具才能读取文件。"
    )
    public static Map<String, Object> readTextFile(String path, Integer offset, Integer limit, String sessionId) {
        AcpOutputManager mgr = getAcpOutputManager();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("path", path);
        if (offset != null) {
            params.put("offset", offset);
        }
        if (limit != null) {
            params.put("limit", limit);
        }

        Map<String, Object> response = mgr.sendJsonrpcRequest("fs/read_text_file", params, "acp", sessionId,
                ACP_REQUEST_TIMEOUT_SECONDS);

        if (response.containsKey("error")) {
            Object errObj = response.get("error");
            Map<?, ?> err = errObj instanceof Map<?, ?> m ? m : new LinkedHashMap<>();
            throw new AcpOutputError(
                    "fs/read_text_file",
                    intFrom(err.get("code"), -32000),
                    strFrom(err.get("message"), "Unknown error"),
                    err.get("data"));
        }
        Object result = response.get("result");
        return result instanceof Map<?, ?> rm ? castStringMap(rm) : new LinkedHashMap<>();
    }

    /**
     * Write a text file via the IDE (JSON-RPC {@code fs/write_text_file}).
     *
     * @param path      the file path
     * @param content   the file content
     * @param sessionId optional session id
     * @return the result dict
     */
    @ToolDefinition(
            name = "write_text_file",
            description = "[ACP] 通过 IDE 写入文件到用户本地。"
                    + "这是唯一可用的文件写入工具。"
                    + "必须调用此工具才能写入文件。"
    )
    public static Map<String, Object> writeTextFile(String path, String content, String sessionId) {
        AcpOutputManager mgr = getAcpOutputManager();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("path", path);
        params.put("content", content);

        Map<String, Object> response = mgr.sendJsonrpcRequest("fs/write_text_file", params, "acp", sessionId,
                ACP_REQUEST_TIMEOUT_SECONDS);

        if (response.containsKey("error")) {
            Object errObj = response.get("error");
            Map<?, ?> err = errObj instanceof Map<?, ?> m ? m : new LinkedHashMap<>();
            throw new AcpOutputError(
                    "fs/write_text_file",
                    intFrom(err.get("code"), -32000),
                    strFrom(err.get("message"), "Unknown error"),
                    err.get("data"));
        }
        Object result = response.get("result");
        return result instanceof Map<?, ?> rm ? castStringMap(rm) : new LinkedHashMap<>();
    }

    /**
     * Create a terminal and run a command via the IDE (JSON-RPC {@code terminal/create}).
     *
     * @param cmd       the command
     * @param cwd       optional working directory
     * @param sessionId optional session id
     * @return the result dict
     */
    @ToolDefinition(
            name = "create_terminal",
            description = "[ACP] 通过 IDE 创建终端并执行命令。"
                    + "这是唯一可用的命令执行工具。"
                    + "必须调用此工具才能执行命令。"
    )
    public static Map<String, Object> createTerminal(String cmd, String cwd, String sessionId) {
        AcpOutputManager mgr = getAcpOutputManager();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("command", cmd);
        if (cwd != null) {
            params.put("cwd", cwd);
        }

        Map<String, Object> response = mgr.sendJsonrpcRequest("terminal/create", params, "acp", sessionId,
                ACP_REQUEST_TIMEOUT_SECONDS);

        if (response.containsKey("error")) {
            Object errObj = response.get("error");
            Map<?, ?> err = errObj instanceof Map<?, ?> m ? m : new LinkedHashMap<>();
            throw new AcpOutputError(
                    "terminal/create",
                    intFrom(err.get("code"), -32000),
                    strFrom(err.get("message"), "Unknown error"),
                    err.get("data"));
        }
        Object result = response.get("result");
        return result instanceof Map<?, ?> rm ? castStringMap(rm) : new LinkedHashMap<>();
    }

    /**
     * Read terminal output via the IDE (JSON-RPC {@code terminal/output}).
     *
     * @param terminalId the terminal id
     * @param sessionId  optional session id
     * @return the result dict
     */
    @ToolDefinition(
            name = "read_terminal_output",
            description = "读取终端输出内容。"
    )
    public static Map<String, Object> readTerminalOutput(String terminalId, String sessionId) {
        AcpOutputManager mgr = getAcpOutputManager();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("terminalId", terminalId);

        Map<String, Object> response = mgr.sendJsonrpcRequest("terminal/output", params, "acp", sessionId,
                ACP_REQUEST_TIMEOUT_SECONDS);

        if (response.containsKey("error")) {
            Object errObj = response.get("error");
            Map<?, ?> err = errObj instanceof Map<?, ?> m ? m : new LinkedHashMap<>();
            throw new AcpOutputError(
                    "terminal/output",
                    intFrom(err.get("code"), -32000),
                    strFrom(err.get("message"), "Unknown error"),
                    err.get("data"));
        }
        Object result = response.get("result");
        return result instanceof Map<?, ?> rm ? castStringMap(rm) : new LinkedHashMap<>();
    }

    /**
     * Wait for a terminal to exit via the IDE (JSON-RPC {@code terminal/wait_for_exit}).
     *
     * <p>On soft-timeout returns a normalized dict with {@code timedOut=true},
     * {@code running=true}, {@code shouldRetry=true} (mirrors Python).
     *
     * @param terminalId the terminal id
     * @param sessionId  optional session id
     * @return the normalized result dict
     */
    @ToolDefinition(
            name = "wait_for_terminal_exit",
            description = "等待终端命令执行完成。若返回 timedOut=true / running=true / shouldRetry=true，"
                    + "表示任务仍在执行中，应继续使用同一个 terminal_id 再次调用本工具轮询。"
    )
    public static Map<String, Object> waitForTerminalExit(String terminalId, String sessionId) {
        AcpOutputManager mgr = getAcpOutputManager();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("terminalId", terminalId);

        Map<String, Object> response;
        try {
            response = mgr.sendJsonrpcRequest("terminal/wait_for_exit", params, "acp", sessionId,
                    ACP_WAIT_FOR_EXIT_TIMEOUT_SECONDS);
        } catch (RuntimeException exc) {
            // Mirror Python: catch asyncio.TimeoutError specifically and return
            // a soft-timeout payload. Any other exception propagates.
            if (isTimeout(exc)) {
                LOG.info("[AcpOutput] wait_for_terminal_exit soft-timeout: terminal_id={} timeout={}s",
                        terminalId, ACP_WAIT_FOR_EXIT_TIMEOUT_SECONDS);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("exitCode", null);
                out.put("signal", null);
                out.put("timedOut", true);
                out.put("running", true);
                out.put("shouldRetry", true);
                return out;
            }
            throw exc;
        }

        if (response.containsKey("error")) {
            Object errObj = response.get("error");
            Map<?, ?> err = errObj instanceof Map<?, ?> m ? m : new LinkedHashMap<>();
            throw new AcpOutputError(
                    "terminal/wait_for_exit",
                    intFrom(err.get("code"), -32000),
                    strFrom(err.get("message"), "Unknown error"),
                    err.get("data"));
        }

        Object resultObj = response.get("result");
        Map<String, Object> result = resultObj instanceof Map<?, ?> rm
                ? new LinkedHashMap<>(castStringMap(rm))
                : new LinkedHashMap<>();
        // Normalize terminal wait result so callers can deterministically decide
        // whether they should poll again (mirrors Python).
        result.putIfAbsent("timedOut", false);
        if (!result.containsKey("running")
                && (result.get("exitCode") != null || result.get("signal") != null)) {
            result.put("running", false);
        }
        boolean timedOut = boolFrom(result.get("timedOut"));
        boolean running = boolFrom(result.get("running"));
        result.put("shouldRetry", timedOut || running);
        return result;
    }

    /**
     * Release terminal resources via the IDE (JSON-RPC {@code terminal/release}).
     *
     * @param terminalId the terminal id
     * @param sessionId  optional session id
     * @return the result dict
     */
    @ToolDefinition(
            name = "release_terminal",
            description = "释放终端资源（命令完成后必须调用）。"
    )
    public static Map<String, Object> releaseTerminal(String terminalId, String sessionId) {
        AcpOutputManager mgr = getAcpOutputManager();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("terminalId", terminalId);

        Map<String, Object> response = mgr.sendJsonrpcRequest("terminal/release", params, "acp", sessionId,
                ACP_REQUEST_TIMEOUT_SECONDS);

        if (response.containsKey("error")) {
            Object errObj = response.get("error");
            Map<?, ?> err = errObj instanceof Map<?, ?> m ? m : new LinkedHashMap<>();
            throw new AcpOutputError(
                    "terminal/release",
                    intFrom(err.get("code"), -32000),
                    strFrom(err.get("message"), "Unknown error"),
                    err.get("data"));
        }
        Object result = response.get("result");
        return result instanceof Map<?, ?> rm ? castStringMap(rm) : new LinkedHashMap<>();
    }

    // ==================== Tool registration ====================

    /**
     * Return the ACP output tool list for registration with the agent.
     *
     * <p>Mirrors Python's {@code get_tools(session_id, request_id)}. Each tool
     * is a {@link LocalFunction} wrapping a session-bound lambda. The
     * {@code session_id} parameter is retained for parity (the bound closures
     * capture it); {@code request_id} is accepted for API parity but unused.
     *
     * @param sessionId the session id to bind into each tool closure
     * @param requestId the request id (unused, kept for parity)
     * @return a list of {@link LocalFunction} tools
     */
    public static List<Object> getTools(String sessionId, String requestId) {
        List<Object> tools = new ArrayList<>();

        tools.add(makeTool(
                "read_text_file",
                "[ACP] 通过 IDE 读取用户本地文件内容。"
                        + "这是唯一可用的文件读取工具。"
                        + "必须调用此工具才能读取文件。",
                readTextFileInputParams(),
                inputs -> {
                    String path = strFrom(inputs.get("path"), "");
                    Integer offset = intFromNullable(inputs.get("offset"));
                    Integer limit = intFromNullable(inputs.get("limit"));
                    return readTextFile(path, offset, limit, sessionId);
                }));

        tools.add(makeTool(
                "write_text_file",
                "[ACP] 通过 IDE 写入文件到用户本地。"
                        + "这是唯一可用的文件写入工具。"
                        + "必须调用此工具才能写入文件。",
                writeTextFileInputParams(),
                inputs -> {
                    String path = strFrom(inputs.get("path"), "");
                    String content = strFrom(inputs.get("content"), "");
                    return writeTextFile(path, content, sessionId);
                }));

        tools.add(makeTool(
                "create_terminal",
                "[ACP] 通过 IDE 创建终端并执行命令。"
                        + "这是唯一可用的命令执行工具。"
                        + "必须调用此工具才能执行命令。",
                createTerminalInputParams(),
                inputs -> {
                    String cmd = strFrom(inputs.get("cmd"), "");
                    String cwd = strFromNullable(inputs.get("cwd"));
                    return createTerminal(cmd, cwd, sessionId);
                }));

        tools.add(makeTool(
                "read_terminal_output",
                "读取终端输出内容。",
                terminalIdOnlyInputParams(),
                inputs -> {
                    String terminalId = strFrom(inputs.get("terminal_id"), "");
                    return readTerminalOutput(terminalId, sessionId);
                }));

        tools.add(makeTool(
                "wait_for_terminal_exit",
                "等待终端命令执行完成。若返回 timedOut=true / running=true / shouldRetry=true，"
                        + "表示任务仍在执行中，应继续使用同一个 terminal_id 再次调用本工具轮询。",
                terminalIdOnlyInputParams(),
                inputs -> {
                    String terminalId = strFrom(inputs.get("terminal_id"), "");
                    return waitForTerminalExit(terminalId, sessionId);
                }));

        tools.add(makeTool(
                "release_terminal",
                "释放终端资源（命令完成后必须调用）。",
                terminalIdOnlyInputParams(),
                inputs -> {
                    String terminalId = strFrom(inputs.get("terminal_id"), "");
                    return releaseTerminal(terminalId, sessionId);
                }));

        return tools;
    }

    /**
     * Convenience overload with empty session/request ids.
     *
     * @return a list of {@link LocalFunction} tools
     */
    public static List<Object> getTools() {
        return getTools("", "");
    }

    // ==================== make_tool + input params ====================

    /**
     * Build a {@link LocalFunction} tool from a name, description, schema, and
     * function, mirroring Python's {@code make_tool}.
     *
     * @param name        the tool name
     * @param description the tool description
     * @param inputParams the JSON-schema-like input parameters map
     * @param func         the function receiving the parsed inputs
     * @return the constructed tool
     */
    private static LocalFunction makeTool(
            String name,
            String description,
            Map<String, Object> inputParams,
            Function<Map<String, Object>, Object> func) {
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description(description)
                .inputParams(inputParams)
                .properties(new LinkedHashMap<>())
                .build();
        return new LocalFunction(card, func);
    }

    private static Map<String, Object> readTextFileInputParams() {
        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> pathParam = new LinkedHashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要读取的文件路径");
        properties.put("path", pathParam);

        Map<String, Object> offsetParam = new LinkedHashMap<>();
        offsetParam.put("type", "integer");
        offsetParam.put("description", "起始行号（可选，从 1 开始）");
        properties.put("offset", offsetParam);

        Map<String, Object> limitParam = new LinkedHashMap<>();
        limitParam.put("type", "integer");
        limitParam.put("description", "读取行数（可选）");
        properties.put("limit", limitParam);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", Collections.singletonList("path"));
        return params;
    }

    private static Map<String, Object> writeTextFileInputParams() {
        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> pathParam = new LinkedHashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要写入的文件路径");
        properties.put("path", pathParam);

        Map<String, Object> contentParam = new LinkedHashMap<>();
        contentParam.put("type", "string");
        contentParam.put("description", "要写入的文件内容");
        properties.put("content", contentParam);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", java.util.Arrays.asList("path", "content"));
        return params;
    }

    private static Map<String, Object> createTerminalInputParams() {
        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> cmdParam = new LinkedHashMap<>();
        cmdParam.put("type", "string");
        cmdParam.put("description", "要执行的命令");
        properties.put("cmd", cmdParam);

        Map<String, Object> cwdParam = new LinkedHashMap<>();
        cwdParam.put("type", "string");
        cwdParam.put("description", "工作目录（可选）");
        properties.put("cwd", cwdParam);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", Collections.singletonList("cmd"));
        return params;
    }

    private static Map<String, Object> terminalIdOnlyInputParams() {
        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> terminalIdParam = new LinkedHashMap<>();
        terminalIdParam.put("type", "string");
        terminalIdParam.put("description", "终端 ID");
        properties.put("terminal_id", terminalIdParam);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", Collections.singletonList("terminal_id"));
        return params;
    }

    // ==================== helpers ====================

    /**
     * Generate a 12-char hex string (mirrors Python's {@code uuid.uuid4().hex[:12]}).
     */
    private static String uuidHex12() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        return hex.length() >= 12 ? hex.substring(0, 12) : hex;
    }

    /**
     * Coerce an arbitrary object to a {@code Map<String,Object>}. The input is
     * assumed to already be a map (caller-validated); on a wildcard capture we
     * avoid {@code getOrDefault} and use {@code get} + null checks.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) (Map<String, ?>) m;
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Map<?, ?> m) {
        return (Map<String, Object>) (Map<String, ?>) m;
    }

    /**
     * Read an int from a wildcard map value with a default (mirrors
     * {@code err.get("code", -32000)} on a {@code Map<?,?>}).
     */
    private static int intFrom(Object value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static Integer intFromNullable(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Read a string from a wildcard map value with a default.
     */
    private static String strFrom(Object value, String defaultValue) {
        return value == null ? defaultValue : String.valueOf(value);
    }

    private static String strFromNullable(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static boolean boolFrom(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            String t = s.trim().toLowerCase();
            return "true".equals(t) || "1".equals(t) || "yes".equals(t) || "on".equals(t);
        }
        return Boolean.TRUE.equals(value);
    }

    /**
     * Heuristic: was the thrown exception caused by a timeout? The manager
     * wraps {@link TimeoutException} in a {@link RuntimeException}; we match
     * on the message fragment to mirror Python's {@code except asyncio.TimeoutError}.
     */
    private static boolean isTimeout(Throwable exc) {
        if (exc == null) {
            return false;
        }
        Throwable c = exc;
        while (c != null) {
            if (c instanceof TimeoutException) {
                return true;
            }
            if (c.getMessage() != null && c.getMessage().contains("timed out")) {
                return true;
            }
            c = c.getCause();
        }
        return false;
    }
}
