/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;

import jakarta.servlet.http.HttpServletRequest;

import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Auto-configures one host-defined Custom REST entrypoint backed by the A2A request handler.
 *
 * @since 0.1.0
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({DispatcherServlet.class, RequestHandler.class})
@ConditionalOnProperty(prefix = "openjiuwen.service.custom-rest", name = "query-path")
public class CustomRestAutoConfiguration {
    @Bean
    CustomRestA2ABridge customRestA2ABridge(CustomRestProtocolAdapter adapter, RequestHandler requestHandler,
            TaskStore taskStore, ObjectProvider<AgentReadiness> readiness,
            @Value("${openjiuwen.service.custom-rest.query-path}") String queryPath) {
        validateQueryPath(queryPath);
        return new CustomRestA2ABridge(adapter, requestHandler, taskStore, readiness.getIfAvailable());
    }

    /**
     * Registers the DispatcherServlet-level multipart failure advice. The advice must be
     * registered globally (no {@code assignableTypes} selectors): a {@link MultipartException}
     * thrown by {@code checkMultipart} escapes before handler mapping exists, so Spring's
     * {@code HandlerTypePredicate} sees a {@code null} controller type and never applies a
     * selector-scoped advice. Scope is narrowed inside the handler method instead, by matching
     * the request path against the configured {@code query-path}.
     *
     * @param handler the Custom REST controller owning the stable error surface
     * @param queryPath the configured Custom REST entrypoint path pattern
     * @return the global multipart failure advice
     */
    @Bean
    CustomRestMultipartAdvice customRestMultipartAdvice(CustomRestHandler handler,
            @Value("${openjiuwen.service.custom-rest.query-path}") String queryPath) {
        return new CustomRestMultipartAdvice(handler, queryPath);
    }

    static void validateQueryPath(String queryPath) {
        if (!StringUtils.hasText(queryPath) || !queryPath.startsWith("/")) {
            throw new IllegalArgumentException(
                    "openjiuwen.service.custom-rest.query-path must be a non-blank absolute path pattern");
        }
    }

    @Controller
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass({DispatcherServlet.class, RequestHandler.class})
    @ConditionalOnProperty(prefix = "openjiuwen.service.custom-rest", name = "query-path")
    static final class CustomRestHandler {
        private static final TypeReference<Map<String, Object>> BODY_TYPE = new TypeReference<>() {
        };

        private final CustomRestA2ABridge bridge;
        private final CustomRestSseTransport sseTransport;
        private final ObjectMapper objectMapper;
        private final StandardServletMultipartResolver multipartResolver = new StandardServletMultipartResolver();

        CustomRestHandler(CustomRestA2ABridge bridge, ObjectMapper objectMapper) {
            this.bridge = bridge;
            this.sseTransport = new CustomRestSseTransport(bridge, objectMapper);
            this.objectMapper = objectMapper;
        }

        /**
         * Maps DispatcherServlet-level multipart failures (thrown while resolving
         * the request, before the handler method runs) to the stable 400 error
         * surface, so a broken multipart body cannot surface as a framework 500.
         *
         * <p>Registered through {@link CustomRestMultipartAdvice} because the
         * exception escapes before any handler mapping exists — a controller-local
         * {@code @ExceptionHandler} is never consulted in that phase.</p>
         *
         * @param exception the multipart resolution failure
         * @return the stable 400 invalid_multipart response
         */
        ResponseEntity<Map<String, Object>> handleMultipartFailure(MultipartException exception) {
            Object errorResponse = bridge.projectError(
                    new CustomRestFailure(400, "invalid_multipart", "Failed to resolve the multipart request"),
                    new CustomRestProtocolAdapter.Context(Map.of(), Map.of(), Map.of(), Map.of(), List.of()));
            if (!(errorResponse instanceof Map<?, ?> responseMap)) {
                errorResponse = Map.of("error", "invalid_multipart");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) errorResponse;
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(body);
        }

        @PostMapping(path = "${openjiuwen.service.custom-rest.query-path}")
        @ResponseBody
        ResponseEntity<?> handle(HttpServletRequest request, @PathVariable Map<String, String> pathVariables)
                throws IOException {
            Map<String, List<String>> headers = headers(request);
            Map<String, List<String>> query = query(request);
            boolean multipart = isMultipart(request);
            CustomRestProtocolAdapter.Context context = new CustomRestProtocolAdapter.Context(headers,
                    pathVariables, query, Map.of(), List.of());
            MultipartHttpServletRequest multipartRequest = null;
            try {
                List<CustomRestProtocolAdapter.UploadedFile> files = List.of();
                Map<String, Object> formFields = Map.of();
                if (multipart) {
                    multipartRequest = resolveMultipart(request);
                    files = extractFiles(multipartRequest);
                    formFields = extractFormFields(multipartRequest);
                }
                Map<String, Object> body = multipart ? formFields
                        : parseBody(request.getContentType(), request.getInputStream().readAllBytes());
                context = new CustomRestProtocolAdapter.Context(headers, pathVariables, query, body, files);
                boolean acceptsSse = acceptsSse(headers.get(HttpHeaders.ACCEPT.toLowerCase(Locale.ROOT)));
                CustomRestA2ABridge.Prepared prepared = bridge.prepare(context, acceptsSse);
                if (prepared.stream()) {
                    SseEmitter emitter = sseTransport.connect(bridge.executeStream(prepared), prepared);
                    return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                            .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform")
                            .header(HttpHeaders.CONNECTION, "keep-alive").header("X-Accel-Buffering", "no")
                            .body(emitter);
                }
                Object response = bridge.executeBlocking(prepared);
                if (!CustomRestA2ABridge.isSerializable(objectMapper, response)) {
                    throw new CustomRestFailure(500, "adapter_execution_failed",
                            "The custom response could not be serialized");
                }
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response);
            } catch (CustomRestFailure failure) {
                Object errorResponse = bridge.projectError(failure, context);
                if (!CustomRestA2ABridge.isSerializable(objectMapper, errorResponse)) {
                    errorResponse = CustomRestA2ABridge.fallbackError(failure);
                }
                return ResponseEntity.status(failure.getHttpStatus()).contentType(MediaType.APPLICATION_JSON)
                        .body(errorResponse);
            } finally {
                // The resolver is handler-owned (not DispatcherServlet-managed), so the
                // container temporary files of a resolved multipart request must be
                // cleaned up here on every exit path (success, failure, or SSE dispatch).
                // cleanupMultipart never throws: Spring logs cleanup failures internally.
                if (multipartRequest != null) {
                    multipartResolver.cleanupMultipart(multipartRequest);
                }
            }
        }

        /**
         * Resolves the servlet request into a multipart request. Resolution failures
         * (container-level parsing errors) map to the stable 400 error surface so the
         * handler's unified exception boundary applies to multipart requests as well.
         *
         * @param request the raw servlet request
         * @return the resolved multipart request
         */
        private MultipartHttpServletRequest resolveMultipart(HttpServletRequest request) {
            try {
                return multipartResolver.resolveMultipart(request);
            } catch (MultipartException exception) {
                throw new CustomRestFailure(400, "invalid_multipart", "Failed to resolve the multipart request");
            }
        }

        /**
         * Extracts multipart file parts into the normalized {@code UploadedFile} list
         * (design FEAT-036 §4.6). Iterates servlet parts directly so multiple files
         * sharing one field name are all kept, in part order. Resolution failures map
         * to the stable 400 error surface.
         *
         * @param multipartRequest the resolved multipart request
         * @return the uploaded file descriptors in multipart part order
         */
        private static List<CustomRestProtocolAdapter.UploadedFile> extractFiles(
                MultipartHttpServletRequest multipartRequest) {
            List<CustomRestProtocolAdapter.UploadedFile> files = new ArrayList<>();
            try {
                for (jakarta.servlet.http.Part part : multipartRequest.getParts()) {
                    if (part.getSubmittedFileName() == null) {
                        continue;
                    }
                    files.add(new CustomRestProtocolAdapter.UploadedFile(part.getName(), part.getSubmittedFileName(),
                            part.getContentType(), part.getInputStream().readAllBytes()));
                }
            } catch (IOException | jakarta.servlet.ServletException exception) {
                throw new CustomRestFailure(400, "invalid_multipart", "Failed to read multipart file content");
            }
            return files;
        }

        /**
         * Extracts non-file multipart form fields into the request body map so host adapters
         * consume text fields through the same {@code Context.body} channel as JSON requests.
         * Field values are read directly from the part content: containers are not guaranteed
         * to surface multipart form items through {@code getParameterMap()} (see
         * {@code StandardMultipartHttpServletRequest#getParameterMap()} notes).
         *
         * <p>Each field value is probed for JSON parsability: parsable values are stored as
         * the parsed JSON structure (map/list/scalar), so downstream part mapping can emit a
         * structured {@code Part(data)}; unparsable values stay plain strings for
         * {@code Part(text)}.</p>
         *
         * @param multipartRequest the resolved multipart request
         * @return the non-file form fields keyed by field name
         * @throws CustomRestFailure when a form field part cannot be read
         */
        private Map<String, Object> extractFormFields(MultipartHttpServletRequest multipartRequest) {
            Map<String, Object> body = new LinkedHashMap<>();
            try {
                for (jakarta.servlet.http.Part part : multipartRequest.getParts()) {
                    if (part.getSubmittedFileName() != null) {
                        continue;
                    }
                    String value = new String(part.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    body.put(part.getName(), parseJsonOrPlainText(value));
                }
            } catch (IOException | jakarta.servlet.ServletException exception) {
                throw new CustomRestFailure(400, "invalid_multipart", "Failed to read multipart form fields");
            }
            return body;
        }

        /**
         * Parses a form field value as JSON when possible, keeping plain text verbatim otherwise.
         *
         * @param value the raw form field value
         * @return the parsed JSON structure, or the original string when not JSON-parsable
         */
        private Object parseJsonOrPlainText(String value) {
            if (value.isEmpty() || !looksLikeJson(value)) {
                return value;
            }
            try {
                return objectMapper.readValue(value, Object.class);
            } catch (JsonProcessingException exception) {
                return value;
            }
        }

        /**
         * Checks whether the value starts with a JSON structural character, guarding the
         * JSON parser from being invoked on obviously plain text.
         *
         * @param value the raw form field value
         * @return true when the value may be JSON
         */
        private static boolean looksLikeJson(String value) {
            char first = value.charAt(0);
            return first == '{' || first == '[' || first == '"' || first == 't' || first == 'f' || first == 'n'
                    || Character.isDigit(first) || first == '-';
        }

        private boolean isMultipart(HttpServletRequest request) {
            return multipartResolver.isMultipart(request);
        }

        private Map<String, Object> parseBody(String contentType, byte[] body) {
            if (body.length == 0) {
                return Map.of();
            }
            if (!StringUtils.hasText(contentType) || !isJsonMediaType(contentType)) {
                throw new CustomRestFailure(415, "unsupported_media_type",
                        "A non-empty request body requires a JSON content type");
            }
            try {
                JsonNode root = objectMapper.readTree(new String(body, StandardCharsets.UTF_8));
                if (root == null || !root.isObject()) {
                    throw new CustomRestFailure(400, "invalid_custom_request", "The JSON root must be an object");
                }
                return objectMapper.convertValue(root, BODY_TYPE);
            } catch (JsonProcessingException | IllegalArgumentException exception) {
                throw new CustomRestFailure(400, "invalid_json", "The request body is not valid JSON");
            }
        }

        private static boolean isJsonMediaType(String value) {
            try {
                MediaType mediaType = MediaType.parseMediaType(value);
                return MediaType.APPLICATION_JSON.isCompatibleWith(mediaType)
                        || mediaType.getSubtype().toLowerCase(Locale.ROOT).endsWith("+json");
            } catch (IllegalArgumentException exception) {
                return false;
            }
        }

        private static boolean acceptsSse(List<String> acceptValues) {
            if (acceptValues == null || acceptValues.stream().noneMatch(StringUtils::hasText)) {
                return true;
            }
            try {
                Comparator<MediaType> precedence = Comparator.comparingInt(
                        (MediaType mediaType) -> mediaType.isWildcardType() ? 0 : mediaType.isWildcardSubtype() ? 1 : 2)
                        .thenComparingDouble(MediaType::getQualityValue);
                return MediaType.parseMediaTypes(acceptValues).stream()
                        .filter(mediaType -> mediaType.isCompatibleWith(MediaType.TEXT_EVENT_STREAM)).max(precedence)
                        .map(mediaType -> mediaType.getQualityValue() > 0).orElse(false);
            } catch (IllegalArgumentException exception) {
                return false;
            }
        }

        private static Map<String, List<String>> headers(HttpServletRequest request) {
            Map<String, List<String>> result = new LinkedHashMap<>();
            Collections.list(request.getHeaderNames()).forEach(name -> {
                List<String> values = Collections.list(request.getHeaders(name));
                result.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).addAll(values);
            });
            return result;
        }

        private static Map<String, List<String>> query(HttpServletRequest request) {
            Map<String, List<String>> result = new LinkedHashMap<>();
            request.getParameterMap().forEach((key, values) -> result.put(key,
                    values == null ? List.of() : List.of(values)));
            return result;
        }
    }

    /**
     * Global advice mapping DispatcherServlet-level {@link MultipartException}
     * (thrown by {@code checkMultipart} before any handler mapping exists) to the
     * stable 400 error surface, so a broken multipart body cannot surface as a
     * framework 500.
     *
     * <p>Registered globally — selector-scoped advices never apply in the
     * pre-mapping phase because Spring passes a {@code null} handler type to the
     * applicability predicate. The handler method re-checks the request path
     * against the configured {@code query-path} so only requests meant for the
     * Custom REST entrypoint are mapped; failures of other controllers are
     * rethrown for the host's own exception handling.</p>
     *
     * @since 0.1.0
     */
    @RestControllerAdvice
    static final class CustomRestMultipartAdvice {
        private final CustomRestHandler handler;

        private final String queryPath;

        private final AntPathMatcher pathMatcher = new AntPathMatcher();

        /**
         * Creates the advice bound to the Custom REST entrypoint path pattern.
         *
         * @param handler the controller owning the stable error surface
         * @param queryPath the configured Custom REST entrypoint path pattern
         */
        CustomRestMultipartAdvice(CustomRestHandler handler,
                @Value("${openjiuwen.service.custom-rest.query-path}") String queryPath) {
            this.handler = handler;
            this.queryPath = queryPath;
        }

        /**
         * Maps multipart resolution failures on the Custom REST entrypoint to the
         * stable 400 invalid_multipart error surface projected through the host
         * adapter. Failures on any other path are rethrown so host advices keep
         * control over their own controllers.
         *
         * @param exception the multipart resolution failure
         * @param request the failing request, used to match the entrypoint path
         * @return the stable 400 invalid_multipart response
         * @throws MultipartException rethrown when the request targets another path
         */
        @ExceptionHandler(MultipartException.class)
        ResponseEntity<Map<String, Object>> handleMultipartFailure(MultipartException exception,
                HttpServletRequest request) {
            String path = request.getRequestURI();
            String contextPath = request.getContextPath();
            if (StringUtils.hasLength(contextPath) && path.startsWith(contextPath)) {
                path = path.substring(contextPath.length());
            }
            if (!pathMatcher.match(queryPath, path)) {
                throw exception;
            }
            return handler.handleMultipartFailure(exception);
        }
    }
}
