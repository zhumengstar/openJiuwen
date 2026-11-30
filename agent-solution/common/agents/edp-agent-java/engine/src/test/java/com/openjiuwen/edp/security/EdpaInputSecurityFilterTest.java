/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

/**
 * {@link EdpaInputSecurityFilter} 单元测试（Bug 190）。
 *
 * <p>用例覆盖 issue #190 测试脚本的三个维度（单 text 超长、parts 数量超限、请求体超大），
 * 请求体形态与 A2A JSON-RPC 真实入口一致（{@code params.message.parts[]}），
 * 确保校验发生在 runtime 将 parts 拍平为 content 之前。</p>
 *
 * @since 0.1.3
 */
class EdpaInputSecurityFilterTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private EdpaSpringBootConfig.InputSecurityConfig config;

    private EdpaInputSecurityFilter filter;

    @BeforeEach
    void setUp() {
        config = new EdpaSpringBootConfig.InputSecurityConfig();
        config.setMaxTextLength(100);
        config.setMaxPartsCount(5);
        config.setMaxBodySize(4096);
        filter = new EdpaInputSecurityFilter(config, MAPPER);
    }

    private static MockHttpServletRequest postRequest(byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/a2a");
        request.setContentType("application/json");
        request.setContent(body);
        return request;
    }

    private static byte[] a2aBody(String partsJson) {
        String json = "{\"jsonrpc\":\"2.0\",\"id\":\"tc-001\",\"method\":\"SendStreamingMessage\","
                + "\"params\":{\"message\":{\"role\":\"ROLE_USER\",\"parts\":" + partsJson
                + ",\"message_id\":\"msg-001\"}}}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("合规请求透传，下游读到的请求体与原始内容逐字节一致")
    void normalRequestPassesThroughWithBodyIntact() throws Exception {
        byte[] body = a2aBody("[{\"text\":\"推荐理财产品\"}]");
        MockHttpServletRequest request = postRequest(body);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNotNull(chain.getRequest(), "链路应被继续执行");
        byte[] downstream = chain.getRequest().getInputStream().readAllBytes();
        assertEquals(new String(body, StandardCharsets.UTF_8), new String(downstream, StandardCharsets.UTF_8));
        assertEquals(HttpStatus.OK.value(), response.getStatus());
    }

    @Test
    @DisplayName("Content-Length 超过 maxBodySize：返回 413，不读取请求体")
    void oversizedDeclaredBodyRejectedWith413() throws Exception {
        MockHttpServletRequest request = postRequest(new byte[8192]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNull(chain.getRequest(), "超限请求不应进入下游");
        assertEquals(413, response.getStatus());
        JsonNode error = MAPPER.readTree(response.getContentAsByteArray()).get("error");
        assertEquals(-32600, error.get("code").asInt());
    }

    @Test
    @DisplayName("Content-Length 未声明（chunked 场景）但实际流字节数超限：返回 413")
    void oversizedStreamedBodyRejectedWith413() throws Exception {
        // 模拟 chunked 传输：Content-Length 不可知（-1），只能靠按字节计数读取截断
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/a2a") {
            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.setContentType("application/json");
        request.setContent(new byte[8192]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNull(chain.getRequest());
        assertEquals(413, response.getStatus());
    }

    @Test
    @DisplayName("parts 数组元素数超过 maxPartsCount：返回 400 与 JSON-RPC -32602，并回显 id")
    void tooManyPartsRejectedWith32602() throws Exception {
        StringBuilder parts = new StringBuilder("[");
        for (int i = 0; i < 6; i++) {
            parts.append(i > 0 ? "," : "").append("{\"text\":\"t").append(i).append("\"}");
        }
        parts.append("]");
        MockHttpServletRequest request = postRequest(a2aBody(parts.toString()));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNull(chain.getRequest());
        assertEquals(HttpStatus.BAD_REQUEST.value(), response.getStatus());
        JsonNode payload = MAPPER.readTree(response.getContentAsByteArray());
        assertEquals(-32602, payload.get("error").get("code").asInt());
        assertEquals("tc-001", payload.get("id").asText());
        assertTrue(payload.get("error").get("message").asText().contains("Too many parts"));
    }

    @Test
    @DisplayName("单个 parts[].text 超过 maxTextLength：返回 400 与 JSON-RPC -32602")
    void textTooLongRejectedWith32602() throws Exception {
        String longText = "A".repeat(101);
        MockHttpServletRequest request = postRequest(a2aBody("[{\"text\":\"" + longText + "\"}]"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNull(chain.getRequest());
        assertEquals(HttpStatus.BAD_REQUEST.value(), response.getStatus());
        JsonNode payload = MAPPER.readTree(response.getContentAsByteArray());
        assertEquals(-32602, payload.get("error").get("code").asInt());
        assertTrue(payload.get("error").get("message").asText().contains("text_too_long"));
    }

    @Test
    @DisplayName("/v1 风格 messages[].content 超长：同样被拦截")
    void v1ContentTooLongRejected() throws Exception {
        String json = "{\"conversationId\":\"c1\",\"messages\":[{\"role\":\"user\",\"content\":\""
                + "B".repeat(101) + "\"}]}";
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/agents/query");
        request.setContentType("application/json");
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNull(chain.getRequest());
        assertEquals(HttpStatus.BAD_REQUEST.value(), response.getStatus());
    }

    @Test
    @DisplayName("非 POST 请求不做校验，原样透传")
    void nonPostRequestNotFiltered() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/a2a");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNotNull(chain.getRequest());
        assertEquals(HttpStatus.OK.value(), response.getStatus());
    }

    @Test
    @DisplayName("非 JSON 请求体不做内容校验，缓存后透传由下游处理")
    void invalidJsonPassesThroughToDownstream() throws Exception {
        byte[] body = "not-a-json".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest request = postRequest(body);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNotNull(chain.getRequest());
        assertEquals("not-a-json",
                new String(chain.getRequest().getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("multipart POST 走 custom-rest 路径：Filter 跳过，原始请求不经缓存包装")
    void multipartCustomRestRequestSkipsFilter() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/projects/p1/conversations/c2");
        request.setContentType("multipart/form-data; boundary=boundary123");
        request.setContent(("--boundary123\r\n"
                + "Content-Disposition: form-data; name=\"message\"\r\n\r\nhello\r\n"
                + "--boundary123--\r\n").getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        // 跳过 Filter 意味着不消费流、不做 CachedBodyRequest 包装，
        // 下游容器层才能基于原始流解析 servlet parts（getParts() 非空）
        assertSame(request, chain.getRequest(), "multipart 请求应跳过 Filter，不经缓存包装与流消费");
        assertEquals(HttpStatus.OK.value(), response.getStatus());
    }

    @Test
    @DisplayName("multipart POST 打到 /a2a JSON-RPC 入口：仍受 maxBodySize 校验（防伪造 Content-Type 绕过）")
    void multipartOnA2aEntryStillValidated() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/a2a");
        request.setContentType("multipart/form-data; boundary=boundary123");
        request.setContent(new byte[8192]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        // /a2a 为 JSON-RPC 入口，不存在合法 multipart；保持校验可防止
        // 恶意客户端伪造 multipart Content-Type 绕过 maxBodySize 限制
        assertNull(chain.getRequest(), "/a2a 上的 multipart 仍应被超限拒绝");
        assertEquals(413, response.getStatus());
    }

    @Test
    @DisplayName("maxBodySize ≤ 0 时不限制请求体大小，内容校验仍然生效")
    void bodySizeLimitDisabledWhenNonPositive() throws Exception {
        config.setMaxBodySize(0);
        byte[] body = a2aBody("[{\"text\":\"short\"}]");
        MockHttpServletRequest request = postRequest(body);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNotNull(chain.getRequest());
        assertEquals(HttpStatus.OK.value(), response.getStatus());
    }

    @Test
    @DisplayName("恰好等于上限的请求不被拒绝（边界值）")
    void limitBoundaryIsInclusive() throws Exception {
        String exactText = "A".repeat(100);
        MockHttpServletRequest request = postRequest(a2aBody("[{\"text\":\"" + exactText + "\"}]"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertNotNull(chain.getRequest());
        assertEquals(HttpStatus.OK.value(), response.getStatus());
    }
}
