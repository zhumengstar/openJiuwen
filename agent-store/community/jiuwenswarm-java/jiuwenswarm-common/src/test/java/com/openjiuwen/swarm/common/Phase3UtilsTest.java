/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for shared utility contracts.
 *
 * @since 0.3.0
 */
class Phase3UtilsTest {

    // ---- ContextKeys ----

    @Test
    void contextKeys_hasExpectedValue() {
        assertEquals("__jiuwenswarm_channel__", ContextKeys.JIUWENSWARM_CHANNEL_CONTEXT_KEY);
    }

    // ---- ChatFinal ----

    @Test
    void chatFinal_annotateSetsFinalModeWhenMissing() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.final");
        Map<String, Object> result = ChatFinal.annotateChatFinal(payload);
        assertEquals("patch_segment", result.get("final_mode"));
        assertEquals("chat.final", result.get("event_type"));
    }

    @Test
    void chatFinal_annotateDoesNotOverwriteExistingFinalMode() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.final");
        payload.put("final_mode", "append");
        Map<String, Object> result = ChatFinal.annotateChatFinal(payload);
        assertEquals("append", result.get("final_mode"));
    }

    @Test
    void chatFinal_annotateSkipsNonChatFinalEvent() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.delta");
        Map<String, Object> result = ChatFinal.annotateChatFinal(payload);
        assertNull(result.get("final_mode"));
    }

    @Test
    void chatFinal_annotateSetsEventTypeWhenMissing() {
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> result = ChatFinal.annotateChatFinal(payload);
        assertEquals("chat.final", result.get("event_type"));
        assertEquals("patch_segment", result.get("final_mode"));
    }

    @Test
    void chatFinal_ensureInPlaceWritesWhenMissing() {
        Map<String, Object> payload = new LinkedHashMap<>();
        ChatFinal.ensureFinalModeInPlace(payload, ChatFinal.FINAL_MODE_APPEND);
        assertEquals("append", payload.get("final_mode"));
    }

    @Test
    void chatFinal_ensureInPlaceSkipsNonChatFinal() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "tool.call");
        ChatFinal.ensureFinalModeInPlace(payload);
        assertNull(payload.get("final_mode"));
    }

    // ---- WorkMode ----

    @Test
    void workMode_normalizeValidValues() {
        assertEquals("code", WorkMode.normalizeWorkMode("CODE"));
        assertEquals("work", WorkMode.normalizeWorkMode("Work"));
        assertEquals("code", WorkMode.normalizeWorkMode(" code "));
    }

    @Test
    void workMode_normalizeInvalidFallsBack() {
        assertEquals("work", WorkMode.normalizeWorkMode("invalid"));
        assertEquals("code", WorkMode.normalizeWorkMode(null, "code"));
    }

    @Test
    void workMode_isDefaultProjectId() {
        assertTrue(WorkMode.isDefaultProjectId(null));
        assertTrue(WorkMode.isDefaultProjectId(""));
        assertTrue(WorkMode.isDefaultProjectId("default"));
        assertTrue(WorkMode.isDefaultProjectId("default_code"));
        assertFalse(WorkMode.isDefaultProjectId("my-project"));
    }

    @Test
    void workMode_resolveDefaultProjectId() {
        assertEquals("default_code", WorkMode.resolveDefaultProjectId("code"));
        assertEquals("default", WorkMode.resolveDefaultProjectId("work"));
        assertEquals("default", WorkMode.resolveDefaultProjectId("invalid"));
    }

    // ---- OpenRouterAttribution ----

    @Test
    void openRouter_isOpenRouterProvider() {
        assertTrue(OpenRouterAttribution.isOpenRouterProvider("openrouter"));
        assertTrue(OpenRouterAttribution.isOpenRouterProvider(" OpenRouter "));
        assertFalse(OpenRouterAttribution.isOpenRouterProvider("openai"));
        assertFalse(OpenRouterAttribution.isOpenRouterProvider(null));
    }

    @Test
    void openRouter_injectAttributionHeaders() {
        Map<String, Object> mcc = new LinkedHashMap<>();
        mcc.put("client_provider", "openrouter");
        Map<String, Object> result = OpenRouterAttribution.injectAttributionHeaders(mcc);
        assertNotNull(result.get("custom_headers"));
        @SuppressWarnings("unchecked")
        Map<String, Object> headers = (Map<String, Object>) result.get("custom_headers");
        assertEquals("https://openjiuwen.com/", headers.get("HTTP-Referer"));
    }

    @Test
    void openRouter_doesNotInjectForNonOpenRouter() {
        Map<String, Object> mcc = new LinkedHashMap<>();
        mcc.put("client_provider", "openai");
        OpenRouterAttribution.injectAttributionHeaders(mcc);
        assertNull(mcc.get("custom_headers"));
    }

    @Test
    void openRouter_injectToConfig() {
        Map<String, Object> defaultsEntry = new LinkedHashMap<>();
        Map<String, Object> innerMcc = new LinkedHashMap<>();
        innerMcc.put("client_provider", "openrouter");
        defaultsEntry.put("model_client_config", innerMcc);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("models", Map.of("defaults", List.of(defaultsEntry)));
        OpenRouterAttribution.injectAttributionToConfig(config);
        assertNotNull(innerMcc.get("custom_headers"));
    }

    // ---- StageTimer ----

    @Test
    void stageTimer_recordsStages() {
        StageTimer timer = new StageTimer();
        sleepMs(10);
        timer.mark("stage1");
        sleepMs(20);
        timer.mark("stage2");
        String rendered = timer.render();
        assertTrue(rendered.contains("stage1="));
        assertTrue(rendered.contains("stage2="));
    }

    @Test
    void stageTimer_renderSlowestFirst() {
        StageTimer timer = new StageTimer();
        sleepMs(5);
        timer.mark("fast");
        sleepMs(20);
        timer.mark("slow");
        String rendered = timer.render(true);
        assertTrue(rendered.indexOf("slow") < rendered.indexOf("fast"));
    }

    @Test
    void stageTimer_totalMsPositive() {
        StageTimer timer = new StageTimer();
        sleepMs(10);
        assertTrue(timer.totalMs() > 0);
    }

    // ---- ReasoningConfig ----

    @Test
    void reasoningConfig_resolveDeepseekOfficial() {
        String kind = ReasoningConfig.resolveReasoningProviderKind("https://api.deepseek.com");
        assertEquals("deepseek_official", kind);
    }

    @Test
    void reasoningConfig_resolveDashscopeBailian() {
        String kind = ReasoningConfig.resolveReasoningProviderKind(
                "https://dashscope.aliyuncs.com/compatible-mode/v1");
        assertEquals("dashscope_bailian", kind);
    }

    @Test
    void reasoningConfig_resolveUnknownReturnsNull() {
        assertNull(ReasoningConfig.resolveReasoningProviderKind("https://api.openai.com"));
        assertNull(ReasoningConfig.resolveReasoningProviderKind(null));
    }

    @Test
    void reasoningConfig_normalizeLevel() {
        assertEquals("off", ReasoningConfig.normalizeReasoningLevel("disable"));
        assertEquals("low", ReasoningConfig.normalizeReasoningLevel("enabled"));
        assertEquals("medium", ReasoningConfig.normalizeReasoningLevel("med"));
        assertEquals("high", ReasoningConfig.normalizeReasoningLevel("high"));
        assertNull(ReasoningConfig.normalizeReasoningLevel(null));
        assertNull(ReasoningConfig.normalizeReasoningLevel("nonsense"));
    }

    @Test
    void reasoningConfig_resolveTarget() {
        String[] result = ReasoningConfig.resolveReasoningTarget(
                "deepseek", "https://api.deepseek.com", "deepseek-v4-pro");
        assertNotNull(result);
        assertEquals("deepseek_official", result[0]);
        assertEquals("deepseek-v4-pro", result[1]);
    }

    @Test
    void reasoningConfig_resolveTargetUnsupportedModel() {
        assertNull(ReasoningConfig.resolveReasoningTarget(
                "deepseek", "https://api.deepseek.com", "gpt-4"));
    }

    // ---- ReasoningInjector ----

    @Test
    void reasoningInjector_injectReasoningParamsDeepseek() {
        Map<String, Object> modelConfig = new LinkedHashMap<>();
        modelConfig.put("reasoning_level", "high");
        Map<String, Object> clientConfig = new LinkedHashMap<>();
        clientConfig.put("client_provider", "deepseek");
        clientConfig.put("api_base", "https://api.deepseek.com");
        clientConfig.put("model_name", "deepseek-v4-pro");
        Map<String, Object> result = ReasoningInjector.injectReasoningParams(clientConfig, modelConfig);
        assertNull(result.get("reasoning_level"));
        assertEquals("high", result.get("reasoning_effort"));
        @SuppressWarnings("unchecked")
        Map<String, Object> extraBody = (Map<String, Object>) result.get("extra_body");
        assertNotNull(extraBody);
        @SuppressWarnings("unchecked")
        Map<String, Object> thinking = (Map<String, Object>) extraBody.get("thinking");
        assertEquals("enabled", thinking.get("type"));
    }

    @Test
    void reasoningInjector_noLevelReturnsConfig() {
        Map<String, Object> modelConfig = new LinkedHashMap<>();
        modelConfig.put("model", "gpt-4");
        Map<String, Object> clientConfig = new LinkedHashMap<>();
        clientConfig.put("client_provider", "openai");
        Map<String, Object> result = ReasoningInjector.injectReasoningParams(clientConfig, modelConfig);
        assertNull(result.get("reasoning_level"));
        assertEquals("gpt-4", result.get("model"));
    }

    @Test
    void reasoningInjector_buildReasoningModelRequestKwargs() {
        Map<String, Object> modelConfig = new LinkedHashMap<>();
        modelConfig.put("reasoning_level", "high");
        modelConfig.put("max_tokens", 4096);
        Map<String, Object> clientConfig = new LinkedHashMap<>();
        clientConfig.put("client_provider", "deepseek");
        clientConfig.put("api_base", "https://api.deepseek.com");
        Map<String, Object> result = ReasoningInjector.buildReasoningModelRequestKwargs(
                clientConfig, modelConfig, "deepseek-v4-pro");
        assertEquals("deepseek-v4-pro", result.get("model"));
        assertNull(result.get("reasoning_level"));
        assertEquals("high", result.get("reasoning_effort"));
    }

    // ---- ToolDisplay ----

    @Test
    void toolDisplay_buildDisplayNameForWrite() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("file_path", "/tmp/test.txt");
        String name = ToolDisplay.buildToolDisplayName("write_file", args);
        assertEquals("写入 test.txt", name);
    }

    @Test
    void toolDisplay_buildDisplayNameForRead() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("target_file", "/home/user/code.py");
        String name = ToolDisplay.buildToolDisplayName("read_file", args);
        assertEquals("读取 code.py", name);
    }

    @Test
    void toolDisplay_buildDisplayNameForSearch() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("query", "TODO");
        String name = ToolDisplay.buildToolDisplayName("grep", args);
        assertEquals("搜索 \"TODO\"", name);
    }

    @Test
    void toolDisplay_buildDisplayNameForCommand() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("command", "ls -la");
        String name = ToolDisplay.buildToolDisplayName("bash", args);
        assertEquals("执行 ls -la", name);
    }

    @Test
    void toolDisplay_buildDisplayNameForSendMessage() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("to", "player-x");
        args.put("content", "move to position 3");
        String name = ToolDisplay.buildToolDisplayName("send_message", args);
        assertTrue(name.contains("player-x"));
    }

    @Test
    void toolDisplay_buildDisplayNameForEmptyArgs() {
        // list_dir has verb "列出" (in FILE_VERBS) but no file arg → empty fallback
        String name = ToolDisplay.buildToolDisplayName("list_dir", Map.of());
        assertEquals("", name);
    }

    @Test
    void toolDisplay_buildDisplayNameForUnknownTool() {
        String name = ToolDisplay.buildToolDisplayName("unknown_tool", Map.of());
        assertEquals("", name);
    }

    @Test
    void toolDisplay_extractCallGoalFromMap() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("call_goal", "调研 openJiuwen 官网信息");
        args.put("file_path", "/tmp/test.txt");
        ToolDisplay.ExtractResult result = ToolDisplay.extractCallGoal(args);
        assertEquals("调研 openJiuwen 官网信息", result.name());
        @SuppressWarnings("unchecked")
        Map<String, Object> cleaned = (Map<String, Object>) result.cleaned();
        assertFalse(cleaned.containsKey("call_goal"));
        assertTrue(cleaned.containsKey("file_path"));
    }

    @Test
    void toolDisplay_extractCallGoalFromJsonString() {
        String argsJson = "{\"call_goal\":\"test goal\",\"path\":\"/x\"}";
        ToolDisplay.ExtractResult result = ToolDisplay.extractCallGoal(argsJson);
        assertEquals("test goal", result.name());
    }

    @Test
    void toolDisplay_injectCallGoalSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("properties", new LinkedHashMap<String, Object>());
        ToolDisplay.injectCallGoalSchema(schema);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) schema.get("properties");
        assertTrue(props.containsKey("call_goal"));
    }

    // ---- ModeMatrix ----

    @Test
    void modeMatrix_normalizeModeText() {
        assertEquals("agent", ModeMatrix.normalizeModeText("AGENT"));
        assertEquals("agent", ModeMatrix.normalizeModeText(null));
        assertEquals("team.plan", ModeMatrix.normalizeModeText("  Team.Plan  "));
    }

    @Test
    void modeMatrix_canonicalizeTeamPlan() {
        assertEquals("team.plan.normal", ModeMatrix.canonicalizeModeText("team.plan"));
        assertEquals("code.team", ModeMatrix.canonicalizeModeText("team.code"));
        assertEquals("agent", ModeMatrix.canonicalizeModeText("agent"));
    }

    @Test
    void modeMatrix_normalizeWorkMode() {
        assertEquals("code", ModeMatrix.normalizeWorkMode("CODE"));
        assertEquals("work", ModeMatrix.normalizeWorkMode("Work"));
        assertNull(ModeMatrix.normalizeWorkMode("invalid"));
        assertNull(ModeMatrix.normalizeWorkMode(null));
    }

    @Test
    void modeMatrix_isPlanMode() {
        assertTrue(ModeMatrix.isPlanMode("agent.plan"));
        assertTrue(ModeMatrix.isPlanMode("team.plan.normal"));
        assertFalse(ModeMatrix.isPlanMode("agent"));
    }

    @Test
    void modeMatrix_isTeamMode() {
        assertTrue(ModeMatrix.isTeamMode("team"));
        assertTrue(ModeMatrix.isTeamMode("code.team"));
        assertFalse(ModeMatrix.isTeamMode("agent"));
    }

    @Test
    void modeMatrix_isTeamPlanMode() {
        assertTrue(ModeMatrix.isTeamPlanMode("team.plan"));
        assertTrue(ModeMatrix.isTeamPlanMode("team.plan.code"));
        assertFalse(ModeMatrix.isTeamPlanMode("team"));
    }

    @Test
    void modeMatrix_isCodeProfileMode() {
        assertTrue(ModeMatrix.isCodeProfileMode("code.normal"));
        assertTrue(ModeMatrix.isCodeProfileMode("code.team"));
        assertFalse(ModeMatrix.isCodeProfileMode("agent"));
    }

    @Test
    void modeMatrix_baseModeWithoutPlan() {
        assertEquals("agent", ModeMatrix.baseModeWithoutPlan("agent.plan"));
        assertEquals("team", ModeMatrix.baseModeWithoutPlan("team.plan.normal"));
        assertEquals("agent", ModeMatrix.baseModeWithoutPlan("agent"));
    }

    @Test
    void modeMatrix_composeWebMode() {
        String[] result = ModeMatrix.composeWebMode("agent", "work");
        assertNotNull(result);
        assertEquals("agent", result[0]);
        assertNull(result[1]);
        assertEquals("agent", result[2]);

        String[] codeResult = ModeMatrix.composeWebMode("agent", "code");
        assertEquals("code", codeResult[0]);
        assertEquals("normal", codeResult[1]);
        assertEquals("code.normal", codeResult[2]);
    }

    @Test
    void modeMatrix_composeWebModeReturnsNullForUnknown() {
        assertNull(ModeMatrix.composeWebMode("agent.plan", "invalid"));
    }

    @Test
    void modeMatrix_resolveRequestModeWebComposition() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("mode", "agent");
        params.put("work_mode", "code");
        ModeMatrix.ResolvedMode resolved = ModeMatrix.resolveRequestMode(params,
                (modeText, workMode) -> new String[]{"agent", null, "agent"});
        assertTrue(resolved.fromWebComposition());
        assertEquals("code", resolved.workMode());
        assertEquals("code.normal", resolved.canonicalMode());
        assertTrue(resolved.codeProfile());
    }

    @Test
    void modeMatrix_resolveRequestModeLegacy() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("mode", "agent.fast");
        ModeMatrix.ResolvedMode resolved = ModeMatrix.resolveRequestMode(params,
                (modeText, workMode) -> new String[]{"agent", "fast", "agent.fast"});
        assertFalse(resolved.fromWebComposition());
        assertEquals("agent", resolved.managerMode());
    }

    // ---- Utils ----

    @Test
    void utils_envUrlReturnsDefaultWhenBlank() {
        // env var not set → default
        String result = Utils.envUrl("JIUWENSWARM_TEST_NONEXISTENT_ENV_VAR", "https://default.example.com");
        assertEquals("https://default.example.com", result);
    }

    @Test
    void utils_resolveGitBranchNonDir() {
        assertEquals("HEAD", Utils.resolveGitBranch(null));
        assertEquals("HEAD", Utils.resolveGitBranch(""));
        assertEquals("HEAD", Utils.resolveGitBranch("/nonexistent/path/that/should/not/exist"));
    }

    @Test
    void utils_maskSensitiveMasksApiKey() {
        String result = Utils.maskSensitive("api_key=sk-1234567890abcdef");
        assertTrue(result.contains("******"));
        assertFalse(result.contains("sk-1234567890abcdef"));
    }

    @Test
    void utils_maskSensitiveNullReturnsEmpty() {
        assertEquals("", Utils.maskSensitive(null));
    }

    @Test
    void utils_copyDiffResultDefaults() {
        Utils.CopyDiffResult diff = new Utils.CopyDiffResult();
        assertTrue(diff.getAddedDirs().isEmpty());
        assertTrue(diff.getAddedFiles().isEmpty());
        assertTrue(diff.getOverwrittenFiles().isEmpty());
    }

    @Test
    void utils_copyDiffResultCustomLists() {
        Utils.CopyDiffResult diff = new Utils.CopyDiffResult(
                List.of("/dir1"), List.of("/file1"), List.of("/over1"));
        assertEquals(1, diff.getAddedDirs().size());
        assertEquals(1, diff.getAddedFiles().size());
        assertEquals(1, diff.getOverwrittenFiles().size());
    }

    // ---- helpers ----

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
