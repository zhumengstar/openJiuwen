/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.router;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.SshKeyIssuer;
import com.openjiuwen.swarm.extensions.agentos.config.RouterConfig;
import com.openjiuwen.swarm.extensions.agentos.model.AgentInfo;
import com.openjiuwen.swarm.extensions.agentos.model.AgentStatus;
import com.openjiuwen.swarm.extensions.agentos.model.ImageInfo;
import com.openjiuwen.swarm.extensions.agentos.registry.RegistryClient;
import com.openjiuwen.swarm.extensions.agentos.runtime.AgentManager;
import com.openjiuwen.swarm.extensions.agentos.runtime.AgentRuntime;
import com.openjiuwen.swarm.extensions.yuanrong.AgentFileDownloadChunk;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongFrontendAgentClient;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongAgentApiException;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.WebSocketAgentServerClient;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshRelayBroker;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshRelaySession;

import java.net.URI;
import java.net.ServerSocket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.Set;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/** AgentOS southbound router backed by YuanRong sandboxes and per-instance WebSockets. */
public final class AgentOsRouterClient implements AgentServerClient, AutoCloseable {
    private static final List<String> TEAM_MODES = List.of("team", "code.team", "team.plan");
    private final RouterConfig config;
    private final YuanrongFrontendAgentClient yuanrong;
    private final RegistryClient registry;
    private final AgentManager manager;
    private final Map<String, CompletableFuture<WebSocketAgentServerClient>> wsClients = new ConcurrentHashMap<>();
    private final Map<String, String> currentAgentTypes = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> delayedUserCleanups = new ConcurrentHashMap<>();
    private final Set<CompletableFuture<?>> backgroundTasks = ConcurrentHashMap.newKeySet();
    private final Function<String, WebSocketAgentServerClient> wsClientFactory;
    private final YuanrongSshRelay sshRelay;
    private final ScheduledExecutorService idleExecutor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "agentos-sandbox-idle-reaper");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Function<Map<String, Object>, CompletableFuture<Void>> pushHandler;
    private volatile SshKeyIssuer keyIssuer;
    private volatile SshRelayBroker relayBroker;
    private volatile ScheduledFuture<?> idleReaper;
    private volatile boolean connected;

    public AgentOsRouterClient(RouterConfig config, YuanrongFrontendAgentClient yuanrong,
            RegistryClient registry, AgentManager manager) {
        this(config, yuanrong, registry, manager, ignored -> new WebSocketAgentServerClient());
    }

    AgentOsRouterClient(RouterConfig config, YuanrongFrontendAgentClient yuanrong,
            RegistryClient registry, AgentManager manager,
            Function<String, WebSocketAgentServerClient> wsClientFactory) {
        this.config = config;
        this.yuanrong = yuanrong;
        this.registry = registry;
        this.manager = manager;
        this.wsClientFactory = wsClientFactory;
        this.sshRelay = new YuanrongSshRelay(config);
    }

    public void setKeyIssuer(SshKeyIssuer issuer) { keyIssuer = issuer; }
    public void setRelayBroker(SshRelayBroker broker) { relayBroker = broker; }
    public AgentManager getManager() { return manager; }
    public RegistryClient getRegistry() { return registry; }

    @Override
    public CompletableFuture<Void> connect(String uri) {
        return yuanrong.connect(uri).thenRun(() -> {
            connected = true;
            startIdleReaper();
        });
    }

    @Override
    public CompletableFuture<Void> disconnect() {
        boolean wasConnected = connected;
        connected = false;
        stopIdleReaper();
        delayedUserCleanups.values().forEach(task -> task.cancel(false));
        delayedUserCleanups.clear();
        List<CompletableFuture<?>> trackedTasks = List.copyOf(backgroundTasks);
        trackedTasks.forEach(task -> task.cancel(true));
        CompletableFuture<Void> drainedTasks = CompletableFuture
                .allOf(trackedTasks.toArray(CompletableFuture[]::new))
                .handle((ignored, error) -> null)
                .thenRun(() -> backgroundTasks.removeAll(trackedTasks));
        List<CompletableFuture<Void>> closes = wsClients.values().stream()
                .map(future -> future.thenCompose(WebSocketAgentServerClient::disconnect)
                        .exceptionally(error -> null)).toList();
        wsClients.clear();
        return drainedTasks.thenCompose(ignored -> CompletableFuture.allOf(
                        closes.toArray(CompletableFuture[]::new)))
                .thenCompose(ignored -> wasConnected ? yuanrong.disconnect()
                        : CompletableFuture.completedFuture(null));
    }

    public void onTuiConnected(String userId) {
        String uid = trim(userId);
        if (uid.isEmpty()) return;
        ScheduledFuture<?> cleanup = delayedUserCleanups.remove(uid);
        if (cleanup != null) cleanup.cancel(false);
        manager.incrementUserConnections(uid);
    }

    public void onTuiDisconnected(String userId) {
        String uid = trim(userId);
        if (uid.isEmpty() || manager.decrementUserConnections(uid) > 0) return;
        delayedUserCleanups.compute(uid, (ignored, previous) -> {
            if (previous != null) previous.cancel(false);
            return idleExecutor.schedule(() -> cleanupDisconnectedUser(uid), 60, TimeUnit.SECONDS);
        });
    }

    private void cleanupDisconnectedUser(String userId) {
        delayedUserCleanups.remove(userId);
        if (manager.getUserConnectionCount(userId) > 0) return;
        List<CompletableFuture<Void>> cleanups = manager.popUserAgentsIfUnused(userId).stream()
                .map(runtime -> releaseAgentResources(runtime.getInfo()).exceptionally(error -> null)).toList();
        track(CompletableFuture.allOf(cleanups.toArray(CompletableFuture[]::new)));
    }

    @Override
    public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) {
        yuanrong.setOrUpdateServerConfig(config, env);
    }

    @Override
    public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
        if ("ssh.relay".equals(envelope.getMethod())) return handleSshRelay(envelope);
        return injectExternalCliAgents(envelope).thenCompose(ignored -> resolve(envelope, true)).thenCompose(runtime -> {
            runtime.attachToEnvelope(envelope);
            return wsClient(runtime).thenCompose(client -> client.sendRequest(envelope))
                    .whenComplete((response, error) -> manager.release(runtime.getKey()));
        }).exceptionally(error -> errorResponse(envelope, unwrap(error).getMessage()));
    }

    private CompletableFuture<AgentResponse> handleSshRelay(E2AEnvelope envelope) {
        SshRelayBroker broker = relayBroker;
        String relayId = trim(envelope.getParams().get("relay_session_id"));
        if (relayId.isEmpty()) relayId = trim(envelope.getSessionId());
        if (broker == null || relayId.isEmpty()) {
            return CompletableFuture.completedFuture(errorResponse(envelope, "SSH relay broker is unavailable"));
        }
        var claimed = broker.claim(relayId);
        if (claimed.isEmpty()) {
            return CompletableFuture.completedFuture(errorResponse(envelope, "SSH relay session is unavailable"));
        }
        SshRelaySession relay = claimed.get();
        return resolve(envelope, true).thenCompose(runtime -> {
            runtime.attachToEnvelope(envelope);
            String instanceId = trim(runtime.getInfo().getSandboxId());
            CompletableFuture<Integer> task = sshRelay.relay(relay, instanceId, envelope.getUserId());
            track(task);
            return task.handle((exitCode, error) -> {
                int code = error == null && exitCode != null ? exitCode : 1;
                relay.complete(code);
                manager.release(runtime.getKey());
                AgentResponse response = new AgentResponse(envelope.getRequestId(), envelope.getChannel());
                response.setOk(error == null);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("exit_code", code);
                if (error != null) payload.put("error", unwrap(error).getMessage());
                response.setPayload(payload);
                return response;
            });
        }).exceptionally(error -> {
            relay.complete(1);
            return errorResponse(envelope, unwrap(error).getMessage());
        });
    }

    @Override
    public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) {
        AgentRuntime runtime;
        try {
            injectExternalCliAgents(envelope).join();
            runtime = resolve(envelope, true).join();
        } catch (RuntimeException error) {
            return Stream.of(errorChunk(envelope, unwrap(error).getMessage()));
        }
        try {
            runtime.attachToEnvelope(envelope);
            Stream<AgentResponseChunk> source = wsClient(runtime).join().sendRequestStream(envelope);
            return managedStream(source, () -> manager.release(runtime.getKey()));
        } catch (RuntimeException error) {
            manager.release(runtime.getKey());
            return Stream.of(errorChunk(envelope, unwrap(error).getMessage()));
        }
    }

    @Override
    public void setServerPushHandler(Function<Map<String, Object>, CompletableFuture<Void>> handler) {
        pushHandler = handler;
        yuanrong.setServerPushHandler(handler);
        wsClients.values().forEach(future -> future.thenAccept(client -> client.setServerPushHandler(handler)));
    }

    public CompletableFuture<Map<String, Object>> thirdAgentList(String userId, String currentAgentType) {
        String uid = trim(userId);
        if (uid.isEmpty()) return CompletableFuture.completedFuture(error("user_id is required for AgentOS routing", "BAD_REQUEST"));
        return registry.listUserImages(uid).thenApply(images -> {
            List<Map<String, Object>> agents = new ArrayList<>();
            for (ImageInfo image : images) {
                String type = String.valueOf(image.metadata().getOrDefault("agent_type", image.imageName())).strip();
                if (type.isEmpty()) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("agent_type", type); item.put("image_name", image.imageName());
                item.put("image_uri", image.imageUri()); item.put("metadata", image.metadata());
                agents.add(item);
            }
            String current = trim(currentAgentType);
            if (current.isEmpty()) current = currentAgentTypes.getOrDefault(uid, "");
            return ok(Map.of("agents", agents, "current_agent_type", current));
        });
    }

    public CompletableFuture<Map<String, Object>> thirdAgentSwitch(String userId, String agentType, String sessionId) {
        String uid = trim(userId);
        if (uid.isEmpty()) return CompletableFuture.completedFuture(error("user_id is required for AgentOS routing", "BAD_REQUEST"));
        String normalized = AgentRuntime.normalizeAgentType(agentType);
        if (config.sshChannel() == null) return CompletableFuture.completedFuture(error(
                "ssh channel endpoint is unavailable: enable channels.ssh and set listen_host / listen_port",
                "SSH_ENDPOINT_UNAVAILABLE"));
        Map<String, Object> ssh = new LinkedHashMap<>();
        ssh.put("ssh_ip", config.sshChannel().ip()); ssh.put("ssh_port", config.sshChannel().port());
        if (keyIssuer != null) {
            try {
                ssh.put("ssh_private_key", keyIssuer.issueEphemeralKey(uid, uid, trim(sessionId), 300.0));
            } catch (RuntimeException error) {
                return CompletableFuture.completedFuture(error(
                        "failed to issue ephemeral SSH key: " + error.getMessage(), "SSH_KEY_ISSUE_FAILED"));
            }
        }
        Map<String, Object> keyValues = sessionKey(sessionId);
        return manager.getOrCreateAgent(uid, normalized, keyValues, this::createAgent, null,
                keyValues, false).thenApply(runtime -> {
            currentAgentTypes.put(uid, normalized);
            AgentInfo info = runtime.getInfo();
            Map<String, Object> payload = new LinkedHashMap<>(ssh);
            payload.put("agent_id", info.getAgentId()); payload.put("agent_type", info.getAgentType());
            payload.put("sandbox_id", info.getSandboxId()); payload.put("status", info.getStatus().value());
            return ok(payload);
        }).exceptionally(error -> error(unwrap(error).getMessage(), "INTERNAL_ERROR"));
    }

    public String getCurrentAgentType(String userId) {
        return currentAgentTypes.getOrDefault(trim(userId), AgentRuntime.BUILTIN_AGENT_TYPE);
    }

    public CompletableFuture<String> resolveInstanceIdForFiles(String userId, String agentType, String sessionId,
            String instanceId) {
        return resolveFileRuntime(userId, agentType, sessionId, instanceId, false)
                .thenApply(FileRuntime::instanceId);
    }

    public CompletableFuture<Map<String, Object>> uploadContainerFile(String userId, String path, byte[] content,
            String directoryPrefix, String agentType, String sessionId, String instanceId,
            Map<String, String> authHeaders) {
        AgentOsFilePaths.enforceUploadSize(content);
        String normalized = AgentOsFilePaths.uploadPath(path, directoryPrefix);
        return resolveFileRuntime(userId, agentType, sessionId, instanceId, true).thenCompose(resolved ->
                yuanrong.uploadAgentFile(resolved.instanceId(), normalized, content,
                                AgentOsFilePaths.authHeaders(authHeaders))
                        .exceptionally(error -> { throw fileError(error); })
                        .whenComplete((result, error) -> releaseFileRuntime(resolved)));
    }

    public CompletableFuture<AgentFileDownloadChunk> downloadContainerFile(String userId, String path, long offset,
            int limit, String agentType, String sessionId, String instanceId, Map<String, String> authHeaders) {
        String normalized = AgentOsFilePaths.downloadPath(path);
        return resolveFileRuntime(userId, agentType, sessionId, instanceId, true).thenCompose(resolved ->
                yuanrong.downloadAgentFile(resolved.instanceId(), normalized, Math.max(offset, 0),
                                Math.max(limit, 1), AgentOsFilePaths.authHeaders(authHeaders))
                        .exceptionally(error -> { throw fileError(error); })
                        .whenComplete((result, error) -> releaseFileRuntime(resolved)));
    }

    public CompletableFuture<List<Map<String, Object>>> listContainerFiles(String userId, String directory,
            boolean recursive, int maxDepth, String agentType, String sessionId, String instanceId,
            Map<String, String> authHeaders) {
        if (maxDepth < 0) throw new AgentOsFileTransferException("max_depth must be >= 0", "BAD_REQUEST");
        String normalized = AgentOsFilePaths.downloadPath(directory);
        return resolveFileRuntime(userId, agentType, sessionId, instanceId, true).thenCompose(resolved ->
                yuanrong.listAgentFiles(resolved.instanceId(), normalized, recursive, maxDepth,
                                AgentOsFilePaths.authHeaders(authHeaders))
                        .exceptionally(error -> { throw fileError(error); })
                        .whenComplete((result, error) -> releaseFileRuntime(resolved)));
    }

    public CompletableFuture<Boolean> deleteAgent(String userId, String agentType, Map<String, Object> keyValues) {
        var runtime = manager.getAgent(userId, agentType, keyValues, false);
        if (runtime.isEmpty()) return CompletableFuture.completedFuture(false);
        AgentInfo info = runtime.get().getInfo();
        CompletableFuture<Void> closeWs = closeWs(info.getSandboxId());
        return closeWs.thenCompose(ignored -> info.getSandboxId() == null
                ? CompletableFuture.completedFuture(null) : yuanrong.deleteSandbox(info.getSandboxId()))
                .thenCompose(ignored -> registry.unregisterAgent(info.getAgentId(), info.getUserId(), info.getAgentType()))
                .thenApply(ignored -> {
                    manager.deleteAgent(userId, agentType, keyValues);
                    return true;
                });
    }

    /** Runs one atomic idle-reclamation pass. Public for deterministic integration tests. */
    public CompletableFuture<Integer> reapIdleOnce() {
        if (config.sandboxIdleTimeoutSeconds() <= 0) return CompletableFuture.completedFuture(0);
        AtomicInteger reaped = new AtomicInteger();
        List<CompletableFuture<Void>> cleanups = new ArrayList<>();
        List<String> fields = manager.getKeyFields();
        for (List<String> key : manager.listKeys()) {
            var idle = manager.popIfIdle(key, config.sandboxIdleTimeoutSeconds());
            if (idle.isEmpty()) continue;
            AgentInfo info = idle.get().getInfo();
            CompletableFuture<Void> cleanup = releaseAgentResources(info)
                    .thenRun(reaped::incrementAndGet).exceptionally(error -> null);
            cleanups.add(cleanup);
        }
        return CompletableFuture.allOf(cleanups.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> reaped.get());
    }

    private CompletableFuture<Void> releaseAgentResources(AgentInfo info) {
        return closeWs(info.getSandboxId())
                .thenCompose(ignored -> trim(info.getSandboxId()).isEmpty()
                        ? CompletableFuture.completedFuture(null) : yuanrong.deleteSandbox(info.getSandboxId()))
                .thenCompose(ignored -> registry.unregisterAgent(
                        info.getAgentId(), info.getUserId(), info.getAgentType()));
    }

    private void startIdleReaper() {
        if (config.sandboxIdleTimeoutSeconds() <= 0 || idleReaper != null) return;
        long intervalMillis = Math.max(1000L,
                (long) Math.ceil(config.sandboxIdleCheckIntervalSeconds() * 1000));
        idleReaper = idleExecutor.scheduleWithFixedDelay(
                () -> reapIdleOnce().exceptionally(error -> null), intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
    }

    private void stopIdleReaper() {
        ScheduledFuture<?> task = idleReaper;
        idleReaper = null;
        if (task != null) task.cancel(false);
    }

    private CompletableFuture<AgentRuntime> resolve(E2AEnvelope envelope, boolean acquire) {
        String userId = trim(envelope.getUserId());
        if (userId.isEmpty()) return CompletableFuture.failedFuture(
                new IllegalArgumentException("user_id is required for AgentOS routing"));
        Object rawType = envelope.getParams().get("agent_type");
        if (rawType == null) rawType = envelope.getChannelContext().get("agent_type");
        String type = AgentRuntime.normalizeAgentType(rawType);
        Map<String, Object> keyValues = sessionKey(envelope.getSessionId());
        return manager.getOrCreateAgent(userId, type, keyValues, this::createAgent,
                null, keyValues, acquire);
    }

    private CompletableFuture<FileRuntime> resolveFileRuntime(String userId, String agentType, String sessionId,
            String instanceId, boolean acquire) {
        String explicit = trim(instanceId);
        if (!explicit.isEmpty()) return CompletableFuture.completedFuture(new FileRuntime(explicit, null));
        String uid = trim(userId);
        if (uid.isEmpty()) return CompletableFuture.failedFuture(
                new AgentOsFileTransferException("user_id is required", "BAD_REQUEST"));
        final String type;
        try {
            type = AgentRuntime.normalizeAgentType(trim(agentType).isEmpty() ? getCurrentAgentType(uid) : agentType);
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(
                    new AgentOsFileTransferException(error.getMessage(), "BAD_REQUEST"));
        }
        Map<String, Object> keyValues = sessionKey(sessionId);
        CompletableFuture<AgentRuntime> resolved;
        if (AgentRuntime.BUILTIN_AGENT_TYPE.equals(type)) {
            resolved = manager.getOrCreateAgent(uid, type, keyValues, this::createAgent,
                    null, keyValues, acquire);
        } else {
            var runtime = manager.getAgent(uid, type, keyValues, acquire);
            if (runtime.isEmpty() || !runtime.get().isReady()) return CompletableFuture.failedFuture(
                    new AgentOsFileTransferException("instance not found or not running", "instance_not_found"));
            resolved = CompletableFuture.completedFuture(runtime.get());
        }
        return resolved.handle((runtime, error) -> {
            if (error != null) throw fileError(error);
            String sandbox = trim(runtime.getInfo().getSandboxId());
            if (sandbox.isEmpty()) {
                if (acquire) manager.release(runtime.getKey());
                throw new AgentOsFileTransferException(
                        "agent has no yuanrong instance_id", "instance_not_found");
            }
            return new FileRuntime(sandbox, acquire ? runtime.getKey() : null);
        });
    }

    private void releaseFileRuntime(FileRuntime runtime) {
        if (runtime.acquiredKey() != null) manager.release(runtime.acquiredKey());
    }

    private CompletableFuture<Void> injectExternalCliAgents(E2AEnvelope envelope) {
        String mode = trim(envelope.getParams().get("mode")).toLowerCase();
        String userId = trim(envelope.getUserId());
        if (!TEAM_MODES.contains(mode) || userId.isEmpty() || config.sshChannel() == null) {
            return CompletableFuture.completedFuture(null);
        }
        return registry.listUserImages(userId).thenAccept(images -> {
            List<Map<String, Object>> agents = new ArrayList<>();
            for (ImageInfo image : images) {
                String type = trim(image.metadata().getOrDefault("agent_type", image.imageName()));
                if (!AgentManager.isThirdPartyAgentType(type)) continue;
                String keysDirectory = config.ssh() == null || trim(config.ssh().clientKeysDirectory()).isEmpty()
                        ? "/root/.ssh" : config.ssh().clientKeysDirectory();
                keysDirectory = keysDirectory.replace("{user_id}", safeUser(userId));
                Map<String, Object> transport = new LinkedHashMap<>();
                transport.put("host", config.sshChannel().ip());
                transport.put("port", config.sshChannel().port());
                transport.put("username", userId);
                transport.put("agent", false);
                transport.put("key_file", Path.of(keysDirectory).resolve("id_ed25519").toString());
                transport.put("disable_host_key_check", false);
                transport.put("use_exec", false);
                agents.add(Map.of("cli_agent", type, "ssh_transport", transport));
            }
            if (!agents.isEmpty()) envelope.getParams().put("external_cli_agents", agents);
        }).exceptionally(error -> null);
    }

    private CompletableFuture<AgentInfo> createAgent(AgentInfo agent) {
        CompletableFuture<ImageInfo> imageFuture = AgentRuntime.BUILTIN_AGENT_TYPE.equals(agent.getAgentType())
                ? CompletableFuture.completedFuture(builtinImage()) : registry.getImageInfo(agent.getAgentType());
        return imageFuture.thenCompose(image -> {
            Map<String, Object> runtime = runtimeSpec(image);
            Integer port = runtimePort(runtime);
            Path workspace = Path.of(config.workspaceRoot(), safeUser(agent.getUserId())).toAbsolutePath().normalize();
            if (!Files.isDirectory(workspace)) return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "agent workspace does not exist: " + workspace + " (create it before creating a sandbox)"));
            Map<String, String> env = stringValues(image.metadata().get("env_vars"));
            return yuanrong.createSandbox(config.agentNamespace(), agent.getUserId() + "+" + agent.getAgentType(),
                    workspace.toString(), runtime, env, null).thenApply(sandbox -> {
                agent.setSandboxId(sandbox.sandboxId());
                agent.setStatus(AgentStatus.READY);
                agent.getMetadata().put("instance_id", sandbox.sandboxId());
                agent.getMetadata().put("workspace", workspace.toString());
                agent.getMetadata().put("runtime_spec", runtime);
                agent.getMetadata().put("image_info", image.metadata());
                agent.getMetadata().put("sandbox", sandbox.metadata());
                if (port != null) agent.getMetadata().put("agent_port", port);
                registry.registerAgent(agent.copy()).exceptionally(error -> null);
                return agent;
            });
        });
    }

    private CompletableFuture<WebSocketAgentServerClient> wsClient(AgentRuntime runtime) {
        AgentInfo info = runtime.getInfo();
        String instance = trim(info.getSandboxId());
        if (instance.isEmpty()) return CompletableFuture.failedFuture(
                new IllegalArgumentException("agent has no sandbox instance for ws connect"));
        Object rawPort = info.getMetadata().get("agent_port");
        if (!(rawPort instanceof Number) && (rawPort == null || String.valueOf(rawPort).isBlank())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "agent has no agent_port metadata for ws connect: instance=" + instance));
        }
        int port = rawPort instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(rawPort));
        return connectInstance(instance, port);
    }

    CompletableFuture<WebSocketAgentServerClient> connectInstance(String instance, int port) {
        return wsClients.computeIfAbsent(instance, ignored -> {
            CompletableFuture<WebSocketAgentServerClient> result = new CompletableFuture<>();
            connectWithColdStartRetry(instance, agentWsUrl(instance, port),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(60), result);
            track(result);
            result.whenComplete((connectedClient, error) -> {
                if (error != null) wsClients.remove(instance, result);
            });
            return result;
        });
    }

    private void connectWithColdStartRetry(String instance, String url, long deadlineNanos,
            CompletableFuture<WebSocketAgentServerClient> result) {
        if (result.isDone() || !connected) {
            result.completeExceptionally(new IllegalStateException("AgentOS router is disconnected"));
            return;
        }
        WebSocketAgentServerClient client = wsClientFactory.apply(instance);
        client.setServerPushHandler(pushHandler);
        client.connect(url).whenComplete((ignored, error) -> {
            if (error == null) {
                result.complete(client);
                return;
            }
            client.disconnect().exceptionally(closeError -> null);
            Throwable cause = unwrap(error);
            if (!isColdStartFailure(cause) || System.nanoTime() >= deadlineNanos) {
                result.completeExceptionally(cause);
                return;
            }
            ScheduledFuture<?> retry = idleExecutor.schedule(
                    () -> connectWithColdStartRetry(instance, url, deadlineNanos, result), 1, TimeUnit.SECONDS);
            result.whenComplete((value, completionError) -> {
                if (result.isCancelled()) retry.cancel(false);
            });
        });
    }

    static boolean isColdStartFailure(Throwable error) {
        String text = (error == null ? "" : error.getClass().getName() + " " + error.getMessage())
                .toLowerCase();
        return text.contains("502") || text.contains("503") || text.contains("504")
                || text.contains("refused") || text.contains("reset") || text.contains("timed out")
                || text.contains("timeout") || text.contains("connectexception");
    }

    private <T extends CompletableFuture<?>> T track(T task) {
        backgroundTasks.add(task);
        task.whenComplete((value, error) -> backgroundTasks.remove(task));
        return task;
    }

    private String agentWsUrl(String instance, int port) {
        URI frontend = URI.create(config.frontendEndpoint());
        String scheme = "https".equalsIgnoreCase(frontend.getScheme()) ? "wss" : "ws";
        String authority = frontend.getRawAuthority();
        return scheme + "://" + authority + "/serverless/v1/ws?instance=" + encode(instance)
                + "&tenant_id=" + encode(config.agentNamespace()) + "&port=" + port;
    }

    private CompletableFuture<Void> closeWs(String instance) {
        if (instance == null) return CompletableFuture.completedFuture(null);
        CompletableFuture<WebSocketAgentServerClient> future = wsClients.remove(instance);
        return future == null ? CompletableFuture.completedFuture(null)
                : future.thenCompose(WebSocketAgentServerClient::disconnect).exceptionally(error -> null);
    }

    private static ImageInfo builtinImage() {
        int port = freePort();
        Map<String, Object> rootfs = Map.of("imageurl", "jiuwenswarm-agent-runtime:latest",
                "user", "agentos", "ports", List.of("tcp:" + port));
        Map<String, Object> runtime = Map.of("sandbox_type", "supervisor", "runtime", "python3.11",
                "rootfs", rootfs, "cmds", List.of(List.of("sh", "-c",
                "exec jiuwenswarm-agentserver --port " + port)), "cpu", 2000, "memory", 4096);
        return new ImageInfo(AgentRuntime.BUILTIN_AGENT_TYPE, "jiuwenswarm-agent-runtime:latest",
                Map.of("runtime_spec", runtime, "env_vars",
                        Map.of("AGENT_SERVER_HOST", "127.0.0.1", "AGENT_SERVER_PORT", String.valueOf(port))));
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (Exception error) {
            throw new IllegalStateException("unable to allocate AgentServer port", error);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runtimeSpec(ImageInfo image) {
        Object raw = image.metadata().get("runtime_spec");
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            throw new IllegalArgumentException("runtime_spec is required from registry for agent_type=" + image.imageName());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
    private static Integer runtimePort(Map<String, Object> runtime) {
        if (!(runtime.get("rootfs") instanceof Map<?, ?> root)
                || !(root.get("ports") instanceof List<?> ports)) return null;
        for (Object item : ports) {
            String value = String.valueOf(item);
            int separator = value.lastIndexOf(':');
            try { return Integer.valueOf(separator >= 0 ? value.substring(separator + 1) : value); }
            catch (NumberFormatException ignored) { }
        }
        return null;
    }
    private static Map<String, String> stringValues(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) return Map.of();
        Map<String, String> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), String.valueOf(value)));
        return result;
    }
    private static Map<String, Object> sessionKey(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? Map.of() : Map.of("session_id", sessionId);
    }
    private static String safeUser(String user) {
        String result = trim(user).replaceAll("[^a-zA-Z0-9._-]", "_");
        return result.isEmpty() ? "default" : result;
    }
    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static String trim(Object value) { return value == null ? "" : String.valueOf(value).strip(); }
    private static Throwable unwrap(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        return error;
    }
    private static AgentOsFileTransferException fileError(Throwable error) {
        Throwable cause = unwrap(error);
        if (cause instanceof AgentOsFileTransferException transfer) return transfer;
        if (cause instanceof YuanrongAgentApiException api) {
            return new AgentOsFileTransferException(api.getMessage(), api.getErrorCode());
        }
        return new AgentOsFileTransferException(cause.getMessage(), "INTERNAL_ERROR");
    }

    static <T> Stream<T> managedStream(Stream<T> source, Runnable cleanup) {
        Spliterator<T> delegate = source.spliterator();
        AtomicBoolean closed = new AtomicBoolean();
        Runnable close = () -> {
            if (!closed.compareAndSet(false, true)) return;
            try {
                source.close();
            } finally {
                cleanup.run();
            }
        };
        int characteristics = delegate.characteristics() & ~Spliterator.SORTED;
        Spliterator<T> managed = new Spliterators.AbstractSpliterator<>(delegate.estimateSize(), characteristics) {
            @Override
            public boolean tryAdvance(java.util.function.Consumer<? super T> action) {
                try {
                    boolean advanced = delegate.tryAdvance(action);
                    if (!advanced) close.run();
                    return advanced;
                } catch (RuntimeException error) {
                    close.run();
                    throw error;
                }
            }
        };
        return StreamSupport.stream(managed, false).onClose(close);
    }
    private static AgentResponse errorResponse(E2AEnvelope envelope, String message) {
        AgentResponse response = new AgentResponse(envelope.getRequestId(), envelope.getChannel());
        response.setOk(false); response.setPayload(Map.of("error", message == null ? "" : message));
        return response;
    }
    private static AgentResponseChunk errorChunk(E2AEnvelope envelope, String message) {
        AgentResponseChunk chunk = new AgentResponseChunk(envelope.getRequestId(), envelope.getChannel());
        chunk.setPayload(Map.of("error", message == null ? "" : message)); chunk.setComplete(true);
        return chunk;
    }
    private static Map<String, Object> ok(Map<String, Object> payload) {
        return Map.of("ok", true, "payload", payload);
    }
    private static Map<String, Object> error(String message, String code) {
        return Map.of("ok", false, "error", message == null ? "" : message, "code", code);
    }

    private record FileRuntime(String instanceId, List<String> acquiredKey) { }

    public CompletableFuture<Void> shutdown() {
        return disconnect().whenComplete((ignored, error) -> {
            idleExecutor.shutdownNow();
            registry.close();
            yuanrong.close();
            sshRelay.close();
        });
    }

    @Override
    public void close() {
        shutdown().join();
    }
}
