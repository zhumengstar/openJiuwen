/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PooledAgentHandlerTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void clearsInterruptedCoreSessionAfterTheTaskLeaseHasBeenReleased() {
        AgentHandler delegate = org.mockito.Mockito.mock(AgentHandler.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new com.openjiuwen.service.spec.dto.QueryChunk("chunk",
                    Map.of("type", "permission.awaiting")));
            observer.onComplete();
            return null;
        }).when(delegate).streamQuery(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        PooledAgentHandler handler = PooledAgentHandler.route(key -> CompletableFuture.completedFuture(
                new HandlerAgentRuntime(delegate)));
        handler.start();
        try {
            ServeRequest request = request("tenant", "waiting-session", "waiting-request");
            Optional<Object> token = handler.prepareTask(request);
            handler.streamQuery(request, org.mockito.Mockito.mock(QueryStreamObserver.class));
            handler.completeTask(token);
            assertThat(handler.diagnostics()).containsEntry("active_tasks", 0);
            handler.clearSession("waiting-session");
            handler.clearSession("waiting-session");
            org.mockito.Mockito.verify(delegate).clearSession("waiting-session");
        } finally {
            handler.stop();
        }
    }

    @AfterEach
    void clearCwdContext() {
        CwdContext.reset();
    }

    @Test
    void runtimeTaskHooksAcquireAndReleaseExactlyOneLease() {
        RecordingHandler delegate = new RecordingHandler();
        PooledAgentHandler handler = PooledAgentHandler.wrap(delegate);
        handler.start();
        ServeRequest request = request("tenant-a", "session-a", "request-a");

        Optional<Object> token = handler.prepareTask(request);
        assertThat(handler.diagnostics().get("active_tasks")).isEqualTo(1);
        handler.completeTask(token);
        handler.completeTask(token);

        assertThat(handler.diagnostics().get("active_tasks")).isEqualTo(0);
        assertThat(delegate.prepareCalls).hasValue(1);
        assertThat(delegate.completeCalls).hasValue(1);
        handler.stop();
        handler.stop();
        assertThat(delegate.stopCalls).hasValue(1);
    }

    @Test
    void sameTenantSessionRejectsConcurrentTaskButDifferentTenantIsIsolated() {
        PooledAgentHandler handler = PooledAgentHandler.wrap(new RecordingHandler());
        handler.start();
        Optional<Object> first = handler.prepareTask(request("tenant-a", "same-session", "request-a"));

        assertThatThrownBy(() -> handler.prepareTask(request("tenant-a", "same-session", "request-b")))
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(AgentPoolException.class)
                .hasRootCauseMessage("Session already has an active agent task");
        Optional<Object> otherTenant = handler.prepareTask(request("tenant-b", "same-session", "request-c"));

        handler.completeTask(otherTenant);
        handler.completeTask(first);
        handler.stop();
    }

    @Test
    void foreignHandlerTokenIsNoOpAsRequiredByRuntimeContract() {
        RecordingHandler firstDelegate = new RecordingHandler();
        RecordingHandler secondDelegate = new RecordingHandler();
        PooledAgentHandler first = PooledAgentHandler.wrap(firstDelegate);
        PooledAgentHandler second = PooledAgentHandler.wrap(secondDelegate);
        first.start();
        second.start();
        Optional<Object> token = first.prepareTask(request("tenant-a", "session-a", "request-a"));

        second.completeTask(token);
        assertThat(first.diagnostics().get("active_tasks")).isEqualTo(1);
        assertThat(secondDelegate.completeCalls).hasValue(0);

        first.completeTask(token);
        first.stop();
        second.stop();
    }

    @Test
    void delegatePreparationFailureDoesNotLeakManagerTaskOrLease() {
        RecordingHandler delegate = new RecordingHandler();
        delegate.failPreparation = true;
        PooledAgentHandler handler = PooledAgentHandler.wrap(delegate);
        handler.start();

        assertThatThrownBy(() -> handler.prepareTask(request("tenant-a", "session-a", "request-a")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("delegate preparation failed");
        assertThat(handler.diagnostics()).containsEntry("active_tasks", 0).containsEntry("leases", 0);

        delegate.failPreparation = false;
        Optional<Object> recovered = handler.prepareTask(request("tenant-a", "session-a", "request-b"));
        handler.completeTask(recovered);
        handler.stop();
    }

    @Test
    void bindsSelectedProjectForTheAgentCallAndRestoresCallerContext() throws Exception {
        RecordingHandler delegate = new RecordingHandler();
        PooledAgentHandler handler = PooledAgentHandler.wrap(delegate);
        handler.start();
        ServeRequest request = request("tenant-a", "session-a", "request-a");
        request.getMetadata().put("project_dir", temporaryDirectory.toString());
        CwdContext.initCwd(Path.of(".").toAbsolutePath().normalize().toString());
        String previous = CwdContext.getCwd();

        handler.query(request);

        assertThat(delegate.observedProjectRoot).isEqualTo(temporaryDirectory.toRealPath().toString());
        assertThat(delegate.observedTenantRoot).isEqualTo(temporaryDirectory.toRealPath().toString());
        assertThat(CwdContext.getCwd()).isEqualTo(previous);
        handler.stop();
    }

    @Test
    void bindsSelectedProjectForStreamingCalls() throws Exception {
        RecordingHandler delegate = new RecordingHandler();
        PooledAgentHandler handler = PooledAgentHandler.wrap(delegate);
        handler.start();
        ServeRequest request = request("tenant-a", "session-a", "request-a");
        request.getMetadata().put("project_dir", temporaryDirectory.toString());

        handler.streamQuery(request, new QueryStreamObserver() {
            @Override public void onNext(com.openjiuwen.service.spec.dto.QueryChunk chunk) { }
            @Override public void onError(Throwable throwable) { }
            @Override public void onComplete() { }
        });

        assertThat(delegate.observedProjectRoot).isEqualTo(temporaryDirectory.toRealPath().toString());
        assertThat(delegate.observedTenantRoot).isEqualTo(temporaryDirectory.toRealPath().toString());
        handler.stop();
    }

    @Test
    void routesWorkAndCodeRequestsToDistinctReusableRuntimes() throws Exception {
        Map<String, AtomicInteger> creations = new ConcurrentHashMap<>();
        Map<String, RecordingHandler> delegates = new ConcurrentHashMap<>();
        PooledAgentHandler handler = PooledAgentHandler.route(key -> {
            creations.computeIfAbsent(key.workMode(), ignored -> new AtomicInteger()).incrementAndGet();
            RecordingHandler delegate = new RecordingHandler();
            delegates.put(key.workMode(), delegate);
            return CompletableFuture.completedFuture(new HandlerAgentRuntime(delegate));
        });
        handler.start();

        ServeRequest firstWork = scopedRequest("work-session-1", "work", temporaryDirectory);
        Optional<Object> firstWorkToken = handler.prepareTask(firstWork);
        handler.query(firstWork);
        handler.completeTask(firstWorkToken);

        ServeRequest secondWork = scopedRequest("work-session-2", "work", temporaryDirectory);
        Optional<Object> secondWorkToken = handler.prepareTask(secondWork);
        handler.query(secondWork);
        handler.completeTask(secondWorkToken);

        ServeRequest code = scopedRequest("code-session", "code", temporaryDirectory);
        Optional<Object> codeToken = handler.prepareTask(code);
        handler.query(code);
        handler.completeTask(codeToken);

        assertThat(creations.get("work")).hasValue(1);
        assertThat(creations.get("code")).hasValue(1);
        assertThat(delegates.get("work").queryCalls).hasValue(2);
        assertThat(delegates.get("code").queryCalls).hasValue(1);
        assertThat(delegates.get("work")).isNotSameAs(delegates.get("code"));
        handler.stop();
        assertThat(delegates.values()).allSatisfy(delegate -> assertThat(delegate.stopCalls).hasValue(1));
    }

    @Test
    void projectDirectoryWinsOverGenericWorkspaceForRuntimeConstruction() throws Exception {
        Path selectedProject = java.nio.file.Files.createDirectory(temporaryDirectory.resolve("selected"));
        Path genericWorkspace = java.nio.file.Files.createDirectory(temporaryDirectory.resolve("generic"));
        AtomicReference<AgentPoolKey> captured = new AtomicReference<>();
        PooledAgentHandler handler = PooledAgentHandler.route(key -> {
            captured.set(key);
            return CompletableFuture.completedFuture(new HandlerAgentRuntime(new RecordingHandler()));
        });
        handler.start();
        ServeRequest request = scopedRequest("project-priority", "work", selectedProject);
        request.getMetadata().put("workspace_dir", genericWorkspace.toString());

        Optional<Object> token = handler.prepareTask(request);
        handler.completeTask(token);

        assertThat(captured.get().workspace()).isEqualTo(selectedProject.toRealPath().toString());
        handler.stop();
    }

    @Test
    void modelSelectionAndConfigurationRevisionOwnDistinctRuntimes() {
        Map<String, AtomicInteger> creations = new ConcurrentHashMap<>();
        PooledAgentHandler handler = PooledAgentHandler.route(key -> {
            String identity = key.modelName() + ":" + key.modelRevision();
            creations.computeIfAbsent(identity, ignored -> new AtomicInteger()).incrementAndGet();
            return CompletableFuture.completedFuture(new HandlerAgentRuntime(new RecordingHandler()));
        });
        handler.start();

        for (String[] identity : new String[][] {
                {"model-a", "revision-1"}, {"model-a", "revision-1"},
                {"model-b", "revision-1"}, {"model-a", "revision-2"}}) {
            ServeRequest request = scopedRequest(identity[0] + identity[1] + creations.size(), "work",
                    temporaryDirectory);
            request.getMetadata().put("model_name", identity[0]);
            request.getMetadata().put("model_revision", identity[1]);
            Optional<Object> token = handler.prepareTask(request);
            handler.completeTask(token);
        }

        assertThat(creations).containsOnlyKeys("model-a:revision-1", "model-b:revision-1", "model-a:revision-2");
        assertThat(creations.values()).allSatisfy(count -> assertThat(count).hasValue(1));
        handler.stop();
    }

    @Test
    void targetedRuntimeCancellationInvokesOwnedCommandCancellation() {
        AtomicInteger cancellations = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        PooledAgentHandler handler = PooledAgentHandler.route(key -> CompletableFuture.completedFuture(
                new HandlerAgentRuntime(new RecordingHandler(), closes::incrementAndGet,
                        ignored -> cancellations.incrementAndGet())));
        handler.start();
        ServeRequest request = scopedRequest("cancel-session", "work", temporaryDirectory);
        Optional<Object> token = handler.prepareTask(request);

        assertThat(handler.agentManager().cancel("tenant-a", "cancel-session", "request-cancel-session").join())
                .isTrue();
        assertThat(cancellations).hasValue(1);

        handler.completeTask(token);
        handler.stop();
        assertThat(closes).hasValue(1);
    }

    private static ServeRequest scopedRequest(String session, String workMode, Path workspace) {
        ServeRequest request = request("tenant-a", session, "request-" + session);
        request.getMetadata().put("work_mode", workMode);
        request.getMetadata().put("project_id", "selected-project");
        request.getMetadata().put("project_dir", workspace.toString());
        return request;
    }

    private static ServeRequest request(String tenant, String session, String requestId) {
        ServeRequest request = new ServeRequest();
        request.setTenantId(tenant);
        request.setUserId(tenant + "-user");
        request.setConversationId(session);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", requestId);
        metadata.put("channel_id", "web");
        metadata.put("mode", "agent");
        metadata.put("project_id", "default");
        metadata.put("model_tool_revision", "model-v1");
        request.setMetadata(metadata);
        return request;
    }

    private static final class RecordingHandler implements AgentHandler {
        private final AtomicInteger prepareCalls = new AtomicInteger();
        private final AtomicInteger completeCalls = new AtomicInteger();
        private final AtomicInteger stopCalls = new AtomicInteger();
        private final AtomicInteger queryCalls = new AtomicInteger();
        private volatile boolean failPreparation;
        private volatile String observedProjectRoot;
        private volatile String observedTenantRoot;

        @Override
        public Optional<Object> prepareTask(ServeRequest request) {
            prepareCalls.incrementAndGet();
            if (failPreparation) {
                throw new IllegalStateException("delegate preparation failed");
            }
            return Optional.of("delegate-token");
        }

        @Override
        public void completeTask(Optional<Object> taskToken) {
            completeCalls.incrementAndGet();
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            queryCalls.incrementAndGet();
            observedProjectRoot = CwdContext.getProjectRoot();
            observedTenantRoot = CwdContext.getTenantRoot();
            return new QueryResponse(Map.of(), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observedProjectRoot = CwdContext.getProjectRoot();
            observedTenantRoot = CwdContext.getTenantRoot();
            observer.onComplete();
        }

        @Override
        public void stop() {
            stopCalls.incrementAndGet();
        }
    }
}
