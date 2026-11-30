/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Session Toolkit.
 *
 * <p>生命周期：Agent创建新session开始，到所有session协程结束
 *
 * <p>在结束后，MultiSessionToolkit所有内容
 *
 * <p>Agent 可以通过以下工具操控协程
 * <ol>
 *   <li>create_new_sessions — 接收一个任务描述的列表，对列表里每一个任务，创建一个agent实例，
 *       并通过Runner运行该agent，同时把session信息记录在self.sessions中</li>
 *   <li>cancel_session — 根据session_id取消对应协程</li>
 *   <li>list_all_sessions — 查看所有协程信息</li>
 * </ol>
 *
 * <p>协程管理原则：
 * <ol>
 *   <li>协程创建后，任务信息保存在self.sessions中</li>
 *   <li>协程取消后，对应信息需要同步在self.sessions中</li>
 *   <li>某一协程结束后，会调用notify方法，通过AgentWebSocketServer将消息推送出去</li>
 * </ol>
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.multi_session_toolkits}.
 *
 * <p><b>Async → sync:</b> Python declared the toolkit methods {@code async def} and
 * used {@code asyncio} for concurrency. Per the translation rules these Java
 * methods are synchronous. Parallel sub-agent execution is preserved through a
 * bounded {@link ExecutorService} + {@link Semaphore}; each sub-agent runs on a
 * worker thread and the toolkit method blocks until the result is available.
 *
 * @since 0.2.5
 */
public class MultiSessionToolkit {

    private static final Logger LOG = LoggerFactory.getLogger(MultiSessionToolkit.class);

    private final String sessionId;
    private final String channelId;
    private final String requestId;
    private final List<SessionTask> sessions = new ArrayList<>();
    private final Map<String, Future<?>> tasks = new ConcurrentHashMap<>();
    private final ReActAgentConfig subAgentConfig;
    private final int maxConcurrentTasks;
    private final double taskTimeoutSeconds;
    private final Semaphore semaphore;
    private final ExecutorService executor;

    /**
     * Initialize MultiSessionToolkit for a session.
     *
     * @param sessionId           Parent session/conversation identifier.
     * @param channelId           Channel ID for routing notify messages back to parent.
     * @param requestId           Request ID for message routing.
     * @param subAgentConfig      Configuration for sub-agents.
     * @param maxConcurrentTasks  Maximum number of concurrent tasks (default: 10).
     * @param taskTimeout         Timeout for each task in seconds (default: 300.0).
     */
    public MultiSessionToolkit(String sessionId, String channelId, String requestId,
            ReActAgentConfig subAgentConfig, int maxConcurrentTasks, double taskTimeout) {
        this.sessionId = sessionId;
        this.channelId = channelId;
        this.requestId = requestId;
        this.subAgentConfig = subAgentConfig;
        this.maxConcurrentTasks = maxConcurrentTasks;
        this.taskTimeoutSeconds = taskTimeout;
        this.semaphore = new Semaphore(maxConcurrentTasks);
        this.executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("multi-session-worker-", 0).factory());
        LOG.info("[MultiSessionToolkit] 初始化 parent_session_id={} channel_id={} request_id={} "
                + "max_concurrent={} timeout={}s", sessionId, channelId, requestId,
                maxConcurrentTasks, taskTimeout);
    }

    /**
     * Create and return a sub-agent instance. Override in subclass.
     *
     * @return a configured {@link ReActAgent}
     */
    public ReActAgent getSubAgent() {
        LOG.debug("[MultiSessionToolkit] get_sub_agent 创建子 agent");
        AgentCard agentCard = AgentCard.builder().name("spawn_sub_agent").build();
        ReActAgent agent = new ReActAgent(agentCard);
        agent.configure(subAgentConfig);
        List<Object> mcpTools = McpToolkits.getMcpTools();
        for (Object mcpToolObj : mcpTools) {
            if (!(mcpToolObj instanceof Tool mcpTool)) {
                continue;
            }
            Runner.resourceMgr().addTool(mcpTool, null);
            agent.getAbilityManager().add(mcpTool.getCard());
        }
        LOG.debug("[MultiSessionToolkit] get_sub_agent 完成 mcp_tools_count={}", mcpTools.size());
        return agent;
    }

    /**
     * Run agent and call notify on completion (success/cancel/error/timeout).
     *
     * <p>This runs synchronously on the calling thread (which, for the spawned
     * sub-agent, is a worker thread from {@link #executor}). The concurrency
     * cap is enforced by {@link #semaphore}; the per-task timeout mirrors
     * Python's {@code asyncio.wait_for} via a nested {@link Future} with
     * {@link Future#get(long, TimeUnit)}. On timeout the worker future is
     * cancelled (interrupting the agent run where possible) and an ERROR
     * notification is sent.
     *
     * @param subSessionId the spawned session id
     * @param description  the task description
     * @param agent        the sub-agent instance
     * @param inputs       the agent inputs
     */
    private void runAndNotify(String subSessionId, String description, ReActAgent agent,
            Map<String, Object> inputs) {
        String preview = description.length() > 80 ? description.substring(0, 80) + "..." : description;
        LOG.debug("[MultiSessionToolkit] _run_and_notify 开始 session_id={} description={}",
                subSessionId, preview);
        SessionTask task = new SessionTask();
        task.setSessionId(subSessionId);
        task.setDescription(description);
        task.setStatus(Status.RUNNING);
        task.setResult("");
        synchronized (sessions) {
            sessions.add(task);
        }

        // 发送初始 running 状态通知
        sendTaskNotification(subSessionId, Status.RUNNING, "", "");

        try {
            semaphore.acquire();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            updateSession(subSessionId, Status.CANCELLED, "任务已取消");
            sendTaskNotification(subSessionId, Status.CANCELLED, "", "任务已取消");
            return;
        }
        Future<Object> agentFuture = null;
        try {
            // Run the blocking agent invocation on a nested virtual thread and
            // enforce the per-task timeout via Future.get(timeout).
            agentFuture = executor.submit(() -> Runner.runAgent(agent, inputs, subSessionId, null));
            Object rawResult;
            try {
                long timeoutMs = (long) (taskTimeoutSeconds * 1000L);
                rawResult = agentFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                agentFuture.cancel(true);
                String timeoutMsg = String.format("任务超时（超过 %.0f 秒）", taskTimeoutSeconds);
                LOG.warn("[MultiSessionToolkit] 协程超时 session_id={} timeout={}s",
                        subSessionId, taskTimeoutSeconds);
                updateSession(subSessionId, Status.ERROR, timeoutMsg);
                notify(subSessionId, Status.ERROR, "", timeoutMsg);
                return;
            } catch (java.util.concurrent.ExecutionException ee) {
                throw ee.getCause() != null ? ee.getCause() : ee;
            }
            String resultStr;
            if (rawResult instanceof Map<?, ?> resultMap) {
                Object out = resultMap.get("output");
                resultStr = out != null ? String.valueOf(out) : "";
            } else {
                resultStr = rawResult != null ? String.valueOf(rawResult) : "";
            }
            LOG.info("[MultiSessionToolkit] 协程完成 session_id={} status=completed result_len={}",
                    subSessionId, resultStr.length());
            updateSession(subSessionId, Status.COMPLETED, resultStr);
            notify(subSessionId, Status.COMPLETED, resultStr, "");
        } catch (java.util.concurrent.CancellationException ce) {
            LOG.info("[MultiSessionToolkit] 协程已取消 session_id={}", subSessionId);
            updateSession(subSessionId, Status.CANCELLED, "任务已取消");
            notify(subSessionId, Status.CANCELLED, "", "");
        } catch (Throwable e) {
            String errStr = String.valueOf(e.getMessage());
            LOG.error("[MultiSessionToolkit] 协程异常 session_id={} error={}", subSessionId, errStr, e);
            updateSession(subSessionId, Status.ERROR, errStr);
            notify(subSessionId, Status.ERROR, "", errStr);
        } finally {
            semaphore.release();
            tasks.remove(subSessionId);
            LOG.debug("[MultiSessionToolkit] _run_and_notify 结束 session_id={} 剩余协程数={}",
                    subSessionId, tasks.size());
        }
    }

    /**
     * Update session task status in {@link #sessions}.
     *
     * @param subSessionId the session id to update
     * @param status       the new status
     * @param result       the result text (default {@code ""})
     */
    private void updateSession(String subSessionId, Status status, String result) {
        synchronized (sessions) {
            for (SessionTask st : sessions) {
                if (subSessionId.equals(st.getSessionId())) {
                    st.setStatus(status);
                    st.setResult(result == null ? "" : result);
                    LOG.debug("[MultiSessionToolkit] _update_session session_id={} status={}",
                            subSessionId, status.getValue());
                    break;
                }
            }
        }
    }

    /**
     * 发送任务状态通知到前端（不包含最终汇总逻辑）。
     *
     * @param subSessionId the spawned session id
     * @param status       the task status
     * @param result       the result text (default {@code ""})
     * @param error        the error text (default {@code ""})
     */
    @SuppressWarnings("unchecked")
    private void sendTaskNotification(String subSessionId, Status status, String result, String error) {
        String description = "";
        int index = 0;
        int total;
        synchronized (sessions) {
            total = sessions.size();
            for (int i = 0; i < sessions.size(); i++) {
                SessionTask s = sessions.get(i);
                if (subSessionId.equals(s.getSessionId())) {
                    description = s.getDescription() == null ? "" : s.getDescription();
                    index = i;
                    break;
                }
            }
        }

        // 前端 SubtaskStatus: 'running' | 'completed' | 'error'
        String payloadStatus;
        String message;
        if (status == Status.RUNNING) {
            payloadStatus = "running";
            message = "";
        } else if (status == Status.COMPLETED) {
            payloadStatus = "completed";
            message = (result == null || result.isEmpty()) ? "" : result;
        } else { // ERROR, CANCELLED
            payloadStatus = "error";
            if (status == Status.CANCELLED) {
                message = (error == null || error.isEmpty()) ? "任务已取消" : error;
            } else {
                message = (error == null || error.isEmpty()) ? "任务执行失败" : error;
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.session_result");
        payload.put("session_id", subSessionId);
        payload.put("description", description);
        payload.put("status", payloadStatus);
        payload.put("index", index + 1);
        payload.put("total", total);
        payload.put("result", message);
        payload.put("is_parallel", true);

        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("request_id", requestId);
        msg.put("channel_id", channelId);
        msg.put("session_id", sessionId);
        msg.put("payload", payload);
        msg.put("is_complete", false);

        LOG.debug("[MultiSessionToolkit] _send_task_notification session_id={} status={} index={}/{}",
                subSessionId, payloadStatus, index + 1, total);
        sendPush(msg);
    }

    /**
     * Send subtask update via AgentWebSocketServer. Called on completion
     * (success/cancel/error/timeout).
     *
     * @param subSessionId the spawned session id
     * @param status       the task status
     * @param result       the result text (default {@code ""})
     * @param error        the error text (default {@code ""})
     */
    public void notify(String subSessionId, Status status, String result, String error) {
        // 发送单个任务的状态更新
        sendTaskNotification(subSessionId, status, result, error);

        // 检查是否所有任务都已完成，如果是则发送最终汇总
        if (allTasksDone()) {
            String sessionResultSummary = "后台会话任务均已完成：\n";
            synchronized (sessions) {
                for (SessionTask st : sessions) {
                    sessionResultSummary += "\nsession_id: " + st.getSessionId() + "\n"
                            + "description: " + st.getDescription() + "\n"
                            + "result: " + st.getResult() + "\n";
                }
            }

            // TODO: jiuwenswarm.server.agent_ws_server.AgentWebSocketServer is not
            //  yet translated to Java. The original Python fetches the parent agent
            //  wrapper via server.get_agent_manager().get_agent_nowait(channel_id)
            //  (falling back to server.get_agent()) and runs run_agent_streaming to
            //  produce a final consolidated answer that is pushed as chat.final.
            //  Until the WS server + agent manager API is ported, we send the raw
            //  summary as the final output.
            LOG.error("[MultiSessionToolkit] notify 无法获取 agent 实例，使用原始汇总 "
                    + "channel_id={} session_id={}", channelId, sessionId);
            String finalOutput = sessionResultSummary;

            Map<String, Object> resultContent = new LinkedHashMap<>();
            resultContent.put("output", finalOutput);
            resultContent.put("result_type", "answer");

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_type", "chat.final");
            payload.put("task_id", sessionId);
            payload.put("content", resultContent);

            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("request_id", requestId);
            msg.put("channel_id", channelId);
            msg.put("session_id", sessionId);
            msg.put("payload", payload);
            msg.put("is_complete", true);
            sendPush(msg);
        }
    }

    /**
     * Create sub-agent sessions for each task description.
     *
     * @param taskDescriptions the list of task descriptions
     * @return a status message describing created/failed sessions
     */
    public String createNewSessions(List<String> taskDescriptions) {
        LOG.info("[MultiSessionToolkit] create_new_sessions 开始 parent_session_id={} 任务数={}",
                sessionId, taskDescriptions.size());
        List<String> created = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        for (int i = 0; i < taskDescriptions.size(); i++) {
            String taskDescription = taskDescriptions.get(i);
            String subSessionId = "spawn_" + System.nanoTime() + "_" + tokenHex(4);
            String preview = taskDescription.length() > 60
                    ? taskDescription.substring(0, 60) + "..." : taskDescription;
            LOG.debug("[MultiSessionToolkit] 创建协程 [{}/{}] session_id={} description={}",
                    i + 1, taskDescriptions.size(), subSessionId, preview);
            try {
                ReActAgent agent = getSubAgent();
                Map<String, Object> inputs = new LinkedHashMap<>();
                inputs.put("conversation_id", subSessionId);
                inputs.put("query", taskDescription);
                Future<?> future = executor.submit(() -> {
                    try {
                        runAndNotify(subSessionId, taskDescription, agent, inputs);
                    } catch (Exception ex) {
                        // runAndNotify already handled status; just log
                        LOG.debug("[MultiSessionToolkit] worker exited session_id={} error={}",
                                subSessionId, ex.getMessage());
                    }
                });
                tasks.put(subSessionId, future);
                created.add(subSessionId);
            } catch (Exception e) {
                String errorMsg = "创建任务失败: " + e.getMessage();
                LOG.error("[MultiSessionToolkit] 创建协程失败 [{}/{}] description={} error={}",
                        i + 1, taskDescriptions.size(), preview, e.getMessage());
                failed.add(taskDescription.substring(0, Math.min(40, taskDescription.length()))
                        + "... - " + errorMsg);
            }
        }

        String resultMsg = String.format("已创建 %d 个协程", created.size());
        if (!created.isEmpty()) {
            resultMsg += ": " + String.join(", ", created);
        }
        if (!failed.isEmpty()) {
            resultMsg += String.format("\n创建失败 %d 个: ", failed.size()) + String.join("; ", failed);
        }

        LOG.info("[MultiSessionToolkit] create_new_sessions 完成 成功={} 失败={}",
                created.size(), failed.size());
        return resultMsg;
    }

    /**
     * Cancel a running session by session_id.
     *
     * @param subSessionId the session id to cancel
     * @return a status message
     */
    public String cancelSession(String subSessionId) {
        LOG.info("[MultiSessionToolkit] cancel_session 请求 parent_session_id={} target_session_id={}",
                sessionId, subSessionId);
        Future<?> task = tasks.get(subSessionId);
        if (task == null) {
            LOG.warn("[MultiSessionToolkit] cancel_session 未找到 session_id={} 当前协程: {}",
                    subSessionId, tasks.keySet());
            return "未找到 session_id=" + subSessionId;
        }
        if (task.isDone()) {
            LOG.info("[MultiSessionToolkit] cancel_session session_id={} 已结束，无需取消", subSessionId);
            return "session_id=" + subSessionId + " 已结束";
        }
        task.cancel(true);
        try {
            task.get();
        } catch (Exception ignored) {
            // expected on cancellation
        }
        LOG.info("[MultiSessionToolkit] cancel_session 已取消 session_id={}", subSessionId);
        return "已取消 session_id=" + subSessionId;
    }

    /**
     * List all session tasks with status.
     *
     * @return a multi-line string, one per session
     */
    public String listAllSessions() {
        LOG.debug("[MultiSessionToolkit] list_all_sessions parent_session_id={} 协程数={}",
                sessionId, sessions.size());
        synchronized (sessions) {
            if (sessions.isEmpty()) {
                return "暂无协程";
            }
            List<String> lines = new ArrayList<>();
            for (SessionTask st : sessions) {
                lines.add(st.getSessionId() + " | " + st.getDescription() + " | "
                        + st.getStatus().getValue() + " | " + st.getResult());
            }
            return String.join("\n", lines);
        }
    }

    /**
     * Return tools for registration in Runner.
     *
     * <p>Mirrors Python {@code get_tools()}. Each tool is a {@link LocalFunction}
     * wrapping a {@link ToolCard} built from the verbatim name/description and
     * the JSON-schema-style {@code input_params}.
     *
     * @return a list of tool objects ({@link LocalFunction})
     */
    public List<Object> getTools() {
        List<Object> tools = new ArrayList<>();

        // session_new
        Map<String, Object> newInputParams = new LinkedHashMap<>();
        newInputParams.put("type", "object");
        Map<String, Object> newProperties = new LinkedHashMap<>();
        Map<String, Object> taskDescriptionsParam = new LinkedHashMap<>();
        taskDescriptionsParam.put("type", "array");
        taskDescriptionsParam.put("items", Map.of("type", "string"));
        taskDescriptionsParam.put("description", "任务描述列表");
        newProperties.put("task_descriptions", taskDescriptionsParam);
        newInputParams.put("properties", newProperties);
        newInputParams.put("required", Collections.singletonList("task_descriptions"));
        ToolCard newCard = ToolCard.builder()
                .id("session_new")
                .name("session_new")
                .description("创建多个协程任务。接收任务描述列表，每个任务创建一个子 agent 并异步运行。"
                        + "协程完成后会通过 notify 发送结果。")
                .inputParams(newInputParams)
                .build();
        tools.add(new LocalFunction(newCard,
                inputs -> createNewSessions(asStringList(inputs.get("task_descriptions")))));

        // session_cancel
        Map<String, Object> cancelInputParams = new LinkedHashMap<>();
        cancelInputParams.put("type", "object");
        Map<String, Object> cancelProperties = new LinkedHashMap<>();
        Map<String, Object> sessionIdParam = new LinkedHashMap<>();
        sessionIdParam.put("type", "string");
        sessionIdParam.put("description", "要取消的协程 session_id");
        cancelProperties.put("session_id", sessionIdParam);
        cancelInputParams.put("properties", cancelProperties);
        cancelInputParams.put("required", Collections.singletonList("session_id"));
        ToolCard cancelCard = ToolCard.builder()
                .id("session_cancel")
                .name("session_cancel")
                .description("根据 session_id 取消正在运行的协程。")
                .inputParams(cancelInputParams)
                .build();
        tools.add(new LocalFunction(cancelCard,
                inputs -> cancelSession(asString(inputs.get("session_id")))));

        // session_list
        Map<String, Object> listInputParams = new LinkedHashMap<>();
        listInputParams.put("type", "object");
        listInputParams.put("properties", new LinkedHashMap<>());
        ToolCard listCard = ToolCard.builder()
                .id("session_list")
                .name("session_list")
                .description("查看所有协程列表及其状态（session_id | description | status | result）。")
                .inputParams(listInputParams)
                .build();
        tools.add(new LocalFunction(listCard, inputs -> listAllSessions()));

        return tools;
    }

    /**
     * 判断是否所有任务都已结束（包括 COMPLETED、ERROR、CANCELLED）。
     *
     * @return {@code true} when every session task is in a terminal state
     */
    public boolean allTasksDone() {
        synchronized (sessions) {
            for (SessionTask s : sessions) {
                if (s.getStatus() != Status.COMPLETED
                        && s.getStatus() != Status.ERROR
                        && s.getStatus() != Status.CANCELLED) {
                    return false;
                }
            }
            return true;
        }
    }

    // ---------- helpers ----------

    /**
     * Push a message to the WebSocket server.
     *
     * <p>TODO: {@code jiuwenswarm.server.agent_ws_server.AgentWebSocketServer.send_push}
     * is not yet translated to Java. The WebSocket push path for subtask
     * notifications is not wired up. When {@code AgentWebSocketServer} is ported,
     * replace this stub with {@code AgentWebSocketServer.getInstance().sendPush(msg)}.
     *
     * @param msg push message map
     */
    @SuppressWarnings("unchecked")
    private void sendPush(Map<String, Object> msg) {
        LOG.warn("[MultiSessionToolkit] sendPush is a stub; AgentWebSocketServer not available. "
                + "event_type={} session_id={}",
                msg.get("payload") instanceof Map<?, ?> p ? p.get("event_type") : "?",
                msg.get("session_id"));
    }

    /**
     * Coerce an arbitrary object into a {@code List<String>}.
     *
     * @param o the object to coerce
     * @return a list of strings (empty when not a list)
     */
    private static List<String> asStringList(Object o) {
        List<String> out = new ArrayList<>();
        if (!(o instanceof List<?> list)) {
            if (o != null) {
                out.add(String.valueOf(o));
            }
            return out;
        }
        for (Object item : list) {
            out.add(item == null ? "" : String.valueOf(item));
        }
        return out;
    }

    /**
     * Coerce an arbitrary object into a string.
     *
     * @param o the object to coerce
     * @return the string value, or {@code ""}
     */
    private static String asString(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * Generate a hex token of the given byte length.
     *
     * @param nBytes number of random bytes
     * @return a lowercase hex string
     */
    private static String tokenHex(int nBytes) {
        byte[] buf = new byte[nBytes];
        new SecureRandom().nextBytes(buf);
        StringBuilder sb = new StringBuilder(nBytes * 2);
        for (byte b : buf) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    // ---------- inner types ----------

    /**
     * Task status enum.
     *
     * <p>Mirrors Python {@code Status(str, Enum)}.
     */
    public enum Status {
        RUNNING("running"),
        COMPLETED("completed"),
        CANCELLED("cancelled"),
        ERROR("error");

        private final String value;

        Status(String value) {
            this.value = value;
        }

        /**
         * Get the wire value of this status.
         *
         * @return the status string
         */
        public String getValue() {
            return value;
        }

        /**
         * Resolve a status from its wire value.
         *
         * @param value the wire value
         * @return the matching status, or {@code null} when unknown
         */
        public static Status fromValue(String value) {
            for (Status s : values()) {
                if (s.value.equals(value)) {
                    return s;
                }
            }
            return null;
        }
    }

    /**
     * Session task record.
     *
     * <p>Mirrors Python {@code SessionTask(BaseModel)} (plain Java POJO, no
     * Lombok).
     */
    public static final class SessionTask {
        private String sessionId;
        private String description;
        private Status status;
        private String result = "";

        /** session_id. */
        public String getSessionId() {
            return sessionId;
        }

        /** session_id. */
        public void setSessionId(String sessionId) {
            this.sessionId = sessionId;
        }

        /** description. */
        public String getDescription() {
            return description;
        }

        /** description. */
        public void setDescription(String description) {
            this.description = description;
        }

        /** status. */
        public Status getStatus() {
            return status;
        }

        /** status. */
        public void setStatus(Status status) {
            this.status = status;
        }

        /** result (default {@code ""}). */
        public String getResult() {
            return result;
        }

        /** result. */
        public void setResult(String result) {
            this.result = result;
        }
    }
}
