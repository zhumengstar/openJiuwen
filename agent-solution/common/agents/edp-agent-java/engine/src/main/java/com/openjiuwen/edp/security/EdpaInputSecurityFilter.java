/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * API 输入安全 Filter（Bug 190）：在 HTTP 层对北向入口（/a2a、/v1/*）做请求体大小与内容边界校验。
 *
 * <p>为什么必须在 Filter 层做，而不能只在 {@code EdpaExtHandler} 里做：</p>
 * <ul>
 *     <li>请求体大小：Tomcat 的 max-swallow-size / max-http-form-post-size 对 application/json
 *         请求体不生效，只有在读取流之前检查 Content-Length（以及对 chunked 传输按字节计数截断），
 *         才能避免超大 body 被完整读入内存造成资源耗尽；</li>
 *     <li>parts 数量与单条文本长度：A2A 主路径上 runtime 的 A2AProtocolAdapter 会把
 *         {@code params.message.parts[]} 拍平拼接为单个 content 字符串后才交给 Handler，
 *         parts 的个数与每个 text 的边界信息在 Handler 侧已不可见，只能在拍平之前（即 HTTP 层）校验。</li>
 * </ul>
 *
 * <p>校验规则（均可通过 {@code deep-agent.input-security} 配置调整，≤0 表示对应维度不限制）：</p>
 * <ul>
 *     <li>请求体字节数 &gt; maxBodySize：返回 413（JSON-RPC -32600 Invalid Request）；</li>
 *     <li>任意名为 {@code parts} 的数组元素个数 &gt; maxPartsCount：返回 400（JSON-RPC -32602 Invalid params）；</li>
 *     <li>任意名为 {@code text} 或 {@code content} 的字符串长度 &gt; maxTextLength：返回 400（JSON-RPC -32602）。</li>
 * </ul>
 *
 * <p>对未超限的请求完全透传：请求体读入后以缓存流包装转发，下游 Controller 读到的内容与原请求逐字节一致；
 * 非 POST 请求与无法解析为 JSON 的请求体不做内容校验（后者由下游按既有逻辑返回解析错误）。
 * multipart 请求（custom-rest SPI 文件上传）整体跳过本 Filter（/a2a 入口除外，见
 * {@link #shouldNotFilter(HttpServletRequest)}），大小与数量防线由容器层与协议层承接。</p>
 *
 * @since 0.1.3
 */
public class EdpaInputSecurityFilter extends OncePerRequestFilter {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaInputSecurityFilter.class);

    /**
     * JSON 递归扫描的最大深度，防御恶意深层嵌套导致的栈耗尽。
     */
    private static final int MAX_SCAN_DEPTH = 64;

    private static final String FIELD_PARTS = "parts";

    private static final String FIELD_TEXT = "text";

    private static final String FIELD_CONTENT = "content";

    private static final int HTTP_PAYLOAD_TOO_LARGE = 413;

    private static final int JSONRPC_INVALID_REQUEST = -32600;

    private static final int JSONRPC_INVALID_PARAMS = -32602;

    private final EdpaSpringBootConfig.InputSecurityConfig config;

    private final ObjectMapper objectMapper;

    /**
     * 构造输入安全 Filter。
     *
     * @param config 输入安全配置（maxBodySize / maxPartsCount / maxTextLength）
     * @param objectMapper 用于解析请求体与构造错误响应的 ObjectMapper
     */
    public EdpaInputSecurityFilter(EdpaSpringBootConfig.InputSecurityConfig config, ObjectMapper objectMapper) {
        this.config = config;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        // multipart 请求（custom-rest SPI 文件上传）不经本 Filter：
        // JSON 边界校验不适用 multipart，且流被缓存包装消费后容器层无法再解析 getParts()。
        // 大小与数量防线由容器层 MultipartConfigElement 与协议层 A2aPartRules 承接。
        // /a2a 与 /a2a/* 为 JSON-RPC 入口，不存在合法 multipart，保持校验以防止
        // 恶意客户端伪造 multipart Content-Type 绕过 maxBodySize 限制。
        String contentType = request.getContentType();
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
            return !isA2aEntry(request);
        }
        return false;
    }

    /**
     * 判断请求是否指向 A2A JSON-RPC 入口（{@code /a2a} 或 {@code /a2a/*}，剥离 contextPath 后比较）。
     *
     * @param request 当前请求
     * @return 命中 A2A 入口返回 {@code true}
     */
    private static boolean isA2aEntry(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        return "/a2a".equals(uri) || uri.startsWith("/a2a/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        long maxBodySize = config.getMaxBodySize();

        // 第一道：声明的 Content-Length 超限，不读流直接拒绝
        long declaredLength = request.getContentLengthLong();
        if (maxBodySize > 0L && declaredLength > maxBodySize) {
            rejectBodyTooLarge(response, declaredLength, maxBodySize);
            return;
        }

        // 第二道：按字节计数读取（覆盖 chunked / Content-Length 缺失或不实的情况），超限即中断
        BoundedRead bounded = readBodyBounded(request.getInputStream(), maxBodySize);
        if (bounded.exceeded()) {
            rejectBodyTooLarge(response, -1L, maxBodySize);
            return;
        }
        byte[] body = bounded.data();

        // 第三道：在 parts 被 runtime 拍平之前校验 parts 个数与文本长度
        Optional<JsonNode> root = parseJson(body);
        if (root.isPresent()) {
            Optional<String> violation = scan(root.get(), 0);
            if (violation.isPresent()) {
                rejectInvalidParams(response, root.get().get("id"), violation.get());
                return;
            }
        }

        filterChain.doFilter(new CachedBodyRequest(request, body), response);
    }

    /**
     * 有界读取结果。
     *
     * @param data 已读取的请求体字节（超限时为空数组，无业务含义）
     * @param exceeded 是否超过大小上限
     */
    private record BoundedRead(byte[] data, boolean exceeded) {
    }

    /**
     * 有界读取请求体：最多读取 maxBodySize + 1 字节，超限即停止读取。
     *
     * @param inputStream 请求体输入流
     * @param maxBodySize 请求体最大字节数，≤0 表示不限制
     * @return 读取结果；{@code exceeded()} 为 true 表示超限
     * @throws IOException 读取失败时抛出
     */
    private static BoundedRead readBodyBounded(InputStream inputStream, long maxBodySize) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        long total = 0L;
        int read;
        while ((read = inputStream.read(chunk)) != -1) {
            total += read;
            if (maxBodySize > 0L && total > maxBodySize) {
                return new BoundedRead(new byte[0], true);
            }
            buffer.write(chunk, 0, read);
        }
        return new BoundedRead(buffer.toByteArray(), false);
    }

    /**
     * 解析请求体为 JSON 树；请求体为空或无法解析时返回 {@link Optional#empty()}
     * （非 JSON 请求体不在本 Filter 职责内，交由下游按既有逻辑返回解析错误）。
     *
     * @param body 请求体字节
     * @return JSON 根节点
     */
    private Optional<JsonNode> parseJson(byte[] body) {
        if (body.length == 0) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(objectMapper.readTree(body));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 递归扫描 JSON 树：校验 parts 数组元素个数与 text/content 字符串长度。
     *
     * @param node 当前节点
     * @param depth 当前深度
     * @return 首个违规描述；无违规时返回 {@link Optional#empty()}
     */
    private Optional<String> scan(JsonNode node, int depth) {
        if (depth > MAX_SCAN_DEPTH) {
            return Optional.empty();
        }
        if (node.isObject()) {
            return scanObject(node, depth);
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                Optional<String> violation = scan(element, depth + 1);
                if (violation.isPresent()) {
                    return violation;
                }
            }
        } else {
            // 标量节点（字符串/数值/布尔/null）：无嵌套内容，无需处理
            return Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * 扫描对象节点的各字段：parts 数组校验元素个数，text/content 字符串校验长度，其余递归下钻。
     *
     * @param node 对象节点
     * @param depth 当前深度
     * @return 首个违规描述；无违规时返回 {@link Optional#empty()}
     */
    private Optional<String> scanObject(JsonNode node, int depth) {
        int maxPartsCount = config.getMaxPartsCount();
        int maxTextLength = config.getMaxTextLength();
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String name = field.getKey();
            JsonNode value = field.getValue();
            if (maxPartsCount > 0 && FIELD_PARTS.equals(name) && value.isArray()
                    && value.size() > maxPartsCount) {
                return Optional.of("Too many parts: " + value.size() + " > " + maxPartsCount);
            }
            if (maxTextLength > 0 && (FIELD_TEXT.equals(name) || FIELD_CONTENT.equals(name))
                    && value.isTextual() && value.textValue().length() > maxTextLength) {
                return Optional.of(
                        "text_too_long: Text too long: " + value.textValue().length() + " > " + maxTextLength);
            }
            Optional<String> violation = scan(value, depth + 1);
            if (violation.isPresent()) {
                return violation;
            }
        }
        return Optional.empty();
    }

    /**
     * 返回 413 与 JSON-RPC -32600 错误体（请求体未解析，id 置 null）。
     *
     * @param response the response value
     * @param declaredLength 声明的 Content-Length，未知时传 -1
     * @param maxBodySize 请求体上限字节数
     * @throws IOException 写响应失败时抛出
     */
    private void rejectBodyTooLarge(HttpServletResponse response, long declaredLength, long maxBodySize)
            throws IOException {
        LOGGER.warn("[EDP-INPUT-SECURITY] request body too large: declaredLength={} limit={}",
                declaredLength, maxBodySize);
        writeJsonRpcError(response, HTTP_PAYLOAD_TOO_LARGE, null, JSONRPC_INVALID_REQUEST,
                "Request body too large: limit is " + maxBodySize + " bytes");
    }

    /**
     * 返回 400 与 JSON-RPC -32602 错误体（回显请求中的 id）。
     *
     * @param response the response value
     * @param id 请求中的 JSON-RPC id 节点，可为 {@code null}
     * @param violation 违规描述
     * @throws IOException 写响应失败时抛出
     */
    private void rejectInvalidParams(HttpServletResponse response, JsonNode id, String violation) throws IOException {
        LOGGER.warn("[EDP-INPUT-SECURITY] request rejected: {}", violation);
        writeJsonRpcError(response, HttpServletResponse.SC_BAD_REQUEST, id, JSONRPC_INVALID_PARAMS, violation);
    }

    private void writeJsonRpcError(HttpServletResponse response, int httpStatus, JsonNode id, int code,
            String message) throws IOException {
        ObjectNode error = objectMapper.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("jsonrpc", "2.0");
        if (id != null) {
            payload.set("id", id);
        } else {
            payload.putNull("id");
        }
        payload.set("error", error);

        response.setStatus(httpStatus);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(payload));
    }

    /**
     * 缓存请求体的包装：请求体以只读 {@link ByteBuffer} 形式持有，每次 {@link #getInputStream()}
     * 返回基于独立游标（{@code duplicate()}）的新流，下游可正常重复读取，内容与原请求一致。
     */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final ByteBuffer cachedBody;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.cachedBody = ByteBuffer.wrap(body).asReadOnlyBuffer();
        }

        @Override
        public ServletInputStream getInputStream() {
            return new BufferBackedInputStream(cachedBody.duplicate());
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public long getContentLengthLong() {
            return cachedBody.capacity();
        }

        @Override
        public int getContentLength() {
            return cachedBody.capacity();
        }
    }

    /**
     * 从 {@link ByteBuffer} 顺序读取的 ServletInputStream。
     *
     * <p>数据已全部缓存在内存中，读取永不阻塞：{@link #isReady()} 恒为 true；
     * {@link #setReadListener(ReadListener)} 按 Servlet 非阻塞读契约立即回调
     * {@code onDataAvailable()} 与 {@code onAllDataRead()}，不存在异步等待阶段。</p>
     */
    private static final class BufferBackedInputStream extends ServletInputStream {
        private final ByteBuffer buffer;

        BufferBackedInputStream(ByteBuffer buffer) {
            this.buffer = buffer;
        }

        @Override
        public int read() {
            return buffer.hasRemaining() ? buffer.get() & 0xFF : -1;
        }

        @Override
        public int read(byte[] target, int off, int len) {
            if (!buffer.hasRemaining()) {
                return -1;
            }
            int count = Math.min(len, buffer.remaining());
            buffer.get(target, off, count);
            return count;
        }

        @Override
        public int available() {
            return buffer.remaining();
        }

        @Override
        public boolean isFinished() {
            return !buffer.hasRemaining();
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
            Objects.requireNonNull(listener, "ReadListener must not be null");
            try {
                listener.onDataAvailable();
                if (isFinished()) {
                    listener.onAllDataRead();
                }
            } catch (IOException e) {
                listener.onError(e);
            }
        }
    }
}
