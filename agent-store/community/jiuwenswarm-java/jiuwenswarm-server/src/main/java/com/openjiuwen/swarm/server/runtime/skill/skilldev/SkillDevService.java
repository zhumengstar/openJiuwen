/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * SkillDev RPC service (the entry point the runtime hits for
 * every {@code skilldev.*} method).
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/service.py}.
 * The {@code handle} entry point dispatches the incoming
 * {@code AgentRequest} to one of the 7 RPC methods via the
 * {@link SkillDevMethod.Method} enum; each method either drives
 * the {@link SkillDevPipeline} (start / respond) or reads state
 * directly (status / file_list / file_read / download / cancel).</p>
 *
 * <p>State is checkpointed at every stage boundary. The service tracks only
 * active futures, so a process restart reconstructs the pipeline from the
 * durable state instead of retaining an in-memory workflow object.</p>
 *
 * @since 0.2.5
 */
public class SkillDevService {

    private static final Logger LOG = LoggerFactory.getLogger(SkillDevService.class);

    private final SkillDevDeps deps;
    private final Function<String, Path> workspaceResolver;
    private final StateStore stateStore;
    private final ConcurrentMap<String, CompletableFuture<SkillDevEnums.SkillDevStage>> activeTasks =
            new ConcurrentHashMap<>();

    public SkillDevService(SkillDevDeps deps,
                           Function<String, Path> workspaceResolver,
                           StateStore stateStore) {
        this.deps = deps;
        this.workspaceResolver = workspaceResolver;
        this.stateStore = stateStore;
    }

    private SkillDevState loadState(String taskId) {
        Map<String, Object> map = stateStore.loadStateSync(taskId);
        if (map == null || map.isEmpty()) {
            return null;
        }
        return SkillDevState.fromCheckpointDict(map);
    }

    private void saveState(String taskId, SkillDevState state) {
        stateStore.saveState(taskId, state.toCheckpointDict());
    }

    /**
     * Entry point invoked by the E2A dispatcher. Mirrors Python's
     * {@code SkillDevService.handle}.
     *
     * <p>The first param of the request payload is the RPC method
     * (e.g. {@code skilldev.start}, {@code skilldev.respond}); the
     * rest of the params are method-specific. The typed E2A stream adapter is
     * responsible for exposing queued intermediate events; this method returns
     * the terminal or suspension summary.</p>
     */
    public CompletionStage<AgentResponseChunk> handle(Map<String, Object> params,
                                                      String requestId,
                                                      String channelId) {
        Object methodObj = params == null ? null : params.get("method");
        String method = methodObj == null ? "" : String.valueOf(methodObj);
        SkillDevMethod.Method rpc = SkillDevMethod.forWireName(method);
        if (rpc == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "未知的 skilldev 方法: " + method));
        }
        try {
            return switch (rpc) {
                case SKILLDEV_START -> handleStart(params, requestId, channelId);
                case SKILLDEV_RESPOND -> handleRespond(params, requestId, channelId);
                case SKILLDEV_STATUS -> handleStatus(params, requestId, channelId);
                case SKILLDEV_CANCEL -> handleCancel(params, requestId, channelId);
                case SKILLDEV_DOWNLOAD -> handleDownload(params, requestId, channelId);
                case SKILLDEV_FILE_LIST -> handleFileList(params, requestId, channelId);
                case SKILLDEV_FILE_READ -> handleFileRead(params, requestId, channelId);
            };
        } catch (IllegalArgumentException | StateStore.SkillDevStoreException ex) {
            LOG.error("[SkillDevService] handle {} failed: {}", method, ex.getMessage());
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
        }
    }

    /**
     * start RPC: drive the pipeline from the current state. Mirrors
     * Python's {@code _handle_start}.
     */
    private CompletionStage<AgentResponseChunk> handleStart(
            Map<String, Object> params, String requestId, String channelId) {
        String taskId = SkillDevTaskId.generate();
        SkillDevState state = loadState(taskId);
        if (state == null) {
            state = new SkillDevState(taskId);
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("query", params == null ? "" : params.getOrDefault("query", ""));
            input.put("tools", params == null ? List.of() : params.getOrDefault("tools", List.of()));
            input.put("resources", params == null ? List.of() : params.getOrDefault("resources", List.of()));
            input.put("existing_skill", params == null ? null : params.get("existing_skill"));
            state.setInput(input);
            state.setAttempt(1);
            saveState(taskId, state);
        }
        SkillDevState taskState = state;
        BlockingQueue<Map<String, Object>> queue = new LinkedBlockingQueue<>();
        SkillDevPipeline pipeline = new SkillDevPipeline(taskId, taskState, deps, queue,
                workspaceResolver, updated -> saveState(taskId, updated));
        CompletableFuture<SkillDevEnums.SkillDevStage> running = startTracked(taskId, pipeline::runUntilSuspension);
        if (running == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId, "任务正在运行: " + taskId));
        }
        return running.thenApply(terminalStage -> terminalChunk(taskState, taskId, terminalStage,
                "terminal", requestId, channelId));
    }

    /**
     * respond RPC: apply the user's response + resume the pipeline.
     * Mirrors Python's {@code _handle_respond}.
     */
    private CompletionStage<AgentResponseChunk> handleRespond(
            Map<String, Object> params, String requestId, String channelId) {
        String taskId = extractTaskId(params);
        if (taskId == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId, "缺少 task_id 参数"));
        }
        SkillDevState state = loadState(taskId);
        if (state == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "任务不存在: " + taskId));
        }
        state.setAttempt(state.attempt() + 1).setCancelled(false);
        BlockingQueue<Map<String, Object>> queue = new LinkedBlockingQueue<>();
        SkillDevPipeline pipeline = new SkillDevPipeline(taskId, state, deps, queue,
                workspaceResolver, updated -> saveState(taskId, updated));
        Map<String, Object> data = responseData(params);
        CompletableFuture<SkillDevEnums.SkillDevStage> running = startTracked(taskId, () -> pipeline.resume(data));
        if (running == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId, "任务正在运行: " + taskId));
        }
        return running.thenApply(terminalStage -> terminalChunk(state, taskId, terminalStage,
                "resumed", requestId, channelId));
    }

    /**
     * status RPC: return the current state for the task. Mirrors
     * Python's {@code _handle_status}.
     */
    private CompletionStage<AgentResponseChunk> handleStatus(
            Map<String, Object> params, String requestId, String channelId) {
        String taskId = extractTaskId(params);
        if (taskId == null) {
            Map<String, Object> payload = Map.of("ok", true, "tasks", stateStore.listTasks());
            return CompletableFuture.completedFuture(SkillDevChunkBuilder.eventToChunk(
                    new SkillDevEvent(SkillDevEnums.SkillDevEventType.PROGRESS, payload, ""),
                    requestId, channelId));
        }
        SkillDevState state = loadState(taskId);
        if (state == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "任务不存在: " + taskId));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("task_id", taskId);
        payload.put("stage", state.stage().stageName());
        payload.put("mode", state.mode().modeName());
        payload.put("iteration", state.iteration());
        payload.put("zip_path", state.zipPath());
        payload.put("zip_size", state.zipSize());
        payload.put("created_at", state.createdAt());
        payload.put("updated_at", state.updatedAt());
        payload.put("error", state.error());
        payload.put("attempt", state.attempt());
        payload.put("event_sequence", state.eventSequence());
        payload.put("cancelled", state.cancelled());
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "status");
        event.put("task_id", taskId);
        event.put("payload", payload);
        return CompletableFuture.completedFuture(SkillDevChunkBuilder.eventToChunk(
                new SkillDevEvent(SkillDevEnums.SkillDevEventType.PROGRESS, payload, taskId),
                requestId, channelId));
    }

    /**
     * cancel RPC: mark the task as cancelled. Mirrors Python's
     * {@code _handle_cancel}.
     */
    private CompletionStage<AgentResponseChunk> handleCancel(
            Map<String, Object> params, String requestId, String channelId) {
        String taskId = extractTaskId(params);
        if (taskId == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId, "缺少 task_id 参数"));
        }
        SkillDevState state = loadState(taskId);
        if (state == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "任务不存在: " + taskId));
        }
        state.setStage(SkillDevEnums.SkillDevStage.ERROR);
        state.setCancelled(true);
        state.setError("cancelled by user");
        synchronized (activeTasks) {
            CompletableFuture<SkillDevEnums.SkillDevStage> running = activeTasks.remove(taskId);
            if (running != null) {
                running.cancel(true);
            }
        }
        saveState(taskId, state);
        return CompletableFuture.completedFuture(SkillDevChunkBuilder.eventToChunk(
                new SkillDevEvent(SkillDevEnums.SkillDevEventType.PROGRESS,
                        Map.of("task_id", taskId, "cancelled", true), taskId),
                requestId, channelId));
    }

    /**
     * download RPC: stream the skill package zip. Mirrors Python's
     * {@code _handle_download}. Binary transfer remains owned by the E2A
     * transport; this response returns the validated artifact descriptor.
     */
    private CompletionStage<AgentResponseChunk> handleDownload(
            Map<String, Object> params, String requestId, String channelId) {
        String taskId = extractTaskId(params);
        if (taskId == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId, "缺少 task_id 参数"));
        }
        SkillDevState state = loadState(taskId);
        if (state == null || state.zipPath() == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "无可下载的 skill 包: " + taskId));
        }
        Path artifact;
        try {
            Path workspace = safeTaskWorkspace(taskId);
            Path output = workspace.resolve("output").normalize();
            artifact = Path.of(state.zipPath()).toAbsolutePath().normalize();
            if (!artifact.startsWith(output)
                    || Files.isSymbolicLink(artifact)
                    || !Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)
                    || !artifact.toRealPath().startsWith(workspace.toRealPath())) {
                return CompletableFuture.completedFuture(
                        SkillDevChunkBuilder.errorChunk(requestId, channelId,
                                "产物路径非法或文件不存在"));
            }
        } catch (java.io.IOException | java.nio.file.InvalidPathException ex) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "产物路径非法或文件不存在"));
        }
        return CompletableFuture.completedFuture(SkillDevChunkBuilder.eventToChunk(
                new SkillDevEvent(SkillDevEnums.SkillDevEventType.ARTIFACT_READY,
                        Map.of("artifact", Map.of(
                                "id", "skill_package",
                                "name", artifact.getFileName().toString(),
                                "type", "skill_package",
                                "path", artifact.toString(),
                                "size_bytes", state.zipSize())),
                        taskId),
                requestId, channelId));
    }

    /**
     * file_list RPC: list files under the task's workspace. Mirrors
     * Python's {@code _handle_file_list}.
     */
    private CompletionStage<AgentResponseChunk> handleFileList(
            Map<String, Object> params, String requestId, String channelId) {
        String taskId = extractTaskId(params);
        if (taskId == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId, "缺少 task_id 参数"));
        }
        Path skillRoot = safeSkillRoot(taskId);
        List<Map<String, Object>> files = Files.isDirectory(skillRoot, LinkOption.NOFOLLOW_LINKS)
                ? buildFileTree(skillRoot, skillRoot, 32) : List.of();
        return CompletableFuture.completedFuture(SkillDevChunkBuilder.eventToChunk(
                new SkillDevEvent(SkillDevEnums.SkillDevEventType.PROGRESS,
                        Map.of("task_id", taskId, "ok", true, "tree", files), taskId),
                requestId, channelId));
    }

    /**
     * file_read RPC: read a file under the task's workspace. Mirrors
     * Python's {@code _handle_file_read}.
     */
    private CompletionStage<AgentResponseChunk> handleFileRead(
            Map<String, Object> params, String requestId, String channelId) {
        String taskId = extractTaskId(params);
        String path = params == null ? null
                : (params.get("path") == null ? null : String.valueOf(params.get("path")));
        if (taskId == null || path == null) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "缺少 task_id 或 path 参数"));
        }
        try {
            Path root = safeSkillRoot(taskId);
            Path file = root.resolve(path).normalize();
            if (!file.startsWith(root) || Files.isSymbolicLink(file)) {
                return CompletableFuture.completedFuture(
                        SkillDevChunkBuilder.errorChunk(requestId, channelId,
                                "路径非法：不能访问工作区外的文件"));
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return CompletableFuture.completedFuture(
                        SkillDevChunkBuilder.errorChunk(requestId, channelId,
                                "文件不存在: " + path));
            }
            if (!file.toRealPath().startsWith(root.toRealPath())) {
                return CompletableFuture.completedFuture(
                        SkillDevChunkBuilder.errorChunk(requestId, channelId,
                                "路径非法：不能访问工作区外的文件"));
            }
            String content = Files.readString(file, StandardCharsets.UTF_8);
            return CompletableFuture.completedFuture(SkillDevChunkBuilder.eventToChunk(
                    new SkillDevEvent(SkillDevEnums.SkillDevEventType.PROGRESS,
                            Map.of("task_id", taskId, "path", path, "content", content),
                            taskId),
                    requestId, channelId));
        } catch (java.nio.charset.MalformedInputException ex) {
            return CompletableFuture.completedFuture(SkillDevChunkBuilder.eventToChunk(
                    new SkillDevEvent(SkillDevEnums.SkillDevEventType.PROGRESS,
                            Map.of("task_id", taskId, "path", path, "content", "[二进制文件]"), taskId),
                    requestId, channelId));
        } catch (java.io.IOException ex) {
            return CompletableFuture.completedFuture(
                    SkillDevChunkBuilder.errorChunk(requestId, channelId,
                            "读文件失败: " + ex.getMessage()));
        }
    }

    private Path safeSkillRoot(String taskId) {
        return safeTaskWorkspace(taskId).resolve("skill").normalize();
    }

    private Path safeTaskWorkspace(String taskId) {
        stateStore.stateFile(taskId);
        Path workspace = workspaceResolver.apply(taskId).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(workspace)) {
            throw new StateStore.SkillDevStoreException("TASK_PATH_UNSAFE", "Task workspace cannot be a symbolic link");
        }
        return workspace;
    }

    private String extractTaskId(Map<String, Object> params) {
        if (params == null) {
            return null;
        }
        Object t = params.get("task_id");
        if (t == null) {
            return null;
        }
        String s = String.valueOf(t);
        return s.isEmpty() ? null : s;
    }

    private static Map<String, Object> responseData(Map<String, Object> params) {
        if (params == null) {
            return Map.of();
        }
        Object nested = params.get("data");
        if (nested instanceof Map<?, ?> values) {
            Map<String, Object> result = new LinkedHashMap<>();
            values.forEach((key, value) -> result.put(String.valueOf(key), value));
            return Map.copyOf(result);
        }
        Map<String, Object> result = new LinkedHashMap<>(params);
        result.remove("method");
        result.remove("task_id");
        return Map.copyOf(result);
    }

    private CompletableFuture<SkillDevEnums.SkillDevStage> startTracked(String taskId,
            Supplier<CompletionStage<SkillDevEnums.SkillDevStage>> operation) {
        synchronized (activeTasks) {
            if (activeTasks.containsKey(taskId)) {
                return null;
            }
            CompletableFuture<SkillDevEnums.SkillDevStage> running = operation.get().toCompletableFuture();
            activeTasks.put(taskId, running);
            running.whenComplete((ignored, error) -> activeTasks.remove(taskId, running));
            return running;
        }
    }

    private AgentResponseChunk terminalChunk(SkillDevState state, String taskId,
            SkillDevEnums.SkillDevStage terminalStage, String marker, String requestId, String channelId) {
        long sequence = state.nextEventSequence();
        saveState(taskId, state.touch());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", terminalStage == SkillDevEnums.SkillDevStage.COMPLETED
                ? "skilldev.completed" : "skilldev.suspended");
        payload.put("task_id", taskId);
        payload.put("stage", terminalStage.stageName());
        payload.put(marker, true);
        payload.put("seq", sequence);
        AgentResponseChunk chunk = new AgentResponseChunk(requestId, channelId);
        chunk.setPayload(Map.copyOf(payload));
        chunk.setComplete(true);
        return chunk;
    }

    /**
     * Build the file tree under {@code directory}, capped at {@code maxDepth}
     * levels. Mirrors Python's {@code _build_file_tree}. Kept here
     * (private) so future file_list RPC can reuse it.
     */
    private List<Map<String, Object>> buildFileTree(Path directory, Path root, int maxDepth) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (directory == null || !Files.isDirectory(directory) || maxDepth < 0) {
            return out;
        }
        try (var stream = Files.list(directory)) {
            stream.filter(child -> !Files.isSymbolicLink(child)).sorted().forEach(child -> {
                Map<String, Object> entry = new LinkedHashMap<>();
                String relName = root.relativize(child).toString();
                entry.put("name", relName);
                boolean directoryEntry = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS);
                entry.put("is_dir", directoryEntry);
                if (!directoryEntry) {
                    try {
                        entry.put("size", Files.size(child));
                    } catch (java.io.IOException ex) {
                        entry.put("size", 0);
                    }
                }
                out.add(entry);
                if (directoryEntry && maxDepth > 0) {
                    out.addAll(buildFileTree(child, root, maxDepth - 1));
                }
            });
        } catch (java.io.IOException ex) {
            LOG.warn("[SkillDevService] buildFileTree failed at {}: {}",
                    directory, ex.getMessage());
        }
        return out;
    }
}
