/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.prompt;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for the {@link UserPromptBuilder} multimodal helpers: request image
 * extraction, message-metadata carrying, and transient image-part injection.
 */
class UserPromptBuilderTest {

    private static final String ONE_PX_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("extractMultimodalImageFiles: merges media_items and files.uploaded_images, dedupes by path")
    void extractsFromBothSourcesAndDedupes() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("media_items", List.of(Map.of(
                "type", "image", "filename", "a.png", "path", "/sess/uploads/a.png",
                "mime_type", "image/png", "size_bytes", 10)));
        params.put("files", Map.of("uploaded_images", List.of(
                Map.of("filename", "a.png", "path", "/sess/uploads/a.png", "mime_type", "image/png"),
                Map.of("filename", "b.jpg", "path", "/sess/uploads/b.jpg", "mime_type", "image/jpeg"))));

        List<Map<String, Object>> files = UserPromptBuilder.extractMultimodalImageFiles(params);

        assertThat(files).hasSize(2);
        assertThat(files).extracting(image -> image.get("path"))
                .containsExactly("/sess/uploads/a.png", "/sess/uploads/b.jpg");
        assertThat(files.get(0)).containsEntry("type", "image").containsEntry("mime_type", "image/png");
    }

    @Test
    @DisplayName("extractMultimodalImageFiles: rejects items without a path or with non-vision mime")
    void rejectsInvalidImageItems() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("media_items", List.of(
                Map.of("type", "image", "mime_type", "image/png"),
                Map.of("type", "image", "path", "/x/a.tiff", "mime_type", "image/tiff"),
                Map.of("type", "document", "path", "/x/a.pdf", "mime_type", "application/pdf"),
                "not-a-map"));

        assertThat(UserPromptBuilder.extractMultimodalImageFiles(params)).isEmpty();
    }

    @Test
    @DisplayName("attachImageFilesToLastUserMessage: enriches the latest user message metadata")
    void attachesImageFilesToLatestUserMessage() {
        List<Map<String, Object>> imageFiles = List.of(Map.of(
                "type", "image", "filename", "a.png", "path", "/sess/uploads/a.png",
                "mime_type", "image/png"));
        Map<String, Object> userTurn = new LinkedHashMap<>();
        userTurn.put("role", "user");
        userTurn.put("content", "看图");
        List<Map<String, Object>> messages =
                new ArrayList<>(List.of(Map.of("role", "assistant", "content", "hi"), userTurn));

        boolean attached = UserPromptBuilder.attachImageFilesToLastUserMessage(messages, imageFiles);

        assertThat(attached).isTrue();
        Map<String, Object> enriched = messages.get(1);
        assertThat(enriched).containsEntry("content", "看图");
        assertThat(enriched.get("metadata")).isInstanceOf(Map.class);
        assertThat(UserPromptBuilder.imageFilesFromMetadata(enriched.get("metadata")))
                .isEqualTo(imageFiles);
    }

    @Test
    @DisplayName("attachImageFilesToLastUserMessage: returns false without user messages or files")
    void attachReturnsFalseWithoutCandidate() {
        List<Map<String, Object>> messages = new ArrayList<>(
                List.of(Map.of("role", "assistant", "content", "hi")));

        assertThat(UserPromptBuilder.attachImageFilesToLastUserMessage(messages,
                List.of(Map.of("type", "image", "path", "/x/a.png", "mime_type", "image/png")))).isFalse();
        assertThat(UserPromptBuilder.attachImageFilesToLastUserMessage(messages, List.of())).isFalse();
    }

    @Test
    @DisplayName("imageFilesFromMetadata: normalizes records and dedupes by path")
    void imageFilesFromMetadataNormalizesAndDedupes() {
        Map<String, Object> metadata = Map.of(
                UserPromptBuilder.MULTIMODAL_IMAGE_FILES_METADATA_KEY,
                List.of(
                        Map.of("type", "image", "path", "/sess/uploads/a.png", "mime_type", "image/png"),
                        Map.of("path", "/sess/uploads/a.png", "mime_type", "image/png"),
                        Map.of("path", "/sess/uploads/a.tiff", "mime_type", "image/tiff")));

        List<Map<String, Object>> files = UserPromptBuilder.imageFilesFromMetadata(metadata);

        assertThat(files).hasSize(1);
        assertThat(files.get(0)).containsEntry("path", "/sess/uploads/a.png").containsEntry("type", "image");
        assertThat(UserPromptBuilder.imageFilesFromMetadata("not-a-map")).isEmpty();
        assertThat(UserPromptBuilder.imageFilesFromMetadata(Map.of("unrelated", "key"))).isEmpty();
    }

    @Test
    @DisplayName("prepareMultimodalImageMessages: injects parts as a transient copy of the user message")
    void preparesBaseMessageCopyWithImageParts() throws Exception {
        Path stored = tempDir.resolve("photo.png");
        Files.write(stored, Base64.getDecoder().decode(ONE_PX_PNG_BASE64));
        UserMessage persisted = new UserMessage("这张图是什么？");
        List<Object> messages = new ArrayList<>(List.of(persisted));
        List<Map<String, Object>> imageFiles = List.of(Map.of(
                "type", "image", "filename", "photo.png", "path", stored.toString(),
                "mime_type", "image/png"));

        Object[] result = UserPromptBuilder.prepareMultimodalImageMessages(messages, imageFiles);

        assertThat(result[1]).isEqualTo(1);
        BaseMessage updated = (BaseMessage) ((List<?>) result[0]).get(0);
        assertThat(updated).isNotSameAs(persisted);
        assertThat(updated.getRole()).isEqualTo("user");
        assertThat(persisted.getContent()).isEqualTo("这张图是什么？");

        assertThat(updated.getContent()).isInstanceOf(List.class);
        List<?> parts = (List<?>) updated.getContent();
        assertThat(parts).hasSize(2);
        assertThat(parts.get(0)).isInstanceOf(Map.class);
        assertThat(String.valueOf(((Map<?, ?>) parts.get(0)).get("text"))).contains("这张图是什么？");
        Map<?, ?> imagePart = (Map<?, ?>) parts.get(1);
        assertThat(imagePart.get("type")).isEqualTo("image_url");
        assertThat(String.valueOf(((Map<?, ?>) imagePart.get("image_url")).get("url")))
                .startsWith("data:image/jpeg;base64,");
    }

    @Test
    @DisplayName("prepareMultimodalImageMessages: no files or no user message leaves messages unchanged")
    void prepareIsNoOpWithoutImagesOrUserMessage() {
        List<Object> messages = new ArrayList<>(List.of(new UserMessage("plain")));

        Object[] withoutFiles = UserPromptBuilder.prepareMultimodalImageMessages(messages, List.of());
        assertThat(withoutFiles[0]).isSameAs(messages);
        assertThat(withoutFiles[1]).isEqualTo(0);

        List<Object> assistantOnly = new ArrayList<>(List.of(
                new com.openjiuwen.core.foundation.llm.schema.AssistantMessage("hi")));
        Object[] withoutUser = UserPromptBuilder.prepareMultimodalImageMessages(assistantOnly,
                List.of(Map.of("type", "image", "path", "/x/a.png", "mime_type", "image/png")));
        assertThat(withoutUser[0]).isSameAs(assistantOnly);
        assertThat(withoutUser[1]).isEqualTo(0);
    }
}
