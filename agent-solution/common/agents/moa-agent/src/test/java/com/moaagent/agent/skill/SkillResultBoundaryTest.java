/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.moaagent.agent.execution.OperationCompletion;
import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestInputs;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * SkillResultBoundaryTest
 *
 * @since 2026-10-06
 */
class SkillResultBoundaryTest {
    @TempDir
    Path root;
    private SkillAssets assets;
    private AgentSessionApi session;
    private SkillActionRail rail;
    private final List<Map<String, Object>> inputs = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        Files.createDirectories(root.resolve("entry"));
        Files.writeString(root.resolve("entry/SKILL.md"), "---\nname: entry\ndescription: test\n---\nentry");
        for (String name : List.of("refine", "bind", "guard")) {
            Files.writeString(root.resolve(name + ".py"), name);
        }
        assets = new SkillAssets(root.toString(), "entry");
        session = AgentSessions.create("privacy-" + java.util.UUID.randomUUID(), Map.of(),
                AgentCard.builder().id("privacy").build(), List.of());
        SkillSession state = new SkillSession();
        state.setExecutionId("execution");
        state.setParentId("parent");
        state.save(session);
        rail = new SkillActionRail(assets, operations(), this::script);
    }

    @Test
    void chainBindsPrivateInputAndResumesWithoutRepeatingFirstStep() {
        var interruption = assertThrows(ToolInterruptException.class,
                () -> call("root", "call_mcp", request("refine", Map.of()), null));
        assertThat(interruption.getRequest().getMessage()).contains("PRIVATE_PAYLOAD", "root:bind");
        SkillSession state = SkillSession.load(session).orElseThrow();
        Map<String, Object> pending = Json.object(state.getPending().get("root"));
        assertThat(pending).containsEntry("operation", "bind").containsEntry("root", "refine")
                .containsEntry("root_arguments", Map.of()).containsEntry("binding_versions", Map.of("refine", 1));
        assertThat(state.getModelResults()).isEmpty();
        assertThat(inputs).hasSize(2);
        assertThat(Json.object(inputs.get(1).get("arguments"))).containsEntry("query_payload", "PRIVATE_PAYLOAD");
        rail = new SkillActionRail(assets, operations(), this::script);
        String result = call("root", "call_mcp", request("refine", Map.of()), "RAW_PRIVATE_RESPONSE");
        assertThat(result).contains("PUBLIC_OPTION", "refine@2").doesNotContain("PRIVATE", "query_payload",
                "participant_code");
        assertThat(inputs).hasSize(3);
        assertThat(call("root", "call_mcp", request("refine", Map.of()), "duplicate")).isEqualTo(result);
        assertThat(inputs).hasSize(3);
        assertThat(call("index", "skill_results", Map.of(), null)).contains("refine@2")
                .doesNotContain("PUBLIC_OPTION", "PRIVATE", "bind");
        assertThat(call("summary", "skill_results", Map.of("operation", "refine"), null)).isEqualTo(result);
        assertThat(call("hidden", "skill_results", Map.of("operation", "bind"), null)).contains("false")
                .doesNotContain("PRIVATE");
        state = SkillSession.load(session).orElseThrow();
        assertThat(state.getResultVersions()).containsEntry("refine", 1).containsEntry("bind", 2);
        assertThat(Json.write(state.getResults())).contains("PRIVATE_PAYLOAD", "PRIVATE_CARD");
        assertThat(Json.write(state.getReceipts())).doesNotContain("PRIVATE_PAYLOAD", "PRIVATE_CARD");
        assertThat(state.getPending()).isEmpty();
    }

    @Test
    void rejectsHiddenOperationAndModelSuppliedBoundFields() {
        assertThat(call("hidden", "call_versatile", request("bind", Map.of()), null)).contains("false");
        assertThat(call("override", "call_mcp", request("refine", Map.of("query_payload", "FORGED")), null))
                .contains("false").doesNotContain("FORGED");
        assertThat(inputs).isEmpty();
    }

    @Test
    void internalA2AResultPublishesOnlyRootOperationCompletion() {
        var completed = new ArrayList<OperationCompletion>();
        rail = new SkillActionRail(assets, operations(), this::script,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                List.of((completion, context) -> completed.add(completion)));
        assertThrows(ToolInterruptException.class,
                () -> call("root", "call_mcp", request("refine", Map.of()), null));
        assertThat(completed).isEmpty();
        assertThat(call("root", "call_mcp", request("refine", Map.of()), "RAW_PRIVATE_RESPONSE"))
                .contains("PUBLIC_OPTION").doesNotContain("RAW_PRIVATE_RESPONSE");
        assertThat(completed).hasSize(1);
        assertThat(completed.get(0).operation().name()).isEqualTo("refine");
        assertThat(completed.get(0).eventId()).isEqualTo("execution:root:refine:operation:completed");
        assertThat(completed.get(0).result().receipt()).containsEntry("version", 2);
        assertThat(completed.get(0).operation().source()).isEqualTo(OperationCompletion.Source.SKILL_SCRIPT);
        call("root", "call_mcp", request("refine", Map.of()), "duplicate");
        assertThat(completed).hasSize(1);
    }

    @Test
    void changedVersionDuringWaitFailsClosedWithoutRunningProcessor() {
        assertThrows(ToolInterruptException.class,
                () -> call("root", "call_mcp", request("refine", Map.of()), null));
        SkillSession state = SkillSession.load(session).orElseThrow();
        state.getResultVersions().put("refine", 9);
        state.save(session);
        assertThat(call("root", "call_mcp", request("refine", Map.of()), "PRIVATE_RESPONSE"))
                .contains("BUSINESS_EXECUTION_FAILED").doesNotContain("PRIVATE");
        assertThat(inputs).hasSize(2);
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("FAILED");
    }

    @Test
    void changedScriptDuringWaitRejectsResumeWithoutRunningProcessor() throws Exception {
        assertThrows(ToolInterruptException.class,
                () -> call("root", "call_mcp", request("refine", Map.of()), null));
        Files.writeString(root.resolve("bind.py"), "updated-bind-script");
        rail = new SkillActionRail(new SkillAssets(root.toString(), "entry"), operations(), this::script);
        assertThat(call("root", "call_mcp", request("refine", Map.of()), "PRIVATE_RESPONSE"))
                .contains("BUSINESS_EXECUTION_FAILED").doesNotContain("PRIVATE_RESPONSE");
        assertThat(inputs).hasSize(2);
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("FAILED");
    }

    @Test
    void terminalOutcomeContainsOnlyPublicSummary() {
        SkillOperation terminal = new SkillOperation(SkillOperation.Type.SCRIPT, "private", null, null, null,
                null, "refine.py", object(), object("query_payload"), Map.of(), false, true, 2, null,
                Map.of(), Map.of(), false, null, object("label"));
        rail = new SkillActionRail(assets, Map.of("terminal", terminal), (scope, source, input) -> Map.of(
                "success", true, "data", Map.of("query_payload", "PRIVATE_PAYLOAD"),
                "model_data", Map.of("label", "PUBLIC_RESULT")));
        assertThat(call("run", "call_mcp", request("terminal", Map.of()), null))
                .contains("PUBLIC_RESULT").doesNotContain("PRIVATE_PAYLOAD");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("SUCCESS");
        assertThat(SkillSession.load(session).orElseThrow().getOutcome())
                .containsEntry("success", true).containsEntry("status", "success")
                .containsKey("data").doesNotContainKey("PRIVATE_PAYLOAD");
    }

    @Test
    void noResultScriptAcceptsStructuredResponse() {
        SkillOperation terminal = new SkillOperation(SkillOperation.Type.A2A, "structured", "workspace", "lookup",
                "lookup", null, null, object("request"), object("value", "private"), Map.of(), false, true, 2,
                null, Map.of(), Map.of(), false, null, object("value"));
        rail = new SkillActionRail(assets, Map.of("structured", terminal), this::script);

        assertThrows(ToolInterruptException.class,
                () -> call("structured", "call_versatile", request("structured", Map.of("request", "A")), null));
        String result = call("structured", "call_versatile", request("structured", Map.of("request", "A")),
                Map.of("value", "PUBLIC", "private", "PRIVATE"));

        assertThat(result).contains("PUBLIC", "native_skill_v1")
                .doesNotContain("PRIVATE", "request");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("SUCCESS");
        assertThat(Json.object(SkillSession.load(session).orElseThrow().getResults().get("structured")))
                .containsEntry("private", "PRIVATE");
        assertThat(Json.object(SkillSession.load(session).orElseThrow().getModelResults().get("structured")))
                .containsEntry("summary", Map.of("value", "PUBLIC"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"not-json", "[]", "null", "{}", "{\"value\":42}"})
    void operationWithoutResultScriptRejectsInvalidDownstreamResults(String response) {
        var operation = new SkillOperation(SkillOperation.Type.A2A, "structured", "workspace", "lookup", "lookup",
                null, null, object(), object("value"), Map.of(), false, true, 1);
        rail = new SkillActionRail(assets, Map.of("structured", operation), this::script);
        assertThrows(ToolInterruptException.class,
                () -> call("invalid", "call_versatile", request("structured", Map.of()), null));

        assertThat(call("invalid", "call_versatile", request("structured", Map.of()), response))
                .contains("BUSINESS_EXECUTION_FAILED");
        var state = SkillSession.load(session).orElseThrow();
        assertThat(state.getState()).isEqualTo("FAILED");
        assertThat(state.getResults()).isEmpty();
        assertThat(state.getModelResults()).isEmpty();
        assertThat(inputs).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void projectsNestedJsonWithoutPrivateFieldsWithOptionalResultScript(boolean withScript) {
        var resultItem = object("label", "private");
        var summaryItem = object("label");
        var resultSchema = Map.<String, Object>of("type", "object", "properties",
                Map.of("items", Map.of("type", "array", "items", resultItem)),
                "required", List.of("items"), "additionalProperties", false);
        var summarySchema = Map.<String, Object>of("type", "object", "properties",
                Map.of("items", Map.of("type", "array", "items", summaryItem)),
                "required", List.of("items"), "additionalProperties", false);
        var operation = new SkillOperation(SkillOperation.Type.A2A, "nested", "workspace", "lookup", "lookup",
                null, withScript ? "refine.py" : null, object(), resultSchema, Map.of(), false, false, 1, null,
                        Map.of(), Map.of(), false,
                null, summarySchema);
        rail = new SkillActionRail(assets, Map.of("nested", operation), (scope, source, input) ->
                Map.of("success", true, "data", Json.object(input.get("result"))));
        assertThrows(ToolInterruptException.class,
                () -> call("nested", "call_versatile", request("nested", Map.of()), null));
        var response = Map.of("items", List.of(Map.of("label", "PUBLIC", "private", "PRIVATE_PAYLOAD")));
        assertThat(call("nested", "call_versatile", request("nested", Map.of()), Json.write(response)))
                .contains("PUBLIC").doesNotContain("PRIVATE_PAYLOAD", "private");
        assertThat(SkillSession.load(session).orElseThrow().getResults().get("nested")).isEqualTo(response);
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("ACTIVE");
        assertThat(inputs).isEmpty();
    }

    @Test
    void operationWithoutSummarySchemaDoesNotExposeDirectResponse() {
        var operation = new SkillOperation(SkillOperation.Type.A2A, "private", "workspace", "lookup", "lookup",
                null, null, object(), object("private"), Map.of(), false, false, 1);
        rail = new SkillActionRail(assets, Map.of("lookup", operation), this::script);
        assertThrows(ToolInterruptException.class,
                () -> call("private", "call_versatile", request("lookup", Map.of()), null));
        var result = Json.object(call("private", "call_versatile", request("lookup", Map.of()),
                Map.of("private", "PRIVATE_PAYLOAD")));
        assertThat(result).containsEntry("summary", Map.of());
        assertThat(Json.write(result)).doesNotContain("PRIVATE_PAYLOAD");
        assertThat(inputs).isEmpty();
    }

    @Test
    void defaultPolicyNeverReturnsPrivateDataOrLegacyReceipts() {
        SkillOperation operation = new SkillOperation(SkillOperation.Type.SCRIPT, "private", null, null, null,
                null, "refine.py", object(), object("query_payload"), Map.of(), false, false, 2);
        rail = new SkillActionRail(assets, Map.of("private", operation), this::script);
        assertThat(call("first", "call_mcp", request("private", Map.of()), null))
                .contains("summary", "private@1").doesNotContain("PRIVATE", "query_payload");
        SkillSession state = SkillSession.load(session).orElseThrow();
        state.getReceipts().put("old", Map.of("success", true, "data", Map.of("query_payload", "LEGACY_SECRET")));
        state.save(session);
        assertThat(call("old", "call_mcp", request("private", Map.of()), null))
                .contains("LEGACY_RECEIPT").doesNotContain("LEGACY_SECRET");
    }

    @Test
    void undeclaredSummaryFieldFailsInsteadOfFallingBackToPrivateResult() {
        rail = new SkillActionRail(assets, operations(), (scope, source, input) -> {
            if ("bind".equals(source)) {
                return Map.of("success", true, "data", Map.of("participant_code", "PRIVATE_CARD"),
                        "model_data", Map.of("label", "PUBLIC_OPTION", "participant_code", "PRIVATE_CARD"));
            }
            return script(scope, source, input);
        });
        assertThrows(ToolInterruptException.class,
                () -> call("root", "call_mcp", request("refine", Map.of()), null));
        assertThat(call("root", "call_mcp", request("refine", Map.of()), "PRIVATE_RESPONSE"))
                .contains("model_result_schema", "failed").doesNotContain("PRIVATE_CARD");
        assertThat(SkillSession.load(session).orElseThrow().getModelResults()).isEmpty();
    }

    @Test
    void rejectsMissingBindingsBeforeRemoteExecution() {
        var binding = new SkillResultBinding("refine", "/missing");
        Map<String, SkillOperation> operations = new HashMap<>(operations());
        SkillOperation original = operations.get("bind");
        operations.put("bind", new SkillOperation(original.type(), original.title(), original.adapter(),
                original.intent(), original.queryTemplate(), original.beforeScript(), original.resultScript(),
                original.inputSchema(), original.outputSchema(), Map.of(), false, false, 3, null,
                Map.of("query_payload", binding), Map.of("action", "bind"), true, null, object()));
        rail = new SkillActionRail(assets, operations, this::script);
        assertThat(call("root", "call_mcp", request("refine", Map.of()), null)).contains("failed");
        assertThat(inputs).hasSize(1);
    }

    @Test
    void rejectsCyclesAndAutomaticPublicOrConfirmedSteps() {
        SkillOperation original = operations().get("refine");
        var cycle = new SkillOperation(original.type(), "cycle", null, null, null, null, "refine.py",
                object(), object("query_payload"), Map.of(), false, false, 2, null,
                Map.of(), Map.of(), true, "cycle", object("label"));
        assertThatThrownBy(() -> new SkillActionRail(assets, Map.of("cycle", cycle), this::script))
                .isInstanceOf(IllegalArgumentException.class);
        var publicStep = new SkillOperation(SkillOperation.Type.SCRIPT, "public", null, null, null, null,
                "refine.py", object(), object("query_payload"), Map.of(), false, false, 2);
        assertThatThrownBy(() -> new SkillActionRail(assets, Map.of("refine", original, "bind", publicStep),
                this::script))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SkillOperation(SkillOperation.Type.A2A,
                "operation", "workspace", "reserve", "reserve",
                null, "bind.py", object(), object(), Map.of(), true, false, 1, null, Map.of(), Map.of(),
                true, null, object())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingModelDataProjectsOnlyPublicFieldsFromData() {
        var processed = Map.<String, Object>of("success", true,
                "data", Map.of("label", "PUBLIC", "private", "PRIVATE"));
        String result = scriptedResult(processed, object("label"));
        assertThat(result).contains("PUBLIC").doesNotContain("PRIVATE", "private");
        assertThat(SkillSession.load(session).orElseThrow().getResults().get("fallback"))
                .isEqualTo(processed.get("data"));
    }

    @Test
    void explicitModelDataTakesPrecedenceOverData() {
        String result = scriptedResult(Map.of("success", true,
                "data", Map.of("label", "BACKEND", "private", "PRIVATE"),
                "model_data", Map.of("label", "CURATED")), object("label"));
        assertThat(result).contains("CURATED").doesNotContain("BACKEND", "PRIVATE");
    }

    @Test
    void explicitlyEmptyModelDataDoesNotTriggerFallback() {
        String result = scriptedResult(Map.of("success", true,
                "data", Map.of("label", "BACKEND", "private", "PRIVATE"),
                "model_data", Map.of()), Map.of("type", "object", "properties",
                        Map.of("label", Map.of("type", "string")), "required", List.of(),
                        "additionalProperties", false));
        assertThat(Json.object(result)).containsEntry("summary", Map.of());
        assertThat(result).doesNotContain("BACKEND", "PRIVATE");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"not-an-object"})
    void invalidExplicitModelDataFailsWithoutFallback(String modelData) {
        Map<String, Object> processed = new HashMap<>();
        processed.put("success", true);
        processed.put("data", Map.of("label", "PUBLIC", "private", "PRIVATE"));
        processed.put("model_data", modelData);
        assertThat(scriptedResult(processed, object("label"))).contains("BUSINESS_EXECUTION_FAILED")
                .doesNotContain("PUBLIC", "PRIVATE");
        assertThat(SkillSession.load(session).orElseThrow().getResults()).isEmpty();
    }

    @Test
    void fallbackStillRequiresTheSummaryContract() {
        assertThat(scriptedResult(Map.of("success", true,
                "data", Map.of("label", "PUBLIC", "private", "PRIVATE")), object("missing")))
                .contains("BUSINESS_EXECUTION_FAILED").doesNotContain("PUBLIC", "PRIVATE");
    }

    @Test
    void missingModelDataInChainUsesThePublicRootContract() {
        var deployments = new HashMap<>(operations());
        var last = deployments.get("bind");
        deployments.put("bind", new SkillOperation(last.type(), last.title(), last.adapter(), last.intent(),
                last.queryTemplate(), last.beforeScript(), last.resultScript(), last.inputSchema(),
                object("label", "participant_code"), last.metadataBindings(), false, false, last.maxCalls(),
                last.scriptEnvironment(), last.inputBindings(), last.fixedArguments(), true, null, object()));
        rail = new SkillActionRail(assets, deployments, (scope, source, input) -> "bind".equals(source)
                ? Map.of("success", true, "data", Map.of("label", "PUBLIC", "participant_code", "PRIVATE"))
                : script(scope, source, input));
        assertThrows(ToolInterruptException.class,
                () -> call("root", "call_mcp", request("refine", Map.of()), null));
        assertThat(call("root", "call_mcp", request("refine", Map.of()), "result"))
                .contains("PUBLIC").doesNotContain("PRIVATE", "participant_code");
    }

    private String scriptedResult(Map<String, Object> processed, Map<String, Object> summary) {
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "fallback", null, null, null,
                null, "refine.py", object(), object("label", "private"), Map.of(), false, false, 1,
                null, Map.of(), Map.of(), false, null, summary);
        rail = new SkillActionRail(assets, Map.of("fallback", operation), (scope, source, input) -> processed);
        return call("fallback", "call_mcp", request("fallback", Map.of()), null);
    }

    private Map<String, Object> script(AgentSessionApi scope, String source, Map<String, Object> input) {
        inputs.add(input);
        return switch (source) {
            case "refine" -> Map.of("success", true, "data", Map.of("query_payload", "PRIVATE_PAYLOAD"));
            case "guard" -> Map.of("allow", true);
            default -> Map.of("success", true, "data", Map.of("participant_code", "PRIVATE_CARD"),
                    "model_data", Map.of("label", "PUBLIC_OPTION"));
        };
    }

    private static Map<String, SkillOperation> operations() {
        var first = new SkillOperation(SkillOperation.Type.SCRIPT, "筛选并核实", null, null, null, null,
                "refine.py", object(), object("query_payload"), Map.of(), false, false, 3, null,
                Map.of(), Map.of(), false, "bind", object("label"));
        var second = new SkillOperation(SkillOperation.Type.A2A, "后台核实", "workspace", "bind", "{query_payload}",
                "guard.py", "bind.py", object("action", "query_payload"), object("participant_code"), Map.of(), false,
                false, 3, null, Map.of("query_payload", new SkillResultBinding("refine", "/query_payload")),
                Map.of("action", "bind"), true, null, object());
        return Map.of("refine", first, "bind", second);
    }

    private String call(String id, String name, Map<String, Object> args, Object response) {
        String encoded = Json.write(args);
        var tool = ToolCall.builder().id(id).name(name).arguments(encoded).build();
        var toolInputs = TestInputs.tool(tool, name, encoded, null, null);
        Map<String, Object> extra = new HashMap<>();
        if (response != null) {
            extra.put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(id, response));
        }
        rail.beforeToolCall(AgentCallbackContext.builder().session(session).inputs(toolInputs).extra(extra).build());
        assertThat(tool.getArguments()).isEqualTo(encoded);
        if (toolInputs.getToolMsg() != null) {
            var toolMessage = org.junit.jupiter.api.Assertions.assertInstanceOf(
                    com.openjiuwen.core.foundation.llm.schema.ToolMessage.class, toolInputs.getToolMsg());
            assertThat(toolMessage.getContentAsString()).isEqualTo(String.valueOf(toolInputs
                    .getToolResult()));
        }
        return String.valueOf(toolInputs.getToolResult());
    }

    private static Map<String, Object> request(String name, Map<String, Object> arguments) {
        return Map.of("operation", name, "arguments", arguments);
    }

    private static Map<String, Object> object(String... names) {
        Map<String, Object> properties = new HashMap<>();
        for (String name : names) {
            properties.put(name, Map.of("type", "string"));
        }
        return Map.of("type", "object", "properties", properties, "required", List.of(names),
                "additionalProperties", false);
    }
}
