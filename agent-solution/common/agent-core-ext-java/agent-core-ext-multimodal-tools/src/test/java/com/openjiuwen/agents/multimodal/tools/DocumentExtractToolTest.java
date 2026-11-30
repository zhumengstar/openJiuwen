/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationTestImages;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Contract tests of {@code document_extract}: structured extraction prompt, image plumbing,
 * focus hint, failure contract, limits and deadline.
 *
 * @since 0.1.3
 */
class DocumentExtractToolTest {
    private final ObservationToolServices services = ObservationToolServices.createDefault();

    /**
     * Build a model whose replies cycle through the given texts, recording every request.
     *
     * @param requests sink of the received message lists
     * @param replies  reply texts handed out in call order
     * @return the scripted model
     */
    private static Model scripted(List<List<BaseMessage>> requests, String... replies) {
        AtomicInteger calls = new AtomicInteger();
        return new Model((messages, options) -> {
            requests.add(messages);
            String reply = replies[calls.getAndIncrement() % replies.length];
            return CompletableFuture.completedFuture(new AssistantMessage(reply));
        });
    }

    /**
     * Create the tool with a fixed deadline.
     *
     * @param model   scripted model
     * @param timeout extraction deadline
     * @return the tool under test
     */
    private DocumentExtractTool tool(Model model, Duration timeout) {
        return new DocumentExtractTool("document_extract", services, model, timeout);
    }

    /**
     * Write one quadrant PNG fixture.
     *
     * @param dir temp directory for the fixture
     * @return the fixture path
     * @throws Exception when the fixture cannot be written
     */
    private static Path page(Path dir) throws Exception {
        return ObservationTestImages.writeTempPng(dir, "page.png", ObservationTestImages.quadrantImage(60, 40));
    }

    /**
     * Return the first text block of the user message in one recorded request.
     *
     * @param request messages sent to the model
     * @return the leading text block, or empty when absent
     */
    private static String firstTextBlock(List<BaseMessage> request) {
        for (Object block : request.get(request.size() - 1).getContentAsList()) {
            Map<String, Object> map = ToolOutputs.asMap(block);
            if ("text".equals(map.get("type"))) {
                return String.valueOf(map.get("text"));
            }
        }
        return "";
    }

    /**
     * Decode the images a request carried, in order.
     *
     * @param request messages sent to the model
     * @return decoded images of the user message
     */
    private static List<BufferedImage> imagesOf(List<BaseMessage> request) {
        List<BufferedImage> images = new ArrayList<>();
        for (Object block : request.get(request.size() - 1).getContentAsList()) {
            Map<String, Object> map = ToolOutputs.asMap(block);
            if ("image_url".equals(map.get("type"))) {
                String url = String.valueOf(ToolOutputs.asMap(map.get("image_url")).get("url"));
                byte[] bytes = Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1));
                images.add(ObservationTestImages.read(bytes));
            }
        }
        return images;
    }

    @Test
    void extractsDescriptionAndSendsTaxonomyPromptWithImages(@TempDir Path dir) throws Exception {
        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        String description = "LAYOUT: single page.\nTABLES: total 42 at bottom right.";
        Model model = scripted(requests, description);

        ToolOutput output = ToolOutputs.output(
                tool(model, Duration.ofSeconds(10)).invoke(Map.of("images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> data = ToolOutputs.dataOf(output);
        assertThat(data.get("content")).isEqualTo(description);
        assertThat(data.get("extract")).isEqualTo(description);
        assertThat(data.get("images_used")).isEqualTo(1);
        assertThat(requests).hasSize(1);
        String system = String.valueOf(requests.get(0).get(0).getContent());
        assertThat(system).contains("LAYOUT").contains("CHARTS").contains("TABLES").contains("WATERMARKS")
                .contains("TEXT AND NUMBERS").contains("instead of guessing");
        assertThat(firstTextBlock(requests.get(0))).contains("Extract the structured content");
        List<BufferedImage> images = imagesOf(requests.get(0));
        assertThat(images).hasSize(1);
        assertThat(images.get(0).getWidth()).isEqualTo(60);
        assertThat(images.get(0).getHeight()).isEqualTo(40);
    }

    @Test
    void focusHintAppendedToInstruction(@TempDir Path dir) throws Exception {
        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        Model model = scripted(requests, "ok");

        ToolOutput output = ToolOutputs.output(tool(model, Duration.ofSeconds(10))
                .invoke(Map.of("images", List.of(page(dir).toString()), "focus", "invoice total amount"), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(firstTextBlock(requests.get(0))).contains("Additional focus: invoice total amount");
    }

    @Test
    void emptyReplyFailsWithModelStage(@TempDir Path dir) throws Exception {
        Model model = scripted(new CopyOnWriteArrayList<>(), "   ");

        ToolOutput output = ToolOutputs.output(
                tool(model, Duration.ofSeconds(10)).invoke(Map.of("images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.IMAGE_PROCESS_FAILED);
        assertThat(ToolOutputs.dataOf(output).get("stage")).isEqualTo("model");
    }

    @Test
    void rejectsNonStringImagesAndNonStringFocus(@TempDir Path dir) throws Exception {
        Model model = scripted(new CopyOnWriteArrayList<>(), "ok");
        ToolOutput mapImages = ToolOutputs.output(
                tool(model, Duration.ofSeconds(10)).invoke(Map.of("images", Map.of("source", "a.png")), Map.of()));
        ToolOutput numericFocus = ToolOutputs.output(tool(model, Duration.ofSeconds(10))
                .invoke(Map.of("images", List.of(page(dir).toString()), "focus", 42), Map.of()));

        assertThat(ToolOutputs.dataOf(mapImages).get("reason")).isEqualTo(MaterialReasons.CONTENT_INVALID);
        assertThat(ToolOutputs.dataOf(numericFocus).get("reason")).isEqualTo(MaterialReasons.CONTENT_INVALID);
    }

    @Test
    void rejectsMoreThanTwentyImages() {
        Model model = scripted(new CopyOnWriteArrayList<>(), "ok");
        List<String> sources = new ArrayList<>();
        for (int index = 0; index < 21; index++) {
            sources.add("data:image/png;base64,iVBORw0KGgo=");
        }

        ToolOutput output = ToolOutputs
                .output(tool(model, Duration.ofSeconds(10)).invoke(Map.of("images", sources), Map.of()));

        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.CONTENT_LIMIT_EXCEEDED);
    }

    @Test
    void timeoutFailsForPendingAsyncClient(@TempDir Path dir) throws Exception {
        Model model = new Model((messages, options) -> new CompletableFuture<>());

        ToolOutput output = ToolOutputs.output(
                tool(model, Duration.ofMillis(50)).invoke(Map.of("images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.IMAGE_PROCESS_FAILED);
        assertThat(ToolOutputs.dataOf(output).get("stage")).isEqualTo("model");
    }

    @Test
    void timeoutFailsForSynchronousBlockingClient(@TempDir Path dir) throws Exception {
        // 同步客户端形态：invoke 在调用线程内阻塞完成"请求"，验证截止时间对其依然生效
        // （评审 P2：直接在调用线程 invoke 时 get(timeout) 形同虚设）。
        Model model = new Model((messages, options) -> {
            try {
                Thread.sleep(3000L);
            } catch (InterruptedException ex) {
                // 截止到达后被 cancel(true) 中断：与真实同步客户端一致，请求随之中止
            }
            return CompletableFuture.completedFuture(new AssistantMessage("late"));
        });

        long startedAt = System.nanoTime();
        ToolOutput output = ToolOutputs.output(
                tool(model, Duration.ofMillis(200)).invoke(Map.of("images", List.of(page(dir).toString())), Map.of()));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertThat(output.isSuccess()).isFalse();
        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.IMAGE_PROCESS_FAILED);
        assertThat(ToolOutputs.dataOf(output).get("stage")).isEqualTo("model");
        assertThat(elapsedMillis).isLessThan(2500L);
    }

    @Test
    void synchronousModelFailureReturnsStructured(@TempDir Path dir) throws Exception {
        Model model = new Model((messages, options) -> {
            throw new IllegalStateException("client rejected the call");
        });

        ToolOutput output = ToolOutputs.output(
                tool(model, Duration.ofSeconds(10)).invoke(Map.of("images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.IMAGE_PROCESS_FAILED);
        assertThat(ToolOutputs.dataOf(output).get("stage")).isEqualTo("model");
        assertThat(String.valueOf(ToolOutputs.dataOf(output).get("message"))).contains("client rejected the call");
    }

    @Test
    void multiplePagesKeepInputOrder(@TempDir Path dir) throws Exception {
        Path first = ObservationTestImages.writeTempPng(dir, "p1.png", ObservationTestImages.quadrantImage(60, 40));
        Path second = ObservationTestImages.writeTempPng(dir, "p2.png", ObservationTestImages.quadrantImage(40, 60));
        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        Model model = scripted(requests, "two pages described");

        ToolOutput output = ToolOutputs.output(tool(model, Duration.ofSeconds(10))
                .invoke(Map.of("images", List.of(first.toString(), second.toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(ToolOutputs.dataOf(output).get("images_used")).isEqualTo(2);
        List<BufferedImage> images = imagesOf(requests.get(0));
        assertThat(images).hasSize(2);
        assertThat(images.get(0).getWidth()).isEqualTo(60);
        assertThat(images.get(0).getHeight()).isEqualTo(40);
        assertThat(images.get(1).getWidth()).isEqualTo(40);
        assertThat(images.get(1).getHeight()).isEqualTo(60);
    }

    @Test
    void missingSourceFailsStructured(@TempDir Path dir) {
        Model model = scripted(new CopyOnWriteArrayList<>(), "ok");

        ToolOutput output = ToolOutputs.output(tool(model, Duration.ofSeconds(10))
                .invoke(Map.of("images", List.of(dir.resolve("missing.png").toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(ToolOutputs.dataOf(output).get("reason")).isNotNull();
    }
}