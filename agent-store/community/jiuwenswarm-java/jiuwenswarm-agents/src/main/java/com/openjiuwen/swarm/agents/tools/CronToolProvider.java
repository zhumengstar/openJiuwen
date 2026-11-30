/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.tools.CronToolBackend;
import com.openjiuwen.harness.tools.CronToolContext;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Cron tools backed by the owning Gateway scheduler runtime. */
public final class CronToolProvider implements SwarmToolProvider {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(new DaemonThreadFactory());

    @Override
    public String id() {
        return "swarm.cron";
    }

    @Override
    public int order() {
        return 50;
    }

    @Override
    public List<Tool> createTools(SwarmToolContext context) {
        CronToolBackend backend = context.runtimeBindings().cronBackend();
        if (backend == null) {
            return List.of();
        }
        List<Tool> tools = new java.util.ArrayList<>(List.of(
                ToolSupport.contextFunction("swarm.cron.list", "cron_list_jobs", "List scheduled jobs.",
                        ToolSupport.schema(Map.of("include_disabled", Map.of("type", "boolean")), List.of()),
                        (input, kwargs) -> call(() -> Map.of("jobs",
                                backend.listJobs(!Boolean.FALSE.equals(input.get("include_disabled")))))),
                ToolSupport.contextFunction("swarm.cron.create", "cron_create_job", "Create a scheduled job.",
                        ToolSupport.schema(jobProperties(), List.of("name", "cron_expr", "description")),
                        (input, kwargs) -> call(() -> backend.createJob(
                                new LinkedHashMap<>(input), cronContext(kwargs)))),
                ToolSupport.contextFunction("swarm.cron.update", "cron_update_job", "Update a scheduled job.",
                        ToolSupport.schema(Map.of("job_id", ToolSupport.stringProperty("Job id"),
                                "patch", Map.of("type", "object")), List.of("job_id", "patch")),
                        (input, kwargs) -> call(() -> backend.updateJob(ToolSupport.text(input.get("job_id")),
                                map(input.get("patch")), cronContext(kwargs)))),
                ToolSupport.function("swarm.cron.delete", "cron_delete_job", "Delete a scheduled job.",
                        ToolSupport.schema(Map.of("job_id", ToolSupport.stringProperty("Job id")), List.of("job_id")),
                        input -> call(() -> Map.of("deleted",
                                backend.deleteJob(ToolSupport.text(input.get("job_id")))))),
                ToolSupport.function("swarm.cron.run", "cron_run_now", "Run a scheduled job immediately.",
                        ToolSupport.schema(Map.of("job_id", ToolSupport.stringProperty("Job id")), List.of("job_id")),
                        input -> call(() -> Map.of("run_id", backend.runNow(ToolSupport.text(input.get("job_id")))))),
                ToolSupport.function("swarm.cron.status", "cron_status", "Get scheduler status.",
                        ToolSupport.schema(Map.of(), List.of()), input -> call(backend::status)),
                ToolSupport.function("swarm.cron.runs", "cron_get_runs", "Get recent runs for a job.",
                        ToolSupport.schema(Map.of("job_id", ToolSupport.stringProperty("Job id"),
                                "limit", ToolSupport.integerProperty("Maximum runs", 1, 100)), List.of("job_id")),
                        input -> call(() -> Map.of("runs", backend.getRuns(ToolSupport.text(input.get("job_id")),
                                ToolSupport.integer(input.get("limit"), 20, 1, 100))))),
                ToolSupport.contextFunction("swarm.cron.wake", "cron_wake", "Wake the active channel with text.",
                        ToolSupport.schema(Map.of("text", ToolSupport.stringProperty("Wake text"),
                                "mode", ToolSupport.stringProperty("Optional execution mode")), List.of("text")),
                        (input, kwargs) -> call(() -> backend.wake(ToolSupport.text(input.get("text")),
                                cronContext(kwargs), ToolSupport.text(input.get("mode")))))));
        if (backend instanceof SwarmCronToolBackend extended) {
            tools.add(2, ToolSupport.function("swarm.cron.get", "cron_get_job", "Get one scheduled job.",
                    ToolSupport.schema(Map.of("job_id", ToolSupport.stringProperty("Job id")), List.of("job_id")),
                    input -> call(() -> extended.getJob(ToolSupport.text(input.get("job_id"))))));
            tools.add(ToolSupport.function("swarm.cron.toggle", "cron_toggle_job",
                    "Enable or disable a scheduled job.",
                    ToolSupport.schema(Map.of("job_id", ToolSupport.stringProperty("Job id"),
                            "enabled", Map.of("type", "boolean")), List.of("job_id", "enabled")),
                    input -> call(() -> extended.toggleJob(ToolSupport.text(input.get("job_id")),
                            Boolean.TRUE.equals(input.get("enabled"))))));
            tools.add(ToolSupport.function("swarm.cron.preview", "cron_preview_job",
                    "Preview future scheduled fire times.",
                    ToolSupport.schema(Map.of("job_id", ToolSupport.stringProperty("Job id"),
                            "count", ToolSupport.integerProperty("Number of fire times", 1, 50)),
                            List.of("job_id")),
                    input -> call(() -> Map.of("runs", extended.previewJob(
                            ToolSupport.text(input.get("job_id")),
                            ToolSupport.integer(input.get("count"), 5, 1, 50))))));
        }
        return List.copyOf(tools);
    }

    private static Map<String, Object> jobProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("name", ToolSupport.stringProperty("Human-readable job name"));
        properties.put("cron_expr", ToolSupport.stringProperty("Cron expression"));
        properties.put("timezone", ToolSupport.stringProperty("IANA timezone, default Asia/Shanghai"));
        properties.put("description", ToolSupport.stringProperty("Task instruction executed on schedule"));
        properties.put("targets", ToolSupport.stringProperty("Delivery channel"));
        properties.put("enabled", Map.of("type", "boolean"));
        properties.put("wake_offset_seconds", ToolSupport.integerProperty("Wake offset in seconds", 0, 86_400));
        properties.put("mode", ToolSupport.stringProperty("Execution mode"));
        properties.put("model_name", ToolSupport.stringProperty("Optional model override"));
        properties.put("delete_after_run", Map.of("type", "boolean"));
        return properties;
    }

    private static CronToolContext cronContext(Map<String, Object> kwargs) {
        AgentSessionApi session = kwargs != null && kwargs.get("session") instanceof AgentSessionApi value ? value : null;
        String sessionId = ToolSupport.sessionId(kwargs);
        String channelId = stateText(session, "channel_id", "web");
        Map<String, Object> metadata = stateMap(session, "metadata");
        return CronToolContext.builder().sessionId(sessionId).channelId(channelId)
                .mode(stateText(session, "mode", "agent")).metadata(metadata).build();
    }

    private static String stateText(AgentSessionApi session, String key, String fallback) {
        Object value = session == null ? null : session.getState(key);
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private static Map<String, Object> stateMap(AgentSessionApi session, String key) {
        return map(session == null ? null : session.getState(key));
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static Map<String, Object> call(Callable<?> operation) {
        Future<?> future = EXECUTOR.submit(operation);
        try {
            return ToolSupport.success(future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException error) {
            future.cancel(true);
            return ToolSupport.failure("CRON_TIMEOUT", "cron operation timed out");
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return ToolSupport.failure("CRON_CANCELLED", "cron operation was cancelled");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            return ToolSupport.failure("CRON_FAILED", cause == null ? error.getMessage() : cause.getMessage());
        }
    }

    private static final class DaemonThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "swarm-cron-tool");
            thread.setDaemon(true);
            return thread;
        }
    }
}
