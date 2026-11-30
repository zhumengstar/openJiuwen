/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.openjiuwen.gateway.direct.FakeAgentRuntimeClient;
import com.openjiuwen.gateway.governance.ErrorCodes;
import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.MethodResultException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;

/**
 * Unit tests for {@link Router} create path (FEAT-011 L2 §4 T-S2-1/2/5/6/7 +
 * routing-failure branches + M1-2 owner-miss verify chain). Uses fake RDC + fake
 * runtime; real InMemoryOwnerIndex.
 */
@Tag("smoke")
class RouterTest {
    private static final String ENDPOINT = "http://runtime-1:8000";
    private static final String TASK_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"req-1\",\"result\":{\"kind\":\"task\",\"id\":\"task-7\","
                    + "\"contextId\":\"c1\"}}";

    private final FakeRdcRouteClient rdc = new FakeRdcRouteClient();
    private final FakeAgentRuntimeClient runtime = new FakeAgentRuntimeClient();
    private final InMemoryOwnerIndex ownerIndex = new InMemoryOwnerIndex();
    private final Router router = new Router(rdc, runtime, ownerIndex);

    private static GovernanceContext createCtx(String agentId) {
        GovernanceContext ctx = new GovernanceContext();
        ctx.setTenantId("tenant-1");
        ctx.setAgentId(agentId);
        ctx.setRawBody("{\"jsonrpc\":\"2.0\",\"id\":\"req-1\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]}}}");
        return ctx;
    }

    @Test
    void explicitAgentRoutesToSingleCandidateAndWritesSticky() {
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setResponse(TASK_BODY);

        String response = router.routeCreate(createCtx("agent-9"));

        assertThat(response).isEqualTo(TASK_BODY);
        assertThat(rdc.lastAgentId()).isEqualTo("agent-9");
        // forwarded to the resolved endpoint with the original body verbatim
        // (no params.tenant injection — hosted runtimes reject it)
        assertThat(runtime.lastEndpoint()).isEqualTo(ENDPOINT);
        assertThat(runtime.lastBody()).doesNotContain("\"tenant\":\"tenant-1\"");
        // sticky bound taskId -> the single candidate's handle
        assertThat(ownerIndex.find("tenant-1", "task-7").map(OwnerIndex.OwnerBinding::routeHandle))
                .contains("h1");
    }

    @Test
    void routeKeyFromResolveIsForwardedToRuntime() {
        // issue #218: the Agent-Card interface path (routeKey) from RDC resolve must reach
        // the runtime client instead of being dropped at the RDC → Gateway boundary.
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute(ENDPOINT, "/a2a/v1"));
        runtime.setResponse(TASK_BODY);

        router.routeCreate(createCtx("agent-9"));

        assertThat(runtime.lastEndpoint()).isEqualTo(ENDPOINT);
        assertThat(runtime.lastRouteKey()).isEqualTo("/a2a/v1");
    }

    @Test
    void multiInstanceWeightedSelectsOneAndWritesSticky() {
        rdc.setCandidates(List.of(new AgentCardRoute("first"), new AgentCardRoute("second")));
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setResponse(TASK_BODY);
        router.routeCreate(createCtx("agent-9"));
        // weighted selection: either "first" or "second" (not always first)
        assertThat(ownerIndex.find("tenant-1", "task-7")).isPresent();
        assertThat(ownerIndex.find("tenant-1", "task-7").map(OwnerIndex.OwnerBinding::routeHandle))
                .hasValueSatisfying(h -> assertThat(h).isIn("first", "second"));
    }

    @Test
    void equalWeightInstancesSelectRandomly() {
        // supplement info: when weights are equal, each instance is selected randomly
        // Run 1000 selections; both should be selected a reasonable number of times (~500±150)
        List<AgentCardRoute> candidates = List.of(
                new AgentCardRoute("a", "svc-a", 1),
                new AgentCardRoute("b", "svc-b", 1));
        int countA = 0;
        for (int i = 0; i < 1000; i++) {
            if ("a".equals(Router.selectByWeight(candidates).routeHandle())) {
                countA++;
            }
        }
        // Both selected; "a" should be ~500 (±150 tolerance for randomness)
        assertThat(countA).isBetween(350, 650);
    }

    @Test
    void weightedSelectionRespectsWeightRatio() {
        // weight 3:1 → "heavy" selected ~75%, "light" ~25% of the time
        List<AgentCardRoute> candidates = List.of(
                new AgentCardRoute("heavy", "svc-heavy", 3),
                new AgentCardRoute("light", "svc-light", 1));
        int countHeavy = 0;
        for (int i = 0; i < 1000; i++) {
            if ("heavy".equals(Router.selectByWeight(candidates).routeHandle())) {
                countHeavy++;
            }
        }
        // heavy ~750 (±100 tolerance)
        assertThat(countHeavy).isBetween(650, 850);
    }

    @Test
    void reentryWithExplicitAgentDoesNotUseDefault() {
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setResponse(TASK_BODY);
        router.routeCreate(createCtx("target-agent"));
        assertThat(rdc.lastAgentId()).isEqualTo("target-agent");
    }

    @Test
    void emptyCandidatesReturnsRouteNoCandidatesAndDoesNotCallRuntime() {
        rdc.setCandidates(List.of());
        GovernanceException ge = asGovernanceException(catchThrowable(() -> router.routeCreate(createCtx("agent-9"))));

        assertThat(ge).isNotNull();
        assertThat(ge.code()).isEqualTo("ROUTE_NO_CANDIDATES");
        // S5 invariant: no runtime call, no topology in the failure message.
        assertThat(runtime.lastEndpoint()).isNull();
        assertThat(ge.getMessage()).doesNotContain("http");
    }

    @Test
    void resolveFailureReturnsRouteResolveFailedAndDoesNotCallRuntime() {
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(null); // resolve throws
        GovernanceException ge = asGovernanceException(catchThrowable(() -> router.routeCreate(createCtx("agent-9"))));

        assertThat(ge).isNotNull();
        assertThat(ge.code()).isEqualTo("ROUTE_RESOLVE_FAILED");
        assertThat(runtime.lastEndpoint()).isNull();
        assertThat(ge.getMessage()).doesNotContain("http");
    }

    @Test
    void searchFailureReturnsRdcUnavailableAndDoesNotCallRuntime() {
        // L2-014: RDC search-stage failure (network down / empty cache) is distinct from
        // "no candidates" (empty business list) and "resolve failed".
        rdc.setSearchFails(true);
        GovernanceException ge = asGovernanceException(catchThrowable(() -> router.routeCreate(createCtx("agent-9"))));

        assertThat(ge).isNotNull();
        assertThat(ge.code()).isEqualTo("RDC_UNAVAILABLE");
        assertThat(ge.httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        // S5 invariant: no runtime call, no topology in the failure message.
        assertThat(runtime.lastEndpoint()).isNull();
        assertThat(ge.getMessage()).doesNotContain("http");
    }

    @Test
    void searchFailureOnStreamReturnsRdcUnavailable() {
        rdc.setSearchFails(true);
        GovernanceException ge = asGovernanceException(catchThrowable(() -> router.routeStream(createCtx("agent-9"))));
        assertThat(ge).isNotNull();
        assertThat(ge.code()).isEqualTo("RDC_UNAVAILABLE");
    }

    @Test
    void responseWithoutTaskIdWritesNoSticky() {
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setResponse("{\"jsonrpc\":\"2.0\",\"id\":\"req-1\",\"result\":{\"status\":\"accepted\"}}");
        router.routeCreate(createCtx("agent-9"));
        assertThat(ownerIndex.find("tenant-1", "task-7")).isEmpty();
    }

    @Test
    void routeStreamBridgesFramesAndWritesStickyOnFirstTaskId() {
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setFrames(java.util.List.of(
                "{\"result\":{\"id\":\"task-stream\"}}",
                "{\"result\":{\"status\":\"working\"}}"));
        java.util.List<String> collected = router.routeStream(createCtx("agent-9")).toList();
        assertThat(collected).containsExactly(
                "{\"result\":{\"id\":\"task-stream\"}}",
                "{\"result\":{\"status\":\"working\"}}");
        // sticky bound from the first frame carrying a taskId
        assertThat(ownerIndex.find("tenant-1", "task-stream").map(OwnerIndex.OwnerBinding::routeHandle))
                .contains("h1");
    }

    @Test
    void routeStreamWritesStickyFromResultTaskIdField() {
        // Real A2A status-update frames use result.taskId (not result.id).
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setFrames(java.util.List.of(
                "{\"jsonrpc\":\"2.0\",\"result\":{\"kind\":\"status-update\",\"taskId\":\"task-a2a\","
                        + "\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}"));
        router.routeStream(createCtx("agent-9")).toList();
        assertThat(ownerIndex.find("tenant-1", "task-a2a").map(OwnerIndex.OwnerBinding::routeHandle))
                .contains("h1");
    }

    private static GovernanceContext resumeCtx(String taskId) {
        GovernanceContext ctx = new GovernanceContext();
        ctx.setTenantId("tenant-1");
        ctx.setTaskId(taskId);
        ctx.setRawBody("{\"jsonrpc\":\"2.0\",\"params\":{\"message\":{\"taskId\":\"" + taskId + "\",\"parts\":[]}}}");
        return ctx;
    }

    @Test
    void resumeReachesStickyOwnerWithoutSearch() {
        ownerIndex.put("tenant-1", "task-7", "h1", "svc-rt");
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setResponse(TASK_BODY);
        String resp = router.routeResume(resumeCtx("task-7"));
        assertThat(resp).isEqualTo(TASK_BODY);
        assertThat(runtime.lastEndpoint()).isEqualTo(ENDPOINT);
        assertThat(runtime.lastBody()).doesNotContain("\"tenant\":\"tenant-1\"");
        // resume must NOT re-select via search (S3 invariant)
        assertThat(rdc.lastAgentId()).isNull();
    }

    @Test
    void stickyMissWithoutTargetInfoReturnsOwnershipUnknown() {
        // M1-2: resumeCtx carries no agentId (no target info) -> the verify chain
        // cannot run -> ROUTE_OWNERSHIP_UNKNOWN(-32055), no registry search, no
        // runtime call.
        Throwable thrown = catchThrowable(() -> router.routeResume(resumeCtx("ghost")));
        assertThat(thrown).isInstanceOf(MethodResultException.class);
        if (thrown instanceof MethodResultException mre) {
            assertThat(mre.errorCode()).isEqualTo(ErrorCodes.ROUTE_OWNERSHIP_UNKNOWN);
        }
        assertThat(rdc.lastAgentId()).as("verify chain must not search without target info").isNull();
        assertThat(runtime.lastEndpoint()).as("no runtime call without target info").isNull();
    }

    @Test
    void stickyMissWithTargetInfoRunsVerifyChainAndForwardsOriginalBody() {
        // M1-2: miss WITH target info -> verify chain (search -> select -> resolve)
        // forwards the ORIGINAL request body; runtime -32001 passes through per the
        // verify result; the verify result is NOT written to the owner index.
        rdc.setCandidates(List.of(new AgentCardRoute("h9", "svc-9", 1)));
        rdc.setResolved(new ResolvedRoute(ENDPOINT, "/a2a"));
        runtime.setResponse("{\"jsonrpc\":\"2.0\",\"id\":\"req-1\",\"error\":{\"code\":-32001,"
                + "\"message\":\"Task not found\"}}");
        GovernanceContext ctx = resumeCtx("ghost");
        ctx.setAgentId("agent-9");

        String resp = router.routeResume(ctx);

        assertThat(resp).contains("-32001");
        assertThat(rdc.lastAgentId()).isEqualTo("agent-9");
        assertThat(runtime.lastEndpoint()).isEqualTo(ENDPOINT);
        assertThat(runtime.lastRouteKey()).isEqualTo("/a2a");
        assertThat(runtime.lastBody()).doesNotContain("\"tenant\":\"tenant-1\"");
        assertThat(ownerIndex.find("tenant-1", "ghost")).isEmpty();
    }

    @Test
    void resumePassesThroughRuntimeAssociationError() {
        ownerIndex.put("tenant-1", "task-7", "h1", "svc-rt");
        rdc.setResolved(new ResolvedRoute(ENDPOINT));
        runtime.setResponse("{\"jsonrpc\":\"2.0\",\"id\":\"req-1\",\"error\":{\"code\":-32001,"
                + "\"message\":\"Task not found\"}}");
        String resp = router.routeResume(resumeCtx("task-7"));
        // association error passed through as-is, not transformed into a new create
        assertThat(resp).contains("-32001");
    }

    private static GovernanceException asGovernanceException(Throwable thrown) {
        if (thrown instanceof GovernanceException ge) {
            return ge;
        }
        throw new AssertionError("expected GovernanceException but got: " + thrown);
    }
}
