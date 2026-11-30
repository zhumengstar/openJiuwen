/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.a2aproject.sdk.spec.StreamingEventKind;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;

/**
 * Verifies HTTP parsing, content negotiation, and stable Custom REST responses.
 *
 * @since 0.1.0
 */
class CustomRestHandlerTest {
    @Test
    void nonSerializableBlockingProjectionUsesStableAdapterErrorResponse() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = mock(CustomRestA2ABridge.Prepared.class);
        when(prepared.stream()).thenReturn(false);
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(new SelfReference());
        when(bridge.projectError(any(), any())).thenReturn(Map.of("error", "safe"));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());

        var response = handler.handle(jsonRequest(), Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).isEqualTo(Map.of("error", "safe"));
        ArgumentCaptor<CustomRestFailure> failure = ArgumentCaptor.forClass(CustomRestFailure.class);
        verify(bridge).projectError(failure.capture(), any());
        assertThat(failure.getValue().getCode()).isEqualTo("adapter_execution_failed");
    }

    @Test
    void capturesLowercaseMultiValueHeadersQueryPathAndBody() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = jsonRequest();
        request.addHeader("X-Test", "one");
        request.addHeader("X-Test", "two");
        request.setParameter("q", "a", "b");

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        ArgumentCaptor<CustomRestProtocolAdapter.Context> context = ArgumentCaptor
                .forClass(CustomRestProtocolAdapter.Context.class);
        verify(bridge).prepare(context.capture(), org.mockito.ArgumentMatchers.eq(false));
        assertThat(context.getValue().headers()).containsEntry("x-test", java.util.List.of("one", "two"));
        assertThat(context.getValue().queryParams()).containsEntry("q", java.util.List.of("a", "b"));
        assertThat(context.getValue().pathVariables()).containsEntry("conversation_id", "conversation");
        assertThat(context.getValue().body()).containsEntry("input", "hello");
    }

    @Test
    void acceptsSseWhenAnyAcceptHeaderValueAllowsIt() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = jsonRequest();
        request.removeHeader("Accept");
        request.addHeader("Accept", "application/json");
        request.addHeader("Accept", "text/event-stream");

        handler.handle(request, Map.of("conversation_id", "conversation"));

        verify(bridge).prepare(any(), org.mockito.ArgumentMatchers.eq(true));
    }

    @Test
    void rejectsSseWhenSpecificMediaRangeHasZeroQuality() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = jsonRequest();
        request.removeHeader(HttpHeaders.ACCEPT);
        request.addHeader(HttpHeaders.ACCEPT, "text/event-stream;q=0, */*;q=1");

        handler.handle(request, Map.of("conversation_id", "conversation"));

        verify(bridge).prepare(any(), org.mockito.ArgumentMatchers.eq(false));
    }

    @Test
    void streamingResponseDisablesProxyCachingAndBuffering() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = mock(CustomRestA2ABridge.Prepared.class);
        when(prepared.stream()).thenReturn(true);
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        Flow.Publisher<StreamingEventKind> publisher = subscriber -> {
        };
        when(bridge.executeStream(prepared)).thenReturn(publisher);
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = jsonRequest();
        request.removeHeader(HttpHeaders.ACCEPT);
        request.addHeader(HttpHeaders.ACCEPT, "text/event-stream");

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-cache, no-transform");
        assertThat(response.getHeaders().getFirst(HttpHeaders.CONNECTION)).isEqualTo("keep-alive");
        assertThat(response.getHeaders().getFirst("X-Accel-Buffering")).isEqualTo("no");
    }

    @Test
    void multipartRequestPopulatesFilesAndFormFields() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("multipart/form-data");
        request.addPart(new org.springframework.mock.web.MockPart("attachment", "report.pdf", new byte[] {1, 2, 3},
                org.springframework.http.MediaType.APPLICATION_PDF));
        request.addPart(new org.springframework.mock.web.MockPart("message",
                "analyze the report".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        request.addHeader("Accept", "application/json");

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        ArgumentCaptor<CustomRestProtocolAdapter.Context> context = ArgumentCaptor
                .forClass(CustomRestProtocolAdapter.Context.class);
        verify(bridge).prepare(context.capture(), org.mockito.ArgumentMatchers.eq(false));
        assertThat(context.getValue().files()).hasSize(1);
        assertThat(context.getValue().files().get(0).fieldName()).isEqualTo("attachment");
        assertThat(context.getValue().files().get(0).filename()).isEqualTo("report.pdf");
        assertThat(context.getValue().files().get(0).contentType()).isEqualTo("application/pdf");
        assertThat(context.getValue().files().get(0).bytes()).containsExactly(1, 2, 3);
        assertThat(context.getValue().body()).containsEntry("message", "analyze the report");
    }

    @Test
    void multipartRequestWithoutFilesPassesEmptyFilesToAdapter() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("multipart/form-data");
        request.addPart(new org.springframework.mock.web.MockPart("message",
                "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        request.addHeader("Accept", "application/json");

        handler.handle(request, Map.of("conversation_id", "conversation"));

        ArgumentCaptor<CustomRestProtocolAdapter.Context> context = ArgumentCaptor
                .forClass(CustomRestProtocolAdapter.Context.class);
        verify(bridge).prepare(context.capture(), org.mockito.ArgumentMatchers.eq(false));
        assertThat(context.getValue().files()).isEmpty();
        assertThat(context.getValue().body()).containsEntry("message", "hello");
    }

    @Test
    void multipartFormFieldsParseJsonValuesIntoStructuredBodyEntries() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("multipart/form-data");
        request.addPart(new org.springframework.mock.web.MockPart("message",
                "查询订单".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        request.addPart(new org.springframework.mock.web.MockPart("order_ctx",
                "{\"channel\":\"app\",\"vip\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        request.addPart(new org.springframework.mock.web.MockPart("order_ref",
                "ORD-2026-001".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        request.addHeader("Accept", "application/json");

        handler.handle(request, Map.of("conversation_id", "conversation"));

        ArgumentCaptor<CustomRestProtocolAdapter.Context> context = ArgumentCaptor
                .forClass(CustomRestProtocolAdapter.Context.class);
        verify(bridge).prepare(context.capture(), org.mockito.ArgumentMatchers.eq(false));
        // JSON-parsable field value becomes a structured map; non-JSON value stays a string
        assertThat(context.getValue().body().get("order_ctx"))
                .isEqualTo(Map.of("channel", "app", "vip", true));
        assertThat(context.getValue().body().get("order_ref")).isEqualTo("ORD-2026-001");
        assertThat(context.getValue().body().get("message")).isEqualTo("查询订单");
    }

    @Test
    void multipartFormFieldsKeepInvalidJsonAsPlainString() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("multipart/form-data");
        request.addPart(new org.springframework.mock.web.MockPart("note",
                "{\"channel\": broken json".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        request.addHeader("Accept", "application/json");

        handler.handle(request, Map.of("conversation_id", "conversation"));

        ArgumentCaptor<CustomRestProtocolAdapter.Context> context = ArgumentCaptor
                .forClass(CustomRestProtocolAdapter.Context.class);
        verify(bridge).prepare(context.capture(), org.mockito.ArgumentMatchers.eq(false));
        // unparsable value must survive verbatim as a String, no exception surfaced
        assertThat(context.getValue().body().get("note")).isEqualTo("{\"channel\": broken json");
    }

    @Test
    void multipartFileWithinContainerLimitReachesAdapter() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("multipart/form-data");
        // 11MB：超过 SPI 层 10MB raw 限额但低于 FEAT-036 §6.2 容器层 12MB 上限，
        // 应通过容器解析进入 Context.files，由后续 A2aPartRules 拒绝（双层约束分层验证）。
        request.addPart(new org.springframework.mock.web.MockPart("attachment", "big.bin", new byte[11 * 1024 * 1024],
                org.springframework.http.MediaType.APPLICATION_OCTET_STREAM));
        request.addHeader("Accept", "application/json");

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        ArgumentCaptor<CustomRestProtocolAdapter.Context> context = ArgumentCaptor
                .forClass(CustomRestProtocolAdapter.Context.class);
        verify(bridge).prepare(context.capture(), org.mockito.ArgumentMatchers.eq(false));
        assertThat(context.getValue().files()).hasSize(1);
        assertThat(context.getValue().files().get(0).bytes()).hasSize(11 * 1024 * 1024);
    }

    @Test
    void multipartRequestKeepsAllFilesUnderTheSameFieldName() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        when(bridge.projectError(any(), any())).thenReturn(Map.of("error", "invalid_multipart"));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("multipart/form-data");
        request.addPart(new org.springframework.mock.web.MockPart("attachments", "file-1.pdf", new byte[] {1},
                org.springframework.http.MediaType.APPLICATION_PDF));
        request.addPart(new org.springframework.mock.web.MockPart("attachments", "file-2.pdf", new byte[] {2, 3},
                org.springframework.http.MediaType.APPLICATION_PDF));
        request.addHeader("Accept", "application/json");

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        ArgumentCaptor<CustomRestProtocolAdapter.Context> context = ArgumentCaptor
                .forClass(CustomRestProtocolAdapter.Context.class);
        verify(bridge).prepare(context.capture(), org.mockito.ArgumentMatchers.eq(false));
        assertThat(context.getValue().files()).hasSize(2);
        assertThat(context.getValue().files().get(0).fieldName()).isEqualTo("attachments");
        assertThat(context.getValue().files().get(0).filename()).isEqualTo("file-1.pdf");
        assertThat(context.getValue().files().get(0).bytes()).containsExactly(1);
        assertThat(context.getValue().files().get(1).fieldName()).isEqualTo("attachments");
        assertThat(context.getValue().files().get(1).filename()).isEqualTo("file-2.pdf");
        assertThat(context.getValue().files().get(1).bytes()).containsExactly(2, 3);
    }

    @Test
    void multipartResolutionFailureMapsToStableBadRequest() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        when(bridge.projectError(any(), any())).thenReturn(Map.of("error", "invalid_multipart"));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        // 模拟容器层 multipart 解析失败：Content-Type 声明 multipart 但 getParts() 抛出异常，
        // resolveMultipart 会包装为 MultipartException，应映射为稳定 400 invalid_multipart 表面
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation") {
            @Override
            public java.util.Collection<jakarta.servlet.http.Part> getParts() throws jakarta.servlet.ServletException {
                throw new jakarta.servlet.ServletException("broken multipart payload");
            }
        };
        request.setContentType("multipart/form-data");
        request.addHeader("Accept", "application/json");

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        ArgumentCaptor<CustomRestFailure> failure = ArgumentCaptor.forClass(CustomRestFailure.class);
        verify(bridge).projectError(failure.capture(), any());
        assertThat(failure.getValue().getCode()).isEqualTo("invalid_multipart");
        verify(bridge, never()).prepare(any(), anyBoolean());
    }

    @Test
    void successfulMultipartRequestCleansUpResolvedParts() throws Exception {
        // cleanupMultipart 会调用每个已解析 part 的 delete()（Spring 内部对清理失败
        // 仅记 warn 日志，不会抛出）。此处通过可追踪 delete 调用的 MockPart 断言：
        // 解析成功路径确实执行了清理
        List<String> deleteCalls = new ArrayList<>();
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        CustomRestA2ABridge.Prepared prepared = blockingPrepared();
        when(bridge.prepare(any(), anyBoolean())).thenReturn(prepared);
        when(bridge.executeBlocking(prepared)).thenReturn(Map.of("ok", true));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("multipart/form-data");
        request.addPart(new TrackingDeleteMockPart("attachments", "file-1.pdf", new byte[] {1}, deleteCalls));
        request.addHeader("Accept", "application/json");

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(deleteCalls).hasSize(1);
        assertThat(deleteCalls.get(0)).isEqualTo("attachments");
    }

    /**
     * MockPart that records delete() invocations into a caller-owned list so
     * cleanup behavior is observable without a real container temporary-file
     * store and without shared mutable state across tests.
     */
    static final class TrackingDeleteMockPart extends org.springframework.mock.web.MockPart {
        private final List<String> deleteCalls;

        TrackingDeleteMockPart(String name, String filename, byte[] content, List<String> deleteCalls) {
            super(name, filename, content);
            this.deleteCalls = deleteCalls;
        }

        @Override
        public void delete() {
            deleteCalls.add(getName());
        }
    }

    // 注：容器层 12MB/100MB 上限（spring.servlet.multipart.max-file-size / max-request-size）由
    // MultipartConfigElement 在真容器（Tomcat）servlet part 解析阶段执行，MockHttpServletRequest
    // 不模拟该限制，故 13MB 拒绝路径无法在单元层验证，由各 demo 宿主 application.yml 配置 +
    // FEAT-036 §6.2 文档约束保障。

    @Test
    void dispatcherLevelMultipartFailureMapsToStableBadRequest() {
        // DispatcherServlet.checkMultipart 在 handler 方法执行前解析 multipart，
        // 缺失 boundary 的请求在该阶段抛 MultipartException；advice 层
        // @ExceptionHandler 应映射为稳定 400 invalid_multipart，而非框架默认 500
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        when(bridge.projectError(any(), any())).thenReturn(Map.of("error", "invalid_multipart"));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());

        var response = handler.handleMultipartFailure(
                new org.springframework.web.multipart.MultipartException("no multipart boundary"));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).isEqualTo(Map.of("error", "invalid_multipart"));
        ArgumentCaptor<CustomRestFailure> failure = ArgumentCaptor.forClass(CustomRestFailure.class);
        verify(bridge).projectError(failure.capture(), any());
        assertThat(failure.getValue().getCode()).isEqualTo("invalid_multipart");
        verify(bridge, never()).prepare(any(), anyBoolean());
    }

    // 注：pre-mapping 阶段（checkMultipart 抛出 MultipartException 时）DispatcherServlet 尚未
    // 完成 handler mapping，processHandlerException 收到 handler=null。Spring 的
    // HandlerTypePredicate.test(null) 对带 assignableTypes/basePackages/annotations 选择器的
    // advice 一律返回 false，因此 advice 必须全局注册；作用域收敛改为在 handler 方法内按
    // query-path 做路径匹配守卫（仅匹配该入口的请求才映射 400，其余原样上抛）。

    @Test
    void adviceHandlesMultipartFailureOnConfiguredQueryPath() {
        // 缺 boundary 请求打到 custom-rest 入口路径（含 URI 模板变量）→ 400 invalid_multipart
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        when(bridge.projectError(any(), any())).thenReturn(Map.of("error", "invalid_multipart"));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        var advice = new CustomRestAutoConfiguration.CustomRestMultipartAdvice(handler,
                "/v1/projects/{project_id}/conversations/{conversation_id}");

        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/v1/projects/project-1/conversations/conv-3");
        var response = advice.handleMultipartFailure(
                new org.springframework.web.multipart.MultipartException("no multipart boundary"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).isEqualTo(Map.of("error", "invalid_multipart"));
        verify(bridge, never()).prepare(any(), anyBoolean());
    }

    @Test
    void adviceRethrowsMultipartFailureOutsideConfiguredQueryPath() {
        // 其他控制器的 multipart 失败不归本 advice 管：原样上抛，宿主自有 advice 仍可处理
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        var advice = new CustomRestAutoConfiguration.CustomRestMultipartAdvice(handler, "/custom/{id}");

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/other/upload");
        var exception = new org.springframework.web.multipart.MultipartException("no multipart boundary");

        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> advice.handleMultipartFailure(exception, request))
                .isSameAs(exception);
        verify(bridge, never()).projectError(any(), any());
    }

    @Test
    void rejectsNonJsonBodyBeforeCallingAdapter() throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        when(bridge.projectError(any(), any())).thenReturn(Map.of("error", "unsupported"));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("text/plain");
        request.setContent("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        var response = handler.handle(request, Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(415);
        verify(bridge, never()).prepare(any(), anyBoolean());
    }

    @Test
    void rejectsMalformedJsonWithInvalidJsonCode() throws Exception {
        assertRequestFailureCode("{not valid", "invalid_json");
    }

    @Test
    void rejectsNonObjectJsonWithInvalidCustomRequestCode() throws Exception {
        for (String body : List.of("[]", "42", "\"value\"", "null")) {
            assertRequestFailureCode(body, "invalid_custom_request");
        }
    }

    private static void assertRequestFailureCode(String body, String expectedCode) throws Exception {
        CustomRestA2ABridge bridge = mock(CustomRestA2ABridge.class);
        when(bridge.projectError(any(), any())).thenReturn(Map.of("error", "invalid request"));
        var handler = new CustomRestAutoConfiguration.CustomRestHandler(bridge, new ObjectMapper());

        var response = handler.handle(jsonRequest(body), Map.of("conversation_id", "conversation"));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        ArgumentCaptor<CustomRestFailure> failure = ArgumentCaptor.forClass(CustomRestFailure.class);
        verify(bridge).projectError(failure.capture(), any());
        assertThat(failure.getValue().getCode()).isEqualTo(expectedCode);
        verify(bridge, never()).prepare(any(), anyBoolean());
    }

    private static CustomRestA2ABridge.Prepared blockingPrepared() {
        CustomRestA2ABridge.Prepared prepared = mock(CustomRestA2ABridge.Prepared.class);
        when(prepared.stream()).thenReturn(false);
        return prepared;
    }

    private static MockHttpServletRequest jsonRequest() {
        return jsonRequest("{\"input\":\"hello\"}");
    }

    private static MockHttpServletRequest jsonRequest(String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/custom/conversation");
        request.setContentType("application/json");
        request.setContent(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        request.addHeader("Accept", "application/json");
        return request;
    }

    private static final class SelfReference {
        /**
         * Returns this object to create a serialization cycle for the test.
         *
         * @return this object
         */
        public SelfReference getSelf() {
            return this;
        }
    }
}
