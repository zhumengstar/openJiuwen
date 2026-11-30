/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.List;
import java.util.Map;

/** Vision and audio adapters backed by an explicitly configured multimodal client. */
public final class MultimodalToolProvider implements SwarmToolProvider {
    @Override
    public String id() {
        return "swarm.multimodal";
    }

    @Override
    public int order() {
        return 70;
    }

    @Override
    public List<Tool> createTools(SwarmToolContext context) {
        SwarmMultimodalBackend backend = context.runtimeBindings().multimodalBackend();
        if (backend == null) {
            return List.of();
        }
        ToolResourcePolicy resources = new ToolResourcePolicy(context.workspaceRoot());
        Map<String, Object> source = ToolSupport.stringProperty("Workspace file path or public URL");
        return List.of(
                tool("image_ocr", "Extract text from an image.",
                        ToolSupport.schema(Map.of("image_path_or_url", source,
                                "prompt", ToolSupport.stringProperty("Optional OCR instruction")),
                                List.of("image_path_or_url")),
                        input -> backend.imageOcr(resources.validate(ToolSupport.text(input.get("image_path_or_url"))),
                                ToolSupport.text(input.get("prompt")))),
                tool("visual_question_answering", "Answer a question about an image.",
                        ToolSupport.schema(Map.of("image_path_or_url", source,
                                "question", ToolSupport.stringProperty("Question about the image")),
                                List.of("image_path_or_url", "question")),
                        input -> backend.answerImage(resources.validate(ToolSupport.text(input.get("image_path_or_url"))),
                                ToolSupport.text(input.get("question")))),
                tool("audio_transcription", "Transcribe an audio resource.",
                        ToolSupport.schema(Map.of("audio_path_or_url", source), List.of("audio_path_or_url")),
                        input -> backend.transcribeAudio(resources.validate(ToolSupport.text(input.get("audio_path_or_url"))))),
                tool("audio_question_answering", "Answer a question about an audio resource.",
                        ToolSupport.schema(Map.of("audio_path_or_url", source,
                                "question", ToolSupport.stringProperty("Question about the audio")),
                                List.of("audio_path_or_url", "question")),
                        input -> backend.answerAudio(resources.validate(ToolSupport.text(input.get("audio_path_or_url"))),
                                ToolSupport.text(input.get("question")))),
                tool("audio_metadata", "Inspect audio duration and metadata.",
                        ToolSupport.schema(Map.of("audio_path_or_url", source), List.of("audio_path_or_url")),
                        input -> backend.audioMetadata(
                                resources.validate(ToolSupport.text(input.get("audio_path_or_url"))))));
    }

    private static Tool tool(String name, String description, Map<String, Object> schema,
            ThrowingFunction operation) {
        return ToolSupport.function("swarm.multimodal." + name, name, description, schema, input -> {
            try {
                return ToolSupport.success(operation.apply(input));
            } catch (Exception error) {
                return ToolSupport.failure("MULTIMODAL_FAILED", error.getMessage());
            }
        });
    }

    @FunctionalInterface
    private interface ThrowingFunction {
        Object apply(Map<String, Object> input) throws Exception;
    }
}
