/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.hooks;

import com.openjiuwen.swarm.common.hooks.HookExecutor;
import com.openjiuwen.swarm.common.hooks.HookResult;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.swarm.common.Json;

/**
 * Compatibility tests for {@link HookExecutor}, mirroring Python's
 * {@code HookExecutor} + {@code parse_command_output} behaviour in
 * {@code jiuwenswarm/server/hooks/executor.py}.
 */
class HookExecutorTest {

    @Nested
    @DisplayName("parseCommandOutput")
    class ParseCommandOutput {

        @Test
        void emptyStdoutIsSuccess() {
            assertThat(HookExecutor.parseCommandOutput("").isBlocking()).isFalse();
            assertThat(HookExecutor.parseCommandOutput(null).isBlocking()).isFalse();
            assertThat(HookExecutor.parseCommandOutput("   \n").isBlocking()).isFalse();
        }

        @Test
        void plainTextIsIgnoredLikePython() {
            HookResult r = HookExecutor.parseCommandOutput("just a note");
            assertThat(r.getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(r.getAdditionalContext()).isEmpty();
        }

        @Test
        void decisionBlockMapsToBlocking() {
            String json = "{\"decision\":\"block\",\"reason\":\"denied by hook\"}";
            HookResult r = HookExecutor.parseCommandOutput(json);
            assertThat(r.isBlocking()).isTrue();
            assertThat(r.getReason()).isEqualTo("denied by hook");
            assertThat(r.getDecision()).isEqualTo(HookResult.DECISION_BLOCK);
            assertThat(r.isShowToModel()).isTrue();
        }

        @Test
        void decisionAllowWithModifiedInput() {
            String json = "{\"decision\":\"allow\",\"modifiedInput\":{\"x\":1},"
                    + "\"additionalContext\":\"hello\"}";
            HookResult r = HookExecutor.parseCommandOutput(json);
            assertThat(r.getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(r.getModifiedInput()).containsEntry("x", 1);
            assertThat(r.getAdditionalContext()).isEqualTo("hello");
        }

        @Test
        void reasonWithoutDecisionFallsBackToContext() {
            String json = "{\"reason\":\"advisory\"}";
            HookResult r = HookExecutor.parseCommandOutput(json);
            assertThat(r.getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(r.getAdditionalContext()).isEqualTo("advisory");
        }

        @Test
        void toolNameOverrideKeyIsPreserved() {
            String json = "{\"decision\":\"allow\",\"modifiedInput\":"
                    + "{\"_tool_name\":\"newTool\",\"x\":1}}";
            HookResult r = HookExecutor.parseCommandOutput(json);
            assertThat(r.getOverriddenToolName()).isEqualTo("newTool");
        }
    }

    @Nested
    @DisplayName("extractJsonFromResponse")
    class ExtractJson {

        @Test
        void emptyOrNullReturnsEmpty() {
            assertThat(HookExecutor.extractJsonFromResponse(null)).isEmpty();
            assertThat(HookExecutor.extractJsonFromResponse("")).isEmpty();
            assertThat(HookExecutor.extractJsonFromResponse("   \n")).isEmpty();
        }

        @Test
        void wholeStringParse() {
            Map<String, Object> r = HookExecutor.extractJsonFromResponse(
                    "{\"decision\":\"allow\"}");
            assertThat(r).containsEntry("decision", "allow");
        }

        @Test
        void fencedCodeBlockParse() {
            String text = "Here you go:\n```json\n{\"decision\":\"block\","
                    + "\"reason\":\"x\"}\n```\nDone.";
            Map<String, Object> r = HookExecutor.extractJsonFromResponse(text);
            assertThat(r).containsEntry("decision", "block");
        }

        @Test
        void braceSliceReturnsEmptyWhenSliceUnparseable() {
            // Mirrors Python: when the slice from first '{' to last '}' is
            // not valid JSON, the function returns an empty map.
            String text = "noise {not json} more noise {\"decision\":\"approve\"}";
            Map<String, Object> r = HookExecutor.extractJsonFromResponse(text);
            assertThat(r).isEmpty();
        }

        @Test
        void braceSliceParseWhenSliceIsValidJson() {
            String text = "preamble {\"decision\":\"approve\"} trailing";
            Map<String, Object> r = HookExecutor.extractJsonFromResponse(text);
            assertThat(r).containsEntry("decision", "approve");
        }

        @Test
        void noJsonReturnsEmpty() {
            assertThat(HookExecutor.extractJsonFromResponse("hello world")).isEmpty();
        }
    }

    @Nested
    @DisplayName("runCommandHook (subprocess)")
    class RunCommandHook {

        @Test
        void exitZeroParsesJsonDecisionAllow() throws Exception {
            HookExecutor exec = new HookExecutor();
            String json = "{\"decision\":\"allow\",\"modifiedInput\":{\"a\":\"b\"}}";
            Map<String, Object> cfg = Map.of(
                    "type", "command",
                    "command", "printf %s '" + json + "'",
                    "timeout", 5);
            Map<String, Object> input = Map.of("tool_name", "demo");
            List<HookResult> results = exec.runAll(List.of(cfg), input).get();
            assertThat(results).hasSize(1);
            HookResult r = results.get(0);
            assertThat(r.getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(r.getModifiedInput()).containsEntry("a", "b");
        }

        @Test
        void exitTwoIsBlocking() throws Exception {
            HookExecutor exec = new HookExecutor();
            Map<String, Object> cfg = Map.of(
                    "type", "command",
                    "command", "printf '{\"decision\":\"block\",\"reason\":\"denied\"}'; exit 2",
                    "timeout", 5);
            List<HookResult> results = exec.runAll(List.of(cfg), Map.of()).get();
            assertThat(results).hasSize(1);
            HookResult r = results.get(0);
            assertThat(r.isBlocking()).isTrue();
            assertThat(r.getError()).isEqualTo("denied");
        }

        @Test
        void exitOneIsNonBlockingError() throws Exception {
            HookExecutor exec = new HookExecutor();
            Map<String, Object> cfg = Map.of(
                    "type", "command",
                    "command", "echo boom 1>&2; exit 1",
                    "timeout", 5);
            List<HookResult> results = exec.runAll(List.of(cfg), Map.of()).get();
            HookResult r = results.get(0);
            assertThat(r.getOutcome()).isEqualTo(HookResult.NON_BLOCKING_ERROR);
            assertThat(r.getError()).contains("boom");
        }

        @Test
        void exitTwoWithoutJsonUsesStderr() throws Exception {
            HookExecutor exec = new HookExecutor();
            Map<String, Object> cfg = Map.of(
                    "type", "command",
                    "command", "echo 'from stderr' 1>&2; exit 2",
                    "timeout", 5);
            List<HookResult> results = exec.runAll(List.of(cfg), Map.of()).get();
            HookResult r = results.get(0);
            assertThat(r.isBlocking()).isTrue();
            assertThat(r.getError()).isEqualTo("from stderr");
        }

        @Test
        void emptyCommandIsNonBlockingError() throws Exception {
            HookExecutor exec = new HookExecutor();
            Map<String, Object> cfg = Map.of("type", "command", "command", "");
            List<HookResult> results = exec.runAll(List.of(cfg), Map.of()).get();
            assertThat(results.get(0).getOutcome()).isEqualTo(HookResult.NON_BLOCKING_ERROR);
        }

        @Test
        void unknownTypeIsNonBlockingError() throws Exception {
            HookExecutor exec = new HookExecutor();
            Map<String, Object> cfg = Map.of("type", "weird", "command", "true");
            List<HookResult> results = exec.runAll(List.of(cfg), Map.of()).get();
            assertThat(results.get(0).getError()).contains("unknown hook type");
        }

        @Test
        void emptyHookConfigListReturnsEmpty() throws Exception {
            assertThat(new HookExecutor().runAll(List.of(), Map.of()).get()).isEmpty();
            assertThat(new HookExecutor().runAll(null, Map.of()).get()).isEmpty();
        }

        @Test
        void perFutureExceptionIsWrapped() throws Exception {
            HookExecutor exec = new HookExecutor();
            Map<String, Object> good = Map.of("type", "command", "command", "true", "timeout", 5);
            Map<String, Object> bad = new HashMap<>();
            bad.put("type", "command");
            // Missing "command" → non-blocking error result, not thrown exception.
            List<HookResult> results = exec.runAll(List.of(good, bad), Map.of()).get();
            assertThat(results).hasSize(2);
            assertThat(results.get(0).getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(results.get(1).getOutcome()).isEqualTo(HookResult.NON_BLOCKING_ERROR);
        }
    }

    @Nested
    @DisplayName("runPromptHook")
    class RunPromptHook {

        @Test
        void promptTypeUsesInjectedModelAndRendersVariables(@TempDir java.nio.file.Path workspace) throws Exception {
            AtomicReference<String> captured = new AtomicReference<>();
            HookExecutor exec = new HookExecutor((prompt, model, timeout) -> {
                captured.set(prompt);
                return "{\"decision\":\"allow\",\"additionalContext\":\"reviewed\"}";
            }, workspace);
            Map<String, Object> cfg = Map.of(
                    "type", "prompt", "prompt", "judge $TOOL_NAME $ARGUMENTS");
            List<HookResult> results = exec.runAll(List.of(cfg), Map.of("tool_name", "t")).get();
            assertThat(results.get(0).getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(results.get(0).getAdditionalContext()).isEqualTo("reviewed");
            assertThat(captured.get()).contains("judge t").contains("\"tool_name\":\"t\"");
            exec.close();
        }
    }

    @Test
    void sanityJsonMapperRoundTrips() throws Exception {
        Map<String, Object> data = Map.of("a", 1, "b", "two");
        String s = Json.MAPPER.writeValueAsString(data);
        @SuppressWarnings("unchecked")
        Map<String, Object> back = Json.MAPPER.readValue(s, Map.class);
        assertThat(back).containsEntry("a", 1).containsEntry("b", "two");
    }

    @Test
    void runAllCompletesForEmptyList() throws Exception {
        CompletableFuture<List<HookResult>> f = new HookExecutor().runAll(List.of(), Map.of());
        assertThat(f.get()).isEmpty();
    }

    @Test
    void runAllSessionIdEnrichesInput() throws Exception {
        // Indirect verification: the SESSION_ID env var is set when provided.
        HookExecutor exec = new HookExecutor();
        Map<String, Object> cfg = Map.of(
                "type", "command",
                "command", "printf '{\"additionalContext\":\"%s\"}' \"$SESSION_ID\"",
                "timeout", 5);
        List<HookResult> results = exec.runAll(List.of(cfg),
                Map.of("tool_name", "x"),
                "sess-42").get();
        HookResult r = results.get(0);
        assertThat(r.getOutcome())
                .as("hook outcome (additionalContext=%s, error=%s)",
                        r.getAdditionalContext(), r.getError())
                .isEqualTo(HookResult.SUCCESS);
        assertThat(r.getAdditionalContext()).startsWith("sess-42");
    }
}
