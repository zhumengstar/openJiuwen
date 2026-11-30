/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.advice;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GlobalExceptionHandler 各分支契约测试（MockMvc standalone）：
 * 错误体一律 FastAPI 风格 {"detail":"..."}。
 */
class GlobalExceptionHandlerTest {
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new StubController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void responseStatusExceptionKeepsStatusCodeAndReasonAsDetail() throws Exception {
        mvc.perform(get("/stub/not-found"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("会话不存在"));
    }

    @Test
    void responseStatusExceptionWithoutReasonFallsBackToReasonPhrase() throws Exception {
        mvc.perform(get("/stub/gone"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.detail").value("Gone"));
    }

    @Test
    void validationFailureReturns400WithFirstFieldMessage() throws Exception {
        mvc.perform(post("/stub/valid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("message 不能为空"));
    }

    @Test
    void dataIntegrityViolationReturns409() throws Exception {
        mvc.perform(get("/stub/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("名称已存在"));
    }

    @Test
    void missingStaticResourceReturns404NotSwallowedAs500() throws Exception {
        mvc.perform(get("/stub/missing-resource"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Not Found"));
    }

    @Test
    void unexpectedExceptionReturns500WithGenericDetail() throws Exception {
        mvc.perform(get("/stub/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("内部错误"));
    }

    @Test
    void wrongMethodReturns405WithFastApiShapedDetailBody() throws Exception {
        // /stub/not-found 仅注册 GET → POST 触发 HttpRequestMethodNotSupportedException（方法白名单，405 分支）
        MvcResult result = mvc.perform(post("/stub/not-found"))
                .andExpect(status().isMethodNotAllowed())
                .andReturn();

        // Python 基线 FastAPI 对错误 method 返回 405 + {"detail":"Method Not Allowed"}（单键体）：
        // 若分支回归（如落入 500 兜底产出不同 JSON），前端错误分支将拿不到 detail
        String content = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        Map<String, Object> body = new ObjectMapper().readValue(
                content, new TypeReference<Map<String, Object>>() {
                });
        assertEquals(Map.of("detail", "Method Not Allowed"), body,
                "405 响应体必须是 {detail} 单键形状，实际=" + content);
    }

    /**
     * 各异常分支的桩控制器（仅测试用）
     */
    @RestController
    @RequestMapping("/stub")
    static class StubController {
        @GetMapping("/not-found")
        void notFound() {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }

        @GetMapping("/gone")
        void gone() {
            throw new ResponseStatusException(HttpStatus.GONE);
        }

        @GetMapping("/conflict")
        void conflict() {
            throw new DataIntegrityViolationException("UNIQUE constraint failed: models.name");
        }

        @GetMapping("/missing-resource")
        void missingResource() throws NoResourceFoundException {
            throw new NoResourceFoundException(HttpMethod.GET, "assets/nope.js");
        }

        @GetMapping("/boom")
        void boom() {
            throw new IllegalStateException("secret internals must not leak");
        }

        @PostMapping("/valid")
        void valid(@Valid @RequestBody StubDto dto) {
            // no-op：仅触发校验分支
        }
    }

    static class StubDto {
        @NotBlank(message = "message 不能为空")
        private String message;

        /**
         * getMessage.
         *
         * @return result
         */
        public String getMessage() {
            return message;
        }

        /**
         * setMessage.
         *
         * @param message message
         */
        public void setMessage(String message) {
            this.message = message;
        }
    }
}
