/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;

import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TextPart;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * EDPAgent implementation of {@link CustomRestProtocolAdapter} for custom REST endpoints.
 *
 * <p>Translates between the custom REST protocol and the A2A protocol,
 * mapping incoming requests to A2A messages and projecting A2A responses
 * back to the custom REST format.
 *
 * @since 0.1.0
 */
@Component
public final class EdpaCustomRestAdapter implements CustomRestProtocolAdapter {
    private final EdpaSpringBootConfig config;

    public EdpaCustomRestAdapter(EdpaSpringBootConfig config) {
        this.config = config;
    }

    @Override
    public A2ASendCommand toA2ARequest(Context context) {
        String conversationId = context.pathVariables().get("conversation_id");
        if (conversationId == null || conversationId.isBlank()) {
            conversationId = "custom-" + UUID.randomUUID().toString().substring(0, 8);
        }
        Object rawMessage = context.body().get("message");
        String text = rawMessage instanceof String s ? s : "";

        // 输入安全校验：文本长度限制
        if (config != null && config.getInputSecurity() != null) {
            int maxTextLength = config.getInputSecurity().getMaxTextLength();
            if (text.length() > maxTextLength) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "text_too_long: Text too long: " + text.length() + " > " + maxTextLength);
            }
        }

        List<Part<?>> parts = new ArrayList<>();
        parts.add(new TextPart(text));
        // Multipart sample mapping: uploaded files
        // become raw FileParts (host-side base64, framework keeps only the raw bytes), after the
        // text field; each remaining body field is mapped independently — structured (non-string)
        // values become their own DataPart, plain text values become their own labelled TextPart.
        // The field-name label keeps the agent query readable: the framework concatenates text
        // parts without separators, so an unlabelled text part would corrupt the query.
        for (CustomRestProtocolAdapter.UploadedFile file : context.files()) {
            parts.add(new FilePart(new FileWithBytes(file.contentType(), file.filename(),
                    Base64.getEncoder().encodeToString(file.bytes()))));
        }
        context.body().forEach((key, value) -> {
            if ("message".equals(key) || value == null) {
                return;
            }
            if (value instanceof String plainValue) {
                parts.add(new TextPart("\n" + key + ": " + plainValue));
            } else {
                parts.add(new DataPart(value));
            }
        });
        Message message = Message.builder().role(Message.Role.ROLE_USER).messageId(UUID.randomUUID().toString())
                .contextId(conversationId).parts(parts).build();
        MessageSendParams params = MessageSendParams.builder().message(message).build();
        Object acceptHeader = context.headers().get("accept");
        boolean streaming = acceptHeader != null && acceptHeader.toString().contains("text/event-stream");
        return new A2ASendCommand(params, streaming);
    }

    @Override
    public Object fromA2ATask(Task task, Context context) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task_id", task.id());
        result.put("context_id", task.contextId());
        result.put("state", task.status() != null ? task.status().state() : null);
        return result;
    }

    @Override
    public SseEvent fromA2AStreamEvent(StreamingEventKind event, Context context) {
        return new SseEvent("message", event);
    }

    @Override
    public Object fromError(CustomRestError error, Context context) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("error", error.code());
        result.put("message", error.message());
        if (error.businessCode() != null) {
            result.put("businessCode", error.businessCode());
        }
        return result;
    }

    @Override
    public SseEvent fromStreamError(CustomRestError error, Context context) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("error", error.code());
        data.put("message", error.message());
        if (error.businessCode() != null) {
            data.put("businessCode", error.businessCode());
        }
        return new SseEvent("error", data);
    }
}
