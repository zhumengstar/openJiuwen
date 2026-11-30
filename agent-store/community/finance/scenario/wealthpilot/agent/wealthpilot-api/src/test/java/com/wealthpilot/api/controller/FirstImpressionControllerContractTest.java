/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wealthpilot.agent.impression.ImpressionService;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * FirstImpressionController SSE 契约测试（复刻 SessionControllerChatContractTest 装配模式）。
 *
 * <p>核心防回归点：Python StreamingResponse headers（customers.py:211）同款响应头
 * Cache-Control:no-cache / X-Accel-Buffering:no——前端逐帧打字机效果依赖 no-buffering，
 * 头被误删时经 nginx 反代部署会整段缓冲（长时间白屏后一次性全文），必须测试可见；
 * 另锁定 data-only 帧 + done 收尾的 SSE 线格式。</p>
 */
class FirstImpressionControllerContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private ImpressionService impressionService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        impressionService = mock(ImpressionService.class);
        FirstImpressionController controller = new FirstImpressionController(impressionService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())

                // String 转换器在 Jackson 之前（SSE "data:"/"\n\n" 字符串块不被 JSON 引号包裹）
                .setMessageConverters(
                        new StringHttpMessageConverter(StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter(MAPPER))
                .build();
    }

    private static TextEvent text(String value) {
        TextEvent event = new TextEvent();
        event.setType("text");
        event.setText(value);
        return event;
    }

    @Test
    void stream_setsNoCacheAndNoBufferingHeaders_andSseContentType() throws Exception {
        when(impressionService.stream(3)).thenReturn(Flux.just(text("你"), text("好")));

        MvcResult result = mockMvc.perform(get("/api/customers/3/first-impression/stream"))
                .andExpect(status().isOk())
                .andReturn();

        MockHttpServletResponse response = result.getResponse();

        // Python StreamingResponse headers（customers.py:211）逐字同款
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-cache");
        assertThat(response.getHeader("X-Accel-Buffering")).isEqualTo("no");
        assertThat(response.getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);

        // data-only 帧（无 event: 行）+ done 收尾（泵负责补帧）
        List<Map<String, Object>> frames = parseFrames(
                finishAsync(result).getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(frames).containsExactly(
                Map.of("type", "text", "text", "你"),
                Map.of("type", "text", "text", "好"),
                Map.of("type", "done"));
    }

    // ---------- helpers（SessionControllerChatContractTest 同款） ----------

    private MvcResult finishAsync(MvcResult result) throws Exception {
        if (result.getRequest().isAsyncStarted() && result.getResponse().getContentAsByteArray().length == 0) {
            long deadline = System.currentTimeMillis() + 5000L;
            while (result.getResponse().getContentAsByteArray().length == 0
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
        }
        return result;
    }

    private List<Map<String, Object>> parseFrames(String body) throws Exception {
        List<Map<String, Object>> frames = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (line.startsWith("data:")) {
                frames.add(MAPPER.readValue(line.substring("data:".length()).trim(), MAP_TYPE));
            }
        }
        return frames;
    }
}
