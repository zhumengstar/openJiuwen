/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.edp.config.EdpaToolEventIngress;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Verifies EdpaToolEventIngress projection into the runner session environment.
 *
 * @since 2026-09-08
 */
class EdpaToolEventIngressTest {
    private static final class Handler extends EdpaExtHandler {
        Handler(Object agent) {
            super(agent);
        }

        Object session(ServeRequest request) {
            return runnerSession(request);
        }

        void enter(Object agent) {
            installBeforeRun(agent);
        }

        void release() throws ReflectiveOperationException {
            Method method = EdpaExtHandler.class.getDeclaredMethod("releaseToolEventExecution");
            method.setAccessible(true);
            method.invoke(this);
        }
    }

    @Test
    void projectsOnlyTaskAndResultIdsIntoRealSessionEnvironment() {
        Handler handler = new Handler(new Object());
        ServeRequest request = new ServeRequest();
        request.setConversationId("conversation");
        request.setMetadata(Map.of("runtime.parentTaskId", "task", "runtime.remoteToolResults",
                Map.of("call", Map.of("secret", "not copied")), EdpaToolEventIngress.ENV_KEY, "client spoof"));
        AgentSessionApi session = assertInstanceOf(AgentSessionApi.class, handler.session(request));
        assertEquals(new EdpaToolEventIngress("task", Set.of("call")),
                session.getEnvs().get(EdpaToolEventIngress.ENV_KEY));
        assertFalse(session.getEnvs().containsValue("client spoof"));
    }

    @Test
    void sharedInstanceRejectsIndependentTasksParallel() throws Exception {
        Object shared = new Object();
        Handler first = new Handler(shared);
        Handler second = new Handler(shared);
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        first.enter(shared);
        try {
            executor.submit(() -> {
                assertThrows(AgentExecutionException.class, () -> second.enter(shared));
                try {
                    second.release();
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }).get();
            // A rejected entrant must not release the first owner's claim.
            assertThrows(AgentExecutionException.class, () -> second.enter(shared));
            Object separate = new Object();
            second.enter(separate);
            second.release();
        } finally {
            first.release();
            executor.shutdownNow();
        }
        second.enter(shared);
        second.release();
    }
}
