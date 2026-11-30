/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.hooks;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded command/prompt hook executor implementing the Python 0.2.5 stdout protocol.
 *
 * <p>Hooks within one matcher execute concurrently and their result list retains declaration order. Every hook sees
 * the same immutable input snapshot; the consuming rail applies returned mutations in declaration order. Advisory
 * failures continue, while {@code required: true} failures block. Legacy command strings run as the fixed argument
 * vector {@code [shell, -c, command]}; hook input is never concatenated into that string. New configurations may use
 * {@code command_args} for direct process execution.
 *
 * @since 0.2.5
 */
public class HookExecutor implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(HookExecutor.class);
    private static final Pattern CODE_FENCE = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");
    private static final int DEFAULT_OUTPUT_LIMIT = 65_536;
    private static final int MAX_OUTPUT_LIMIT = 1_048_576;
    private static final int MAX_WORKERS = 4;
    private static final int MAX_READERS = 8;
    private static final Set<String> SAFE_ENVIRONMENT = Set.of(
            "HOME", "LANG", "LC_ALL", "LC_CTYPE", "PATH", "TMPDIR", "TZ");
    private static final Set<String> SAFE_SHELLS = Set.of("bash", "sh", "zsh");

    private final ExecutorService workers;
    private final ExecutorService readers;
    private final ScheduledExecutorService scheduler;
    private final PromptHookClient promptClient;
    private final Path workspaceRoot;
    private final Set<Process> activeProcesses = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Create an executor using the active model and standard agent workspace. */
    public HookExecutor() {
        this(new AgentCorePromptHookClient(), Paths.getAgentWorkspaceDir());
    }

    /**
     * Create an executor with injected prompt client and workspace boundary.
     *
     * @param promptClient prompt evaluation port
     * @param workspaceRoot only permitted process working-directory tree
     */
    public HookExecutor(PromptHookClient promptClient, Path workspaceRoot) {
        this.promptClient = promptClient == null ? new AgentCorePromptHookClient() : promptClient;
        this.workspaceRoot = normalizeRoot(workspaceRoot);
        this.workers = boundedExecutor(MAX_WORKERS, 64, "hook-worker-");
        this.readers = boundedExecutor(MAX_READERS, 128, "hook-reader-");
        this.scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                namedFactory("hook-timeout-"));
    }

    /**
     * Execute configured hooks.
     *
     * @param hookConfigs hook configurations
     * @param hookInput shared input snapshot
     * @return ordered results
     */
    public CompletableFuture<List<HookResult>> runAll(List<Map<String, Object>> hookConfigs,
            Map<String, Object> hookInput) {
        return runAll(hookConfigs, hookInput, "");
    }

    /**
     * Execute configured hooks with a session identifier.
     *
     * @param hookConfigs hook configurations
     * @param hookInput shared input snapshot
     * @param sessionId session identifier
     * @return ordered results
     */
    public CompletableFuture<List<HookResult>> runAll(List<Map<String, Object>> hookConfigs,
            Map<String, Object> hookInput, String sessionId) {
        if (hookConfigs == null || hookConfigs.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        Map<String, Object> enriched = enrichWithSession(hookInput, sessionId);
        List<CompletableFuture<HookResult>> children = new ArrayList<>(hookConfigs.size());
        for (Map<String, Object> rawConfig : hookConfigs) {
            Map<String, Object> config = rawConfig == null ? Map.of() : new LinkedHashMap<>(rawConfig);
            children.add(runOne(config, enriched));
        }
        CompletableFuture<List<HookResult>> batch = new CompletableFuture<>();
        CompletableFuture.allOf(children.toArray(new CompletableFuture<?>[0])).whenComplete((ignored, failure) -> {
            if (failure != null) {
                batch.completeExceptionally(failure);
                return;
            }
            List<HookResult> results = new ArrayList<>(children.size());
            for (CompletableFuture<HookResult> child : children) {
                results.add(child.join());
            }
            batch.complete(List.copyOf(results));
        });
        batch.whenComplete((ignored, failure) -> {
            if (batch.isCancelled()) {
                children.forEach(child -> child.cancel(true));
            }
        });
        return batch;
    }

    private CompletableFuture<HookResult> runOne(Map<String, Object> config, Map<String, Object> hookInput) {
        String hookType = text(config.getOrDefault("type", "command")).toLowerCase(Locale.ROOT);
        if ("command".equals(hookType)) {
            return runCommandHook(config, hookInput);
        }
        if ("prompt".equals(hookType)) {
            return runPromptHook(config, hookInput);
        }
        return CompletableFuture.completedFuture(failure(config, "unknown hook type: " + hookType));
    }

    CompletableFuture<HookResult> runCommandHook(Map<String, Object> config, Map<String, Object> hookInput) {
        List<String> command = commandArguments(config);
        if (command.isEmpty()) {
            return CompletableFuture.completedFuture(failure(config, "empty command"));
        }
        CompletableFuture<HookResult> result = new CompletableFuture<>();
        AtomicReference<Process> processRef = new AtomicReference<>();
        try {
            workers.execute(() -> executeCommand(config, hookInput, command, processRef, result));
        } catch (RejectedExecutionException error) {
            result.complete(failure(config, "hook worker queue is full"));
        }
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) {
                terminateProcessTree(processRef.get());
            }
        });
        return result;
    }

    private void executeCommand(Map<String, Object> config, Map<String, Object> hookInput, List<String> command,
            AtomicReference<Process> processRef, CompletableFuture<HookResult> result) {
        long timeout = positiveLong(config.get("timeout"), 30L);
        int outputLimit = boundedInt(config.get("output_limit_bytes"), DEFAULT_OUTPUT_LIMIT, MAX_OUTPUT_LIMIT);
        Process process = null;
        Future<CapturedOutput> stdoutFuture = null;
        Future<CapturedOutput> stderrFuture = null;
        try {
            String inputJson = Json.MAPPER.writeValueAsString(hookInput);
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(resolveWorkingDirectory(config).toFile());
            builder.redirectErrorStream(false);
            restrictEnvironment(builder.environment(), hookInput, inputJson);
            process = builder.start();
            processRef.set(process);
            activeProcesses.add(process);
            if (result.isCancelled()) {
                terminateProcessTree(process);
                return;
            }
            Process running = process;
            stdoutFuture = readers.submit(() -> readBounded(running.getInputStream(), outputLimit));
            stderrFuture = readers.submit(() -> readBounded(running.getErrorStream(), outputLimit));
            writeInput(running, inputJson);
            if (!running.waitFor(timeout, TimeUnit.SECONDS)) {
                terminateProcessTree(running);
                HookResult timedOut = failure(config, "hook timeout after " + timeout + "s");
                timedOut.setTimedOut(true);
                timedOut.setDiagnostic("hook process timed out");
                result.complete(timedOut);
                return;
            }
            CapturedOutput stdout = getOutput(stdoutFuture);
            CapturedOutput stderr = getOutput(stderrFuture);
            HookResult parsed = interpretProcessResult(config, running.exitValue(), stdout.text(), stderr.text());
            parsed.setExitCode(running.exitValue());
            parsed.setStdout(stdout.text());
            parsed.setStderr(stderr.text());
            parsed.setOutputTruncated(stdout.truncated() || stderr.truncated());
            result.complete(parsed);
        } catch (JsonProcessingException error) {
            result.complete(failure(config, "hook input serialization failed"));
        } catch (IOException error) {
            result.complete(failure(config, "hook process could not start: " + error.getMessage()));
        } catch (RuntimeException error) {
            result.complete(failure(config, "hook process configuration is invalid: " + error.getMessage()));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            terminateProcessTree(process);
            HookResult cancelled = failure(config, "hook execution cancelled");
            cancelled.setCancelled(true);
            result.complete(cancelled);
        } finally {
            cancel(stdoutFuture);
            cancel(stderrFuture);
            if (process != null) {
                activeProcesses.remove(process);
            }
        }
    }

    CompletableFuture<HookResult> runPromptHook(Map<String, Object> config, Map<String, Object> hookInput) {
        String template = text(config.get("prompt"));
        if (template.isBlank()) {
            return CompletableFuture.completedFuture(failure(config, "empty prompt"));
        }
        long timeout = positiveLong(config.get("timeout"), 15L);
        CompletableFuture<HookResult> result = new CompletableFuture<>();
        AtomicReference<Future<?>> taskRef = new AtomicReference<>();
        AtomicReference<ScheduledFuture<?>> timeoutRef = new AtomicReference<>();
        try {
            Future<?> task = workers.submit(() -> {
                try {
                    String inputJson = Json.MAPPER.writeValueAsString(hookInput);
                    String prompt = template.replace("$ARGUMENTS", inputJson)
                            .replace("$TOOL_NAME", text(hookInput.get("tool_name")));
                    String response = promptClient.complete(prompt, text(config.get("model")), timeout);
                    result.complete(parsePromptOutput(config, response));
                } catch (JsonProcessingException error) {
                    result.complete(failure(config, "prompt hook input serialization failed"));
                } catch (Exception error) {
                    result.complete(failure(config, "prompt hook failed: " + error.getMessage()));
                }
            });
            taskRef.set(task);
        } catch (RejectedExecutionException error) {
            result.complete(failure(config, "hook worker queue is full"));
        }
        timeoutRef.set(scheduler.schedule(() -> {
            if (result.isDone()) {
                return;
            }
            Future<?> task = taskRef.get();
            if (task != null) {
                task.cancel(true);
            }
            HookResult timedOut = failure(config, "prompt hook timeout after " + timeout + "s");
            timedOut.setTimedOut(true);
            result.complete(timedOut);
        }, timeout, TimeUnit.SECONDS));
        result.whenComplete((ignored, failure) -> {
            cancel(timeoutRef.get());
            if (result.isCancelled() && taskRef.get() != null) {
                taskRef.get().cancel(true);
            }
        });
        return result;
    }

    /**
     * Parse command stdout according to the Python-compatible JSON protocol.
     *
     * @param stdout process stdout
     * @return parsed result
     */
    public static HookResult parseCommandOutput(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return HookResult.success();
        }
        Map<String, Object> data = tryParseObject(stdout.trim());
        return data == null ? HookResult.success() : fromStructured(data, false, null);
    }

    private static HookResult parsePromptOutput(Map<String, Object> config, String response) {
        Map<String, Object> data = extractJsonFromResponse(response);
        if (data.isEmpty() && required(config)) {
            return failure(config, "prompt hook returned malformed output");
        }
        if (data.isEmpty()) {
            return failure(config, "prompt hook returned malformed output");
        }
        return fromStructured(data, true, config);
    }

    private static HookResult fromStructured(Map<String, Object> data, boolean defaultAllow,
            Map<String, Object> config) {
        String decision = text(data.get("decision"));
        if (decision.isEmpty() && defaultAllow) {
            decision = HookResult.DECISION_ALLOW;
        }
        if (!decision.isEmpty() && !Set.of(HookResult.DECISION_ALLOW, HookResult.DECISION_BLOCK,
                HookResult.DECISION_APPROVE).contains(decision)) {
            return config == null ? HookResult.success() : failure(config, "hook returned an invalid decision");
        }
        String reason = text(data.get("reason"));
        HookResult result = HookResult.DECISION_BLOCK.equals(decision)
                ? HookResult.blocking(reason.isEmpty() ? "blocked by hook" : reason)
                : HookResult.success();
        result.setDecision(decision);
        result.setReason(reason);
        result.setStructuredOutput(data);
        Object modifiedInput = data.get("modifiedInput");
        if (modifiedInput instanceof Map<?, ?> map) {
            Map<String, Object> typed = new LinkedHashMap<>();
            map.forEach((key, value) -> typed.put(String.valueOf(key), value));
            result.setModifiedInput(typed);
        } else if (modifiedInput != null) {
            return config == null ? HookResult.success() : failure(config, "modifiedInput must be an object");
        }
        if (data.get("additionalContext") != null) {
            result.setAdditionalContext(text(data.get("additionalContext")));
        }
        if (!reason.isEmpty() && !HookResult.DECISION_BLOCK.equals(decision)) {
            result.setAdditionalContext(reason);
        }
        if (data.get("userVisibleText") != null) {
            result.setUserVisibleText(text(data.get("userVisibleText")));
        }
        return result;
    }

    /**
     * Extract a JSON object from a complete response, fenced block, or outer brace slice.
     *
     * @param text response text
     * @return parsed object or an empty map
     */
    public static Map<String, Object> extractJsonFromResponse(String text) {
        if (text == null || text.isBlank()) {
            return Map.of();
        }
        String trimmed = text.trim();
        Map<String, Object> direct = tryParseObject(trimmed);
        if (direct != null) {
            return direct;
        }
        Matcher matcher = CODE_FENCE.matcher(trimmed);
        if (matcher.find()) {
            direct = tryParseObject(matcher.group(1).trim());
            if (direct != null) {
                return direct;
            }
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            direct = tryParseObject(trimmed.substring(start, end + 1));
            if (direct != null) {
                return direct;
            }
        }
        return Map.of();
    }

    private static HookResult interpretProcessResult(Map<String, Object> config, int exitCode, String stdout,
            String stderr) {
        if (exitCode == 0) {
            if (stdout == null || stdout.isBlank()) {
                return HookResult.success();
            }
            Map<String, Object> data = tryParseObject(stdout.trim());
            return data == null ? failure(config, "hook returned malformed JSON")
                    : fromStructured(data, false, config);
        }
        if (exitCode == 2) {
            HookResult parsed = parseCommandOutput(stdout);
            String reason = parsed.isBlocking() ? parsed.getError() : parsed.getAdditionalContext();
            if (reason.isBlank()) {
                reason = stderr == null || stderr.isBlank() ? "hook blocked execution" : stderr.trim();
            }
            return HookResult.blocking(reason);
        }
        String message = stderr == null || stderr.isBlank() ? "hook exited with code " + exitCode : stderr.trim();
        return failure(config, message);
    }

    private static HookResult failure(Map<String, Object> config, String message) {
        if (required(config)) {
            return requiredFailure(message);
        }
        HookResult result = HookResult.nonBlockingError(message);
        result.setDiagnostic(message);
        return result;
    }

    private static HookResult requiredFailure(String message) {
        HookResult result = HookResult.blocking(message);
        result.setDiagnostic(message);
        return result;
    }

    private static boolean required(Map<String, Object> config) {
        Object value = config.get("required");
        return value instanceof Boolean flag ? flag : Boolean.parseBoolean(text(value));
    }

    private static List<String> commandArguments(Map<String, Object> config) {
        Object argsValue = config.get("command_args");
        if (argsValue instanceof List<?> args && !args.isEmpty()) {
            List<String> result = new ArrayList<>(args.size());
            for (Object arg : args) {
                if (arg == null || String.valueOf(arg).indexOf('\0') >= 0) {
                    return List.of();
                }
                result.add(String.valueOf(arg));
            }
            return List.copyOf(result);
        }
        String command = text(config.get("command"));
        if (command.isBlank()) {
            return List.of();
        }
        String shell = text(config.getOrDefault("shell", "bash"));
        if (!SAFE_SHELLS.contains(shell)) {
            return List.of();
        }
        return List.of(shell, "-c", command);
    }

    private Path resolveWorkingDirectory(Map<String, Object> config) throws IOException {
        Files.createDirectories(workspaceRoot);
        Path realRoot = workspaceRoot.toRealPath(LinkOption.NOFOLLOW_LINKS);
        String configured = text(config.get("cwd"));
        Path candidate = configured.isBlank() ? realRoot : realRoot.resolve(configured).normalize();
        if (Path.of(configured.isBlank() ? "." : configured).isAbsolute() || !candidate.startsWith(realRoot)) {
            throw new IOException("hook working directory is outside the workspace");
        }
        rejectSymbolicLinkComponents(realRoot, candidate);
        Files.createDirectories(candidate);
        Path realCandidate = candidate.toRealPath();
        if (!realCandidate.startsWith(realRoot)) {
            throw new IOException("hook working directory escapes through a symbolic link");
        }
        return realCandidate;
    }

    private static void rejectSymbolicLinkComponents(Path realRoot, Path candidate) throws IOException {
        Path current = realRoot;
        for (Path component : realRoot.relativize(candidate)) {
            current = current.resolve(component);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IOException("hook working directory escapes through a symbolic link");
            }
        }
    }

    private static void restrictEnvironment(Map<String, String> environment, Map<String, Object> hookInput,
            String inputJson) {
        Map<String, String> inherited = new LinkedHashMap<>(environment);
        environment.clear();
        for (String key : SAFE_ENVIRONMENT) {
            if (inherited.get(key) != null) {
                environment.put(key, inherited.get(key));
            }
        }
        environment.put("ARGUMENTS", inputJson);
        environment.put("TOOL_NAME", text(hookInput.get("tool_name")));
        environment.put("SESSION_ID", text(hookInput.get("session_id")));
    }

    private static void writeInput(Process process, String inputJson) {
        try {
            process.getOutputStream().write(inputJson.getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) {
            LOG.debug("Hook stdin closed before input was written: {}", error.getMessage());
        } finally {
            try {
                process.getOutputStream().close();
            } catch (IOException error) {
                LOG.debug("Hook stdin close failed: {}", error.getMessage());
            }
        }
    }

    private static CapturedOutput readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream captured = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            int remaining = Math.max(0, limit - captured.size());
            if (remaining > 0) {
                captured.write(buffer, 0, Math.min(read, remaining));
            }
            total += read;
        }
        return new CapturedOutput(captured.toString(StandardCharsets.UTF_8), total > limit);
    }

    private static CapturedOutput getOutput(Future<CapturedOutput> future) throws InterruptedException {
        if (future == null) {
            return new CapturedOutput("", false);
        }
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException error) {
            future.cancel(true);
            return new CapturedOutput("", false);
        }
    }

    private static void terminateProcessTree(Process process) {
        if (process == null) {
            return;
        }
        List<ProcessHandle> descendants = process.descendants().toList();
        for (int index = descendants.size() - 1; index >= 0; index--) {
            descendants.get(index).destroy();
        }
        process.destroy();
        try {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                descendants.forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            descendants.forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> tryParseObject(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        try {
            Object parsed = Json.MAPPER.readValue(candidate, Object.class);
            return parsed instanceof Map<?, ?> ? (Map<String, Object>) parsed : null;
        } catch (JsonProcessingException error) {
            return null;
        }
    }

    private static Map<String, Object> enrichWithSession(Map<String, Object> input, String sessionId) {
        Map<String, Object> result = input == null ? new LinkedHashMap<>() : new LinkedHashMap<>(input);
        if (sessionId != null && !sessionId.isBlank()) {
            result.put("session_id", sessionId);
        }
        return Collections.unmodifiableMap(result);
    }

    private static ExecutorService boundedExecutor(int threads, int queueCapacity, String prefix) {
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), namedFactory(prefix), new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory namedFactory(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static Path normalizeRoot(Path root) {
        Path selected = root == null ? Paths.getAgentWorkspaceDir() : root;
        return selected.toAbsolutePath().normalize();
    }

    private static long positiveLong(Object value, long fallback) {
        if (value instanceof Number number && number.longValue() > 0L) {
            return number.longValue();
        }
        return fallback;
    }

    private static int boundedInt(Object value, int fallback, int maximum) {
        if (value instanceof Number number) {
            return Math.max(1, Math.min(maximum, number.intValue()));
        }
        return fallback;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static void cancel(Future<?> future) {
        if (future != null && !future.isDone()) {
            future.cancel(true);
        }
    }

    int activeProcessCount() {
        return activeProcesses.size();
    }

    /** Stop accepting hooks, cancel active processes, and drain owned executors. */
    @Override
    public void close() {
        activeProcesses.forEach(HookExecutor::terminateProcessTree);
        activeProcesses.clear();
        workers.shutdownNow();
        readers.shutdownNow();
        scheduler.shutdownNow();
        awaitTermination(workers);
        awaitTermination(readers);
        awaitTermination(scheduler);
    }

    private static void awaitTermination(ExecutorService executor) {
        try {
            executor.awaitTermination(Duration.ofSeconds(2).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private record CapturedOutput(String text, boolean truncated) {
    }
}
