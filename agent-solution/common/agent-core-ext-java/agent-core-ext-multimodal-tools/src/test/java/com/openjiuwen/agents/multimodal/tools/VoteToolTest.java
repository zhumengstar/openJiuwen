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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Contract tests of {@code vote_answer}: majority vote, answer extraction, failure contract,
 * limits, deadline and derived asset resolution.
 *
 * @since 0.1.3
 */
class VoteToolTest {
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
     * Create the tool with a fixed sample count and deadline.
     *
     * @param model   scripted model
     * @param samples sample count
     * @param timeout vote deadline
     * @return the tool under test
     */
    private VoteTool tool(Model model, int samples, Duration timeout) {
        return new VoteTool("vote_answer", services, model, samples, timeout);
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

    @Test
    void returnsMajorityAnswerWithoutReasoning(@TempDir Path dir) throws Exception {
        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        Model model = scripted(requests, "Step 1: the table says 42. <answer>42</answer>", "<answer> 42 </answer>",
                "<answer>41</answer>");
        ToolOutput output = ToolOutputs.output(tool(model, 3, Duration.ofSeconds(10))
                .invoke(Map.of("question", "How many?", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> data = ToolOutputs.dataOf(output);
        assertThat(data.get("content")).isEqualTo("42");
        assertThat(data.get("vote_winner_count")).isEqualTo(2);
        assertThat(data.get("vote_count")).isEqualTo(3);
        assertThat(ToolOutputs.asStringList(data.get("vote_samples"))).noneMatch(s -> s.contains("Step"));
        assertThat(requests).hasSize(3);
    }

    @Test
    void votesCaseInsensitivelyAcrossSamples(@TempDir Path dir) throws Exception {
        Model model = scripted(new CopyOnWriteArrayList<>(), "<answer>Yes</answer>", "<answer>no</answer>",
                "<answer>YES</answer>");
        ToolOutput output = ToolOutputs.output(tool(model, 3, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(ToolOutputs.dataOf(output).get("vote_winner_count")).isEqualTo(2);
        assertThat(ToolOutputs.asMap(ToolOutputs.dataOf(output).get("vote_counts"))).hasSize(2);
        assertThat(String.valueOf(ToolOutputs.dataOf(output).get("content"))).isEqualToIgnoringCase("yes");
    }

    @Test
    void majorityBreaksTiesByFirstSeenAndSkipsEmpty() {
        VoteTool.VoteResult result = VoteTool.majority(List.of("", "Yes", "no", "YES", "No", ""));

        assertThat(result.answer()).isEqualTo("Yes");
        assertThat(result.winnerCount()).isEqualTo(2);
        assertThat(result.counts()).containsExactly(Map.entry("yes", 2), Map.entry("no", 2));
        assertThat(VoteTool.majority(List.of("", "")).answer()).isEmpty();
    }

    @Test
    void keepsLeadingSignAndComparisonInAnswer(@TempDir Path dir) throws Exception {
        Model model = scripted(new CopyOnWriteArrayList<>(), "<answer>- 3</answer>", "<answer>**- 3**</answer>",
                "<answer>• > 50%</answer>");
        ToolOutput output = ToolOutputs.output(tool(model, 3, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(ToolOutputs.dataOf(output).get("content")).isEqualTo("- 3");
        assertThat(ToolOutputs.asStringList(ToolOutputs.dataOf(output).get("vote_samples")))
                .containsExactlyInAnyOrder("- 3", "- 3", "> 50%");
    }

    @Test
    void reportsValidVoteCountSeparately(@TempDir Path dir) throws Exception {
        Model model = scripted(new CopyOnWriteArrayList<>(), "<answer>7</answer>", "no marker", "no marker");
        ToolOutput output = ToolOutputs.output(tool(model, 3, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(ToolOutputs.dataOf(output).get("vote_count")).isEqualTo(3);
        assertThat(ToolOutputs.dataOf(output).get("vote_valid_count")).isEqualTo(1L);
    }

    @Test
    void rejectsNonStringImages() {
        Model model = scripted(new CopyOnWriteArrayList<>(), "<answer>x</answer>");
        ToolOutput mapImages = ToolOutputs.output(tool(model, 1, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", Map.of("source", "a.png")), Map.of()));
        ToolOutput mapItems = ToolOutputs.output(tool(model, 1, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of(Map.of("source", "a.png"))), Map.of()));

        assertThat(ToolOutputs.dataOf(mapImages).get("reason")).isEqualTo(MaterialReasons.CONTENT_INVALID);
        assertThat(ToolOutputs.dataOf(mapItems).get("reason")).isEqualTo(MaterialReasons.CONTENT_INVALID);
    }

    @Test
    void contextInjectedWithTrustImageWording(@TempDir Path dir) throws Exception {
        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        Model model = scripted(requests, "<answer>42</answer>");

        ToolOutput output = ToolOutputs
                .output(tool(model, 1, Duration.ofSeconds(10)).invoke(Map.of("question", "How many?", "images",
                        List.of(page(dir).toString()), "context", "TABLES: total = 42 at bottom right"), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(ToolOutputs.dataOf(output).get("content")).isEqualTo("42");
        assertThat(requests).hasSize(1);
        String text = firstTextBlock(requests.get(0));
        assertThat(text).contains("TABLES: total = 42 at bottom right");
        assertThat(text).contains("may contain errors");
        assertThat(text).contains("trust the images");
        assertThat(text).contains("Question: How many?");
    }

    @Test
    void withoutContextQuestionTextUnchanged(@TempDir Path dir) throws Exception {
        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        Model model = scripted(requests, "<answer>7</answer>");

        ToolOutput output = ToolOutputs.output(tool(model, 1, Duration.ofSeconds(10))
                .invoke(Map.of("question", "How many?", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(firstTextBlock(requests.get(0))).isEqualTo("How many?");
    }

    @Test
    void rejectsNonStringContext(@TempDir Path dir) throws Exception {
        Model model = scripted(new CopyOnWriteArrayList<>(), "<answer>x</answer>");

        ToolOutput output = ToolOutputs.output(tool(model, 1, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString()), "context", 42), Map.of()));

        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.CONTENT_INVALID);
    }

    @Test
    void failsWhenEverySampleFails(@TempDir Path dir) throws Exception {
        Model model = new Model(
                (messages, options) -> CompletableFuture.failedFuture(new IllegalStateException("401 unauthorized")));
        ToolOutput output = ToolOutputs.output(tool(model, 3, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.IMAGE_PROCESS_FAILED);
        assertThat(ToolOutputs.dataOf(output).get("stage")).isEqualTo("model");
    }

    @Test
    void samplesWithoutAnswerMarkerDoNotVote(@TempDir Path dir) throws Exception {
        Model model = scripted(new CopyOnWriteArrayList<>(), "I think it is 42.", "Probably 42");
        ToolOutput output = ToolOutputs.output(tool(model, 2, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
    }

    @Test
    void extractsLastAnswerBlockOnly() {
        assertThat(VoteTool.extractFinalAnswer("<answer>1</answer> wait <ANSWER>2</ANSWER>")).isEqualTo("2");
        assertThat(VoteTool.extractFinalAnswer("no marker")).isEmpty();
        assertThat(VoteTool.extractFinalAnswer(null)).isEmpty();
    }

    @Test
    void sendsDerivedAssetInsteadOfOriginal(@TempDir Path dir) throws Exception {
        ToolOutput crop = ToolOutputs.output(new ImageCropTool(services).invoke(Map.of("source", page(dir).toString(),
                "region", Map.of("x", 0, "y", 0, "width", 20, "height", 10), "min_side", 0), Map.of()));
        assertThat(crop.isSuccess()).isTrue();
        String assetId = String.valueOf(ToolOutputs.asMap(ToolOutputs.dataOf(crop).get("asset")).get("assetId"));

        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        ToolOutput output = ToolOutputs.output(tool(scripted(requests, "<answer>x</answer>"), 1, Duration.ofSeconds(10))
                .invoke(Map.of("question", "q", "images", List.of("asset:" + assetId)), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        BufferedImage sent = imagesOf(requests.get(0)).get(0);
        assertThat(sent.getWidth()).isEqualTo(20);
        assertThat(sent.getHeight()).isEqualTo(10);
    }

    @Test
    void rejectsTooManyImages() {
        List<String> images = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            images.add("page-" + i + ".png");
        }
        ToolOutput output = ToolOutputs
                .output(tool(scripted(new CopyOnWriteArrayList<>(), "<answer>x</answer>"), 1, Duration.ofSeconds(10))
                        .invoke(Map.of("question", "q", "images", images), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(ToolOutputs.dataOf(output).get("reason")).isEqualTo(MaterialReasons.CONTENT_LIMIT_EXCEEDED);
    }

    @Test
    void capsSampleCount(@TempDir Path dir) throws Exception {
        List<List<BaseMessage>> requests = new CopyOnWriteArrayList<>();
        ToolOutput output = ToolOutputs
                .output(tool(scripted(requests, "<answer>x</answer>"), 1000, Duration.ofSeconds(10))
                        .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(ToolOutputs.dataOf(output).get("vote_count")).isEqualTo(9);
        assertThat(requests).hasSize(9);
    }

    @Test
    void hangingSamplesHitTheDeadline(@TempDir Path dir) throws Exception {
        Model model = new Model((messages, options) -> new CompletableFuture<>());
        long start = System.nanoTime();
        ToolOutput output = ToolOutputs.output(tool(model, 3, Duration.ofMillis(300))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void hangingSamplesReleaseWorkersAfterDeadline(@TempDir Path dir) throws Exception {
        Model model = new Model((messages, options) -> new CompletableFuture<>());
        ToolOutput output = ToolOutputs.output(tool(model, 3, Duration.ofMillis(300))
                .invoke(Map.of("question", "q", "images", List.of(page(dir).toString())), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        long waitUntil = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (hasVoteWorker() && System.nanoTime() < waitUntil) {
            Thread.onSpinWait();
        }
        assertThat(hasVoteWorker()).isFalse();
    }

    /**
     * Check whether any sampling worker thread is still alive.
     *
     * @return true when a vote-answer worker thread is alive
     */
    private static boolean hasVoteWorker() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(thread -> thread.isAlive() && thread.getName().startsWith("vote-answer-"));
    }
}
