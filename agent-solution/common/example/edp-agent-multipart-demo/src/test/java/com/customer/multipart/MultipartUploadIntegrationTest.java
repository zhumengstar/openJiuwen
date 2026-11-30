/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.multipart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.edp.config.EdpaCustomRestAdapter;
import com.openjiuwen.service.app.custom.rest.CustomRestAutoConfiguration;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;

import jakarta.servlet.http.HttpServletRequest;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockPart;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.multipart.MultipartResolver;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * End-to-end sample verification (design FEAT-036 §4.6, R-EDPAgent-1):
 * multipart upload → CustomRestHandler → engine sample adapter
 * {@link EdpaCustomRestAdapter} → {@code Part(text)} / {@code Part(raw)} /
 * {@code Part(data)} mapping, including the A2aPartRules validation inside
 * CustomRestA2ABridge. Only the terminal agent runtime
 * ({@link RequestHandler} / {@link TaskStore}) is mocked.
 *
 * @since 2026-08-28
 */
class MultipartUploadIntegrationTest {
    private static final String QUERY_PATH = "/v1/projects/{project_id}/conversations/{conversation_id}";

    private AnnotationConfigWebApplicationContext context;

    private MockMvc mockMvc;

    private RequestHandler requestHandler;

    private TaskStore taskStore;

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("openjiuwen.service.custom-rest.query-path", QUERY_PATH)));
        context.register(CustomRestSlice.class, CustomRestAutoConfiguration.class);
        context.refresh();
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        requestHandler = context.getBean(RequestHandler.class);
        taskStore = context.getBean(TaskStore.class);
        when(taskStore.list(any())).thenReturn(new ListTasksResult(List.of()));
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void multipartUploadIsMappedToTextFileAndLabelTextParts() throws Exception {
        byte[] contract = {1, 2, 3};
        Task task = Task.builder().id("task-1").contextId("conv-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).history(List.of()).build();
        when(requestHandler.onMessageSend(any(), any())).thenReturn(task);

        mockMvc.perform(post(QUERY_PATH, "project-1", "conv-1")
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .accept(MediaType.APPLICATION_JSON)
                        .with(request -> {
                            request.addPart(new MockPart("message",
                                    "review the loan contract".getBytes(StandardCharsets.UTF_8)));
                            request.addPart(new MockPart("contract", "contract.pdf", contract,
                                    MediaType.APPLICATION_PDF));
                            request.addPart(new MockPart("order_ref",
                                    "ORD-2026-001".getBytes(StandardCharsets.UTF_8)));
                            return request;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task_id").value("task-1"))
                .andExpect(jsonPath("$.state").value("TASK_STATE_COMPLETED"));

        ArgumentCaptor<MessageSendParams> params = ArgumentCaptor.forClass(MessageSendParams.class);
        verify(requestHandler).onMessageSend(params.capture(), any());
        List<Part<?>> parts = params.getValue().message().parts();
        assertThat(parts).hasSize(3);
        assertThat(parts.get(0)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("review the loan contract"));
        assertThat(parts.get(1)).isInstanceOfSatisfying(FilePart.class, part -> assertThat(part.file())
                .isInstanceOfSatisfying(FileWithBytes.class, file -> {
                    assertThat(file.bytes()).isEqualTo(Base64.getEncoder().encodeToString(contract));
                    assertThat(file.name()).isEqualTo("contract.pdf");
                }));
        assertThat(parts.get(2)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("\norder_ref: ORD-2026-001"));
    }

    @Test
    void multipartUploadWithoutFilesKeepsSingleTextPart() throws Exception {
        Task task = Task.builder().id("task-2").contextId("conv-2")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).history(List.of()).build();
        when(requestHandler.onMessageSend(any(), any())).thenReturn(task);

        mockMvc.perform(post(QUERY_PATH, "project-1", "conv-2")
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .accept(MediaType.APPLICATION_JSON)
                        .with(request -> {
                            request.addPart(new MockPart("message", "hello".getBytes(StandardCharsets.UTF_8)));
                            return request;
                        }))
                .andExpect(status().isOk());

        ArgumentCaptor<MessageSendParams> params = ArgumentCaptor.forClass(MessageSendParams.class);
        verify(requestHandler).onMessageSend(params.capture(), any());
        List<Part<?>> parts = params.getValue().message().parts();
        assertThat(parts).hasSize(1);
        assertThat(parts.get(0)).isInstanceOf(TextPart.class);
    }

    @Test
    void brokenMultipartBodyMapsToStableBadRequest() throws Exception {
        // DispatcherServlet.checkMultipart resolves multipart before handler mapping;
        // a body without a boundary throws MultipartException at that stage where the
        // controller's own @ExceptionHandler cannot apply (no mapped handler exists yet).
        // The ThrowingBoundaryResolver below replays exactly that failure, mirroring
        // what a real container's part parser throws; the controller advice must map it
        // to the stable 400 invalid_multipart surface (design FEAT-036 §6.2), not the
        // framework default 500.
        mockMvc.perform(post(QUERY_PATH, "project-1", "conv-3")
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .accept(MediaType.APPLICATION_JSON)
                        .content("--garbage--"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_multipart"));

        verify(requestHandler, never()).onMessageSend(any(), any());
    }

    /**
     * Demo wiring: the engine sample adapter is the only CustomRestProtocolAdapter;
     * the terminal agent runtime is mocked so the test exercises the real
     * MVC → bridge → adapter stack deterministically.
     */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class CustomRestSlice {
        @Bean
        CustomRestProtocolAdapter customRestProtocolAdapter() {
            return new EdpaCustomRestAdapter(new com.openjiuwen.edp.config.EdpaSpringBootConfig());
        }

        /**
         * Replays the DispatcherServlet-level failure a real container produces for a
         * multipart body without a boundary: the request is recognized as multipart,
         * but part parsing throws. Delegates to the standard resolver otherwise so
         * the valid upload cases keep exercising the real resolution path.
         *
         * @return the boundary-failing multipart resolver
         */
        @Bean
        MultipartResolver multipartResolver() {
            return new ThrowingBoundaryResolver();
        }

        @Bean
        RequestHandler requestHandler() {
            return Mockito.mock(RequestHandler.class);
        }

        @Bean
        TaskStore taskStore() {
            return Mockito.mock(TaskStore.class);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    /**
     * Resolver that fails multipart resolution exactly where a real container does:
     * when the declared multipart body carries no parseable boundary. Everything
     * else delegates to {@link StandardServletMultipartResolver}.
     */
    static final class ThrowingBoundaryResolver implements MultipartResolver {
        private final StandardServletMultipartResolver delegate = new StandardServletMultipartResolver();

        @Override
        public boolean isMultipart(HttpServletRequest request) {
            return delegate.isMultipart(request);
        }

        @Override
        public MultipartHttpServletRequest resolveMultipart(HttpServletRequest request)
                throws MultipartException {
            try {
                // MockMvc-backed valid uploads already carry parsed parts; a raw
                // "--garbage--" body does not, and the standard resolver would treat
                // it as an empty multipart. Fail that case exactly where a real
                // container's part parser fails.
                if (request.getParts().isEmpty()
                        && (request.getContentType() == null || !request.getContentType().contains("boundary="))) {
                    throw new MultipartException("no multipart boundary");
                }
            } catch (java.io.IOException | jakarta.servlet.ServletException exception) {
                throw new MultipartException("multipart part access failed", exception);
            }
            return delegate.resolveMultipart(request);
        }

        @Override
        public void cleanupMultipart(MultipartHttpServletRequest request) {
            delegate.cleanupMultipart(request);
        }
    }
}
