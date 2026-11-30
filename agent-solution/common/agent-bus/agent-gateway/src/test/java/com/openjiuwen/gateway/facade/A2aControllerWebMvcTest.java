/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.gateway.routing.MalformedRouteHandleException;
import com.openjiuwen.gateway.direct.FakeAgentRuntimeClient;
import com.openjiuwen.gateway.governance.GovernanceErrorHandler;
import com.openjiuwen.gateway.governance.GovernancePipeline;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.CredentialDirectory;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.governance.idempotency.IdempotencyRule;
import com.openjiuwen.gateway.governance.tenant.TenantResolver;
import com.openjiuwen.gateway.governance.validate.ParamValidator;
import com.openjiuwen.gateway.obs.AuditEvent;
import com.openjiuwen.gateway.obs.AuditSink;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.path.PathSelector;
import com.openjiuwen.gateway.routing.AgentCardRoute;
import com.openjiuwen.gateway.routing.FakeRdcRouteClient;
import com.openjiuwen.gateway.routing.ResolvedRoute;
import com.openjiuwen.gateway.routing.Router;
import com.openjiuwen.gateway.routing.InMemoryOwnerIndex;
import com.openjiuwen.gateway.routing.OwnerIndex;
import com.openjiuwen.gateway.sse.SseBridge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

/**
 * Module-integration test for the A2A facade: governance G1–G5 + the create
 * direct-route path (FEAT-011 L2 §3, §4). Real governance + routing components;
 * credential directory, audit sink, RDC and runtime are faked. State is cleared
 * before each test.
 */
@WebMvcTest(controllers = A2aController.class)
@Import({AuthRule.class, TenantResolver.class, ParamValidator.class, IdempotencyRule.class,
        GovernanceAuditor.class, GovernanceErrorHandler.class, GovernancePipeline.class, A2aDispatcher.class,
        Router.class, InMemoryOwnerIndex.class,
        SseBridge.class, PathSelector.class})
class A2aControllerWebMvcTest {
    private static final String VALID_CREATE =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String CREATE_WITH_AGENT =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String NO_AGENT_CREATE =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]}}}";
    private static final String EMPTY_AGENT_ID =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"\"}}}";
    private static final String BAD_METHOD =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"message/send\",\"params\":{}}";
    private static final String BODY_A =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m-dup\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String BODY_B =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m-dup\",\"parts\":[{\"text\":\"bye\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String NO_MESSAGE_ID =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String RESUME_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m-res\",\"taskId\":\"task-1\",\"parts\":[]}}}";
    private static final String CONTINUE_INPUT_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"ci-1\",\"taskId\":\"task-ci\","
                    + "\"contextId\":\"conv-1\",\"parts\":[{\"text\":\"补充：138xxxx\"}]}}}";
    private static final String TASK_RESPONSE =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"id\":\"task-9\"}}";
    private static final String STREAM_CREATE =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendStreamingMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"ms\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String SUBSCRIBE_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"3\",\"method\":\"SubscribeToTask\","
                    + "\"params\":{\"id\":\"task-sub\"}}";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private IdempotencyRule idempotencyRule;
    @Autowired
    private CapturingAuditSink auditSink;
    @Autowired
    private FakeRdcRouteClient rdc;
    @Autowired
    private FakeAgentRuntimeClient runtime;
    @Autowired
    private InMemoryOwnerIndex sticky;

    @TestConfiguration
    static class TestConfig {
        @Bean
        CredentialDirectory credentialDirectory() {
            return token -> switch (token) {
                case "bound-token" -> Optional.of(new Principal("principal-1", "tenant-1"));
                case "unbound-token" -> Optional.of(new Principal("principal-2", null));
                default -> Optional.empty();
            };
        }

        @Bean
        CapturingAuditSink auditSink() {
            return new CapturingAuditSink();
        }

        @Bean
        FakeRdcRouteClient rdcRouteClient() {
            return new FakeRdcRouteClient();
        }

        @Bean
        FakeAgentRuntimeClient agentRuntimeClient() {
            return new FakeAgentRuntimeClient();
        }
    }

    static class CapturingAuditSink implements AuditSink {
        final java.util.List<AuditEvent> events = new java.util.ArrayList<>();

        @Override
        public void record(AuditEvent event) {
            events.add(event);
        }
    }

    @BeforeEach
    void resetState() {
        idempotencyRule.clear();
        auditSink.events.clear();
        sticky.clear();
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute("http://rt:8000"));
        rdc.setSearchThrowable(null);
        rdc.setResolveThrowable(null);
        runtime.setResponse(TASK_RESPONSE);
        runtime.reset();
        rdc.reset();
    }

    // --- G1 ---

    @Test
    void noAuthorizationReturns401AuthMissing() throws Exception {
        mvc.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_MISSING"));
    }

    @Test
    void nonBearerSchemeReturns401AuthInvalid() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Basic abc")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_INVALID"));
    }

    @Test
    void unknownTokenReturns401AuthInvalid() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer nope")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_INVALID"));
    }

    // --- G2 ---

    @Test
    void unboundCredentialReturns403TenantUnresolved() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer unbound-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_UNRESOLVED"));
    }

    @Test
    void conflictingSelfReportStillPasses() throws Exception {
        mvc.perform(post("/a2a")
                        .header("Authorization", "Bearer bound-token")
                        .header("X-Tenant-Id", "tenant-other")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isOk());
    }

    // --- G3 ---

    @Test
    void emptyAgentIdOnRootCreateReturns32602MethodResult() throws Exception {
        // §8.2 根入口二级判别: root create with a blank metadata.agentId carries no usable
        // target info -> MethodResultException (200 + -32602 standard face), guidance to the
        // discovery endpoint — not the legacy flat 400.
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(EMPTY_AGENT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32602))
                .andExpect(jsonPath("$.error.data.code").value("VALIDATION_FAILED"));
    }

    @Test
    void badMethodReturns400ValidationMethod() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(BAD_METHOD))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_METHOD"));
    }

    @Test
    void malformedBodyReturns400ValidationJsonrpc() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_JSONRPC"));
    }

    // --- G4 ---

    @Test
    void sameMessageIdDifferentBodyReturns409Conflict() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY_A))
                .andExpect(status().isOk());
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY_B))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_PAYLOAD_MISMATCH"));
    }

    @Test
    void createWithoutMessageIdProceedsTwice() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(NO_MESSAGE_ID))
                .andExpect(status().isOk());
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(NO_MESSAGE_ID))
                .andExpect(status().isOk());
    }

    @Test
    void sameKeySameBodyReplaysWithoutSecondRuntimeCall() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value("task-9"));
        assertThat(runtime.lastEndpoint()).isEqualTo("http://rt:8000");
        runtime.reset();
        // same messageId + same body -> REPLAY; runtime NOT called a second time
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value("task-9"));
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void createFailureReleasesInFlightSoRetryCanProceed() throws Exception {
        // first attempt fails at routing -> the in-flight record must be released
        rdc.setCandidates(List.of());
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isServiceUnavailable()); // ROUTE_NO_CANDIDATES
        // candidates now available; retry with the same messageId must NOT stay IN_FLIGHT
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value("task-9"));
        assertThat(runtime.lastEndpoint()).isEqualTo("http://rt:8000");
    }

    // --- G5 ---

    @Test
    void passedRequestIsAuditedPassedWithSelfGeneratedTraceId() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isOk());
        AuditEvent passed = auditSink.events.stream()
                .filter(e -> e.outcome() == AuditEvent.Outcome.PASSED).findFirst().orElseThrow();
        assertThat(passed.tenantId()).isEqualTo("tenant-1");
        assertThat(passed.method()).isEqualTo("SendMessage");
        assertThat(passed.traceId()).isNotBlank();
    }

    @Test
    void g1FailureAuditedAsRejectedWithStage() throws Exception {
        mvc.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        AuditEvent rejected = auditSink.events.stream()
                .filter(e -> e.outcome() == AuditEvent.Outcome.REJECTED).findFirst().orElseThrow();
        assertThat(rejected.rejectStage()).isEqualTo("G1");
        assertThat(rejected.code()).isEqualTo("AUTH_MISSING");
    }

    // --- S2 create direct route ---

    @Test
    void createWithAgentForwardsAndReturnsTaskBody() throws Exception {
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_WITH_AGENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value("task-9"))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("routeHandle", "http://rt:8000"));
        // original body forwarded verbatim (no params.tenant injection — hosted runtimes reject it)
        assertThat(runtime.lastBody()).doesNotContain("\"tenant\":\"tenant-1\"");
        // sticky bound; no routeHandle leaked to the client response
        assertThat(sticky.find("tenant-1", "task-9").map(OwnerIndex.OwnerBinding::routeHandle)).contains("h1");
    }

    @Test
    void createWithoutAgentOnRootReturns32602MethodResult() throws Exception {
        // §3.8 bypass flow: a standard client holding the raw RDC card posts to the root entry
        // without metadata.agentId -> 200 + -32602 envelope guiding it to the discovery endpoint;
        // no silent failure, no guessed target, runtime never called.
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(NO_AGENT_CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32602))
                .andExpect(jsonPath("$.error.data.code").value("VALIDATION_FAILED"));
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void emptyCandidatesReturnsRouteNoCandidates() throws Exception {
        rdc.setCandidates(List.of());
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ROUTE_NO_CANDIDATES"));
        // S5: routing failure must not call the runtime.
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void resolveFailureReturnsRouteResolveFailedAndSkipsRuntime() throws Exception {
        rdc.setResolved(null); // resolve throws
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ROUTE_RESOLVE_FAILED"));
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void malformedRouteHandleFromResolveReturns400RouteHandleInvalid() throws Exception {
        // FEAT-048 L2 §2.4: an undecodable handle / nacos tenant mismatch raises
        // MalformedRouteHandleException; the global advice maps it to 400 without
        // the Router growing a dedicated catch, and the runtime is never called.
        rdc.setResolveThrowable(new MalformedRouteHandleException("v2:undecodable"));
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ROUTE_HANDLE_INVALID"));
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void streamingCreateBridgesRuntimeFramesAsSse() throws Exception {
        runtime.setFrames(List.of("{\"result\":{\"id\":\"task-s\"}}", "{\"result\":{\"status\":\"working\"}}"));
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(STREAM_CREATE))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("event: jsonrpc", "data: {\"result\":{\"id\":\"task-s\"}}"));
        // sticky bound from the first streaming frame carrying a taskId
        assertThat(sticky.find("tenant-1", "task-s").map(OwnerIndex.OwnerBinding::routeHandle)).contains("h1");
    }

    @Test
    void streamingCreateReplaysFirstFrameWithoutSecondStream() throws Exception {
        runtime.setFrames(List.of("{\"result\":{\"id\":\"task-s\"}}", "{\"result\":{\"status\":\"working\"}}"));
        // first streaming create consumes the stream and completes the idempotency record
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(STREAM_CREATE))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));
        runtime.reset();
        // same-key retry -> REPLAY the stored first frame as a single JSON body;
        // must NOT open a second downstream stream
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(STREAM_CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value("task-s"));
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void streamingRequestAcceptEventStreamReturnsJsonErrorNot406() throws Exception {
        // A streaming client sends Accept: text/event-stream. When routing fails (no candidates),
        // the gateway must still return the stable JSON GatewayError — not a 406 from content
        // negotiation having no text/event-stream converter for the error body.
        rdc.setCandidates(List.of());
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON).content(STREAM_CREATE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ROUTE_NO_CANDIDATES"));
    }

    // --- DF-003: DIRECT transport failure before taskId -> UNKNOWN ---

    @Test
    void directCreateRuntimeTransportFailureReturnsDirectTransportUnknown() throws Exception {
        // invokeSync throws FORWARD_FAILED (transport); A2aController aborts G4 then converts
        // to DIRECT_TRANSPORT_UNKNOWN (retryable=false: do NOT retry original create).
        runtime.setSyncException(new GovernanceException(HttpStatus.BAD_GATEWAY, "FORWARD_FAILED",
                "Cannot reach runtime"));
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID_CREATE))
                .andExpect(status().isOk())                                            // B-class -> HTTP 200
                .andExpect(jsonPath("$.error.code").value(-32053))
                .andExpect(jsonPath("$.error.data.code").value("DIRECT_TRANSPORT_UNKNOWN"))
                .andExpect(jsonPath("$.error.data.retryable").value(false));
        // G4 abort preserved (A 方案): in-flight key released so a same-key retry can re-NEW.
        assertThat(idempotencyRule.isCompleted("tenant-1", "m1")).isEmpty();
    }

    @Test
    void streamCreateRuntimeTransportFailureReturnsDirectTransportUnknown() throws Exception {
        runtime.setOpenStreamException(new GovernanceException(HttpStatus.BAD_GATEWAY, "FORWARD_FAILED",
                "Cannot open runtime stream"));
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(STREAM_CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32053))
                .andExpect(jsonPath("$.error.data.code").value("DIRECT_TRANSPORT_UNKNOWN"))
                .andExpect(jsonPath("$.error.data.retryable").value(false));
    }

    @Test
    void streamingCreateRuntimeJsonrpcErrorIsPassedThroughNotConverted() throws Exception {
        // RUNTIME_JSONRPC_ERROR (verbatim runtime rejection) must NOT convert to UNKNOWN —
        // only FORWARD_FAILED (transport) converts.
        runtime.setOpenStreamException(new GovernanceException(HttpStatus.OK, "RUNTIME_JSONRPC_ERROR",
                "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32004,\"message\":\"terminal\"}}"));
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(STREAM_CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("RUNTIME_JSONRPC_ERROR"));
    }

    // --- S3 resume (sticky) ---

    @Test
    void resumeReachesStickyOwnerWithoutSearch() throws Exception {
        sticky.put("tenant-1", "task-1", "h1", "svc-rt");
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(RESUME_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value("task-9"));
        // resume routed to the resolved owner; no RDC search performed
        assertThat(runtime.lastEndpoint()).isEqualTo("http://rt:8000");
        assertThat(rdc.lastAgentId()).isNull();
    }

    @Test
    void stickyMissWithoutTargetInfoReturnsOwnershipUnknown() throws Exception {
        // M1-2: sticky cleared in @BeforeEach -> task-1 has no owner; the resume body carries no
        // metadata.agentId (no target info) -> ROUTE_OWNERSHIP_UNKNOWN (200 + JSON-RPC error),
        // never CONTINUATION_FAILED (§7.3 B-class table: miss 归 -32055).
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(RESUME_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32055))
                .andExpect(jsonPath("$.error.data.code").value("ROUTE_OWNERSHIP_UNKNOWN"));
    }

    // --- S4 continueInput (same wire as S3; reuses the sticky path) ---

    @Test
    void continueInputReachesOriginalOwner() throws Exception {
        sticky.put("tenant-1", "task-ci", "h1", "svc-rt");
        runtime.setResponse(
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"id\":\"task-ci\",\"status\":\"working\"}}");
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(CONTINUE_INPUT_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value("task-ci"));
        assertThat(runtime.lastEndpoint()).isEqualTo("http://rt:8000");
    }

    @Test
    void continueInputTerminalStateIsPassedThroughNotNewCreate() throws Exception {
        sticky.put("tenant-1", "task-ci", "h1", "svc-rt");
        runtime.setResponse("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"error\":{\"code\":-32004,\"message\":\"terminal\"}}");
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(CONTINUE_INPUT_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32004));
    }

    @Test
    void subscribeToTaskReturnsSseWithEventStreamContentType() throws Exception {
        // issue 137: SubscribeToTask DIRECT path must set Content-Type: text/event-stream
        // (other streaming paths do; handleSubscribeToTask previously omitted it).
        sticky.put("tenant-1", "task-sub", "h1", "svc-rt");
        rdc.setResolved(new ResolvedRoute("http://rt:8000"));
        runtime.setFrames(List.of("{\"result\":{\"id\":\"task-sub\"}}", "{\"result\":{\"status\":\"working\"}}"));
        mvc.perform(post("/a2a").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(SUBSCRIBE_BODY))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("event: jsonrpc", "data: {\"result\":{\"id\":\"task-sub\"}}"));
    }
}
