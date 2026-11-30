/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.extractor.ExtractorConfig;
import com.openjiuwen.studio.dsl.extractor.ExtractorEngine;
import com.openjiuwen.studio.dsl.extractor.ExtractorLlmExtractor;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentConfig;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentEngine;
import com.openjiuwen.studio.dsl.flowapi.FlowApiEngine;
import com.openjiuwen.studio.dsl.flowcard.FlowCardConfig;
import com.openjiuwen.studio.dsl.flowend.FlowEndConfig;
import com.openjiuwen.studio.dsl.flowinput.FlowInputEngine;
import com.openjiuwen.studio.dsl.flowsetvariable.FlowSetVariableConfig;
import com.openjiuwen.studio.dsl.flowsetvariable.FlowSetVariableEngine;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionConfig;
import com.openjiuwen.studio.dsl.ir.IrAssembleException;
import com.openjiuwen.studio.dsl.ir.IrSchemaValidator;
import com.openjiuwen.studio.dsl.kb.KBAdapterFactory;
import com.openjiuwen.studio.dsl.kb.KbHttp;
import com.openjiuwen.studio.dsl.kb.KBSearchResult;
import com.openjiuwen.studio.dsl.kb.KnowledgeRetrievalEngine;
import com.openjiuwen.studio.dsl.kb.LakeSearchAdapter;
import com.openjiuwen.studio.dsl.kb.RagFlowAdapter;
import com.openjiuwen.studio.dsl.llmchain.LlmChainConfig;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.questioner.QuestionerConfig;
import com.openjiuwen.studio.dsl.questioner.QuestionerEngine;
import com.openjiuwen.studio.dsl.rails.ActionConfig;
import com.openjiuwen.studio.dsl.rails.RailsRegistry;
import com.openjiuwen.studio.dsl.rails.formatters.DateTimeFormatValidateAction;
import com.openjiuwen.studio.dsl.rails.formatters.DateUtilCompatibleParser;
import com.openjiuwen.studio.dsl.rails.validators.CommonDataFormatCheckAction;
import com.openjiuwen.studio.dsl.rails.validators.NumberRangeValidateAction;
import com.openjiuwen.studio.dsl.store.InMemoryConversationValsStore;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;
import com.openjiuwen.studio.dsl.testsupport.StubModelContext;
import com.openjiuwen.studio.dsl.util.DictStreamTransformConfig;
import com.openjiuwen.studio.dsl.util.DictStreamTransformer;
import com.openjiuwen.studio.dsl.util.OutboundUrlSafety;
import com.openjiuwen.studio.dsl.util.StudioModelConfigs;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ISSUE-L1 oracle parity for items judged as "align with Python".
 *
 * @since 2026-09-28
 */
class IssueL1OracleParityTest {
    @Test
    void l21_blankWorkflowId_skipsRedisPersist() {
        InMemoryConversationValsStore store = new InMemoryConversationValsStore();
        store.setMap("global.vals.wf.cid", Map.of("seed", 1), 60);
        WorkflowVariableScope scope = new WorkflowVariableScope();
        FlowSetVariableEngine engine =
                new FlowSetVariableEngine(
                        FlowSetVariableConfig.fromNodeConfigs(
                                Map.of("variableMapping", Map.of("assigned", "${ephemeral}"))),
                        scope,
                        "",
                        store);
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(FlowSetVariableEngine.SESSION_VAR_DEFS))
                .thenReturn(Map.of("assigned", Map.of()));
        engine.invoke(
                Map.of(
                        "userFields",
                        Map.of("ephemeral", "v", "conversationId", "cid"),
                        "conversationId",
                        "cid"),
                session);
        assertThat(scope.snapshot()).containsEntry("assigned", "v");
        // Fake key global.vals.wf.cid must not be written when workflowId blank.
        assertThat(store.getMap("global.vals.wf.cid")).containsEntry("seed", 1);
        assertThat(store.getMap("global.vals.wf.cid")).doesNotContainKey("assigned");
    }

    @Test
    void l22_missingChatHistoryMaxRounds_isNullAllHistory() {
        ExtractorConfig cfg =
                ExtractorConfig.fromNodeConfigs(
                        Map.of(
                                "model",
                                Map.of("modelName", "m", "modelType", "openai"),
                                "withChatHistory",
                                true,
                                "fieldNames",
                                List.of(Map.of("fieldName", "name", "cnFieldName", "姓名"))));
        assertThat(cfg.chatHistoryMaxRounds()).isNull();
    }

    @Test
    void l22_explicitZero_isZero() {
        ExtractorConfig cfg =
                ExtractorConfig.fromNodeConfigs(
                        Map.of(
                                "model",
                                Map.of("modelName", "m", "modelType", "openai"),
                                "withChatHistory",
                                true,
                                "chatHistoryMaxRounds",
                                0,
                                "fieldNames",
                                List.of(Map.of("fieldName", "name"))));
        assertThat(cfg.chatHistoryMaxRounds()).isEqualTo(0);
    }

    @Test
    void l22_illegalChatHistoryMaxRounds_keptUntilHistoryTrim() {
        ExtractorConfig cfg =
                ExtractorConfig.fromNodeConfigs(
                        Map.of(
                                "model",
                                Map.of("modelName", "m", "modelType", "openai"),
                                "withChatHistory",
                                true,
                                "chatHistoryMaxRounds",
                                "abc",
                                "fieldNames",
                                List.of(Map.of("fieldName", "name"))));
        // Oracle format keeps non-int; does not fail at config parse.
        assertThat(cfg.chatHistoryMaxRounds()).isEqualTo("abc");
        // Oracle get_latest_k_rounds_chat: TypeError on -k for str.
        assertThatThrownBy(
                        () ->
                                ExtractorLlmExtractor.getLatestKRoundsChat(
                                        List.of(Map.of("role", "user", "content", "hi")), "abc"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bad operand type for unary");
    }

    @Test
    void l25_responseTypeReply_returnsEmptyWithoutThrow() {
        QuestionerConfig cfg =
                QuestionerConfig.fromNodeConfigs(
                        Map.of("questionContent", "请问？", "responseType", "reply"));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        Map<String, Object> out =
                engine.invoke(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(out).isEmpty();
    }

    @Test
    void l26_extractor_doesNotEmitQuestionField() {
        ExtractorConfig cfg =
                ExtractorConfig.fromNodeConfigs(
                        Map.of(
                                "model",
                                Map.of("modelName", "m", "modelType", "openai"),
                                "questionContent",
                                "请提取姓名",
                                "field_names",
                                List.of(
                                        Map.of(
                                                "field_name",
                                                "name",
                                                "cn_field_name",
                                                "姓名",
                                                "description",
                                                "姓名"))));
        ExtractorEngine engine =
                new ExtractorEngine("ext", cfg, messages -> "{\"name\": \"张三\"}");
        Map<String, Object> out =
                engine.invoke(
                        Map.of("userFields", Map.of()),
                        null,
                        new StubModelContext(new UserMessage("我叫张三")));
        assertThat(out).doesNotContainKey("question");
        assertThat(out).containsEntry("name", "张三");
    }

    @Test
    void l31_uuid_uppercase_rejected() {
        CommonDataFormatCheckAction action =
                new CommonDataFormatCheckAction(new ActionConfig(Map.of("id", "UUID")));
        Map<String, Object> out =
                action.execute(
                        Map.of(
                                "arguments",
                                Map.of("id", "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE")));
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) out.get("arguments");
        assertThat(args.get("id")).isNull();
    }

    @Test
    void l31_uuid_lowercase_accepted() {
        CommonDataFormatCheckAction action =
                new CommonDataFormatCheckAction(new ActionConfig(Map.of("id", "uuid")));
        Map<String, Object> out =
                action.execute(
                        Map.of(
                                "arguments",
                                Map.of("id", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")));
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) out.get("arguments");
        assertThat(args.get("id")).isEqualTo("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
    }

    @Test
    void l32_base64_withNonAlphabetChars_acceptedLikePython() {
        // Valid "hi" base64 is aGk=; insert whitespace/noise that strict decoder rejects.
        String noisy = "aG k=";
        CommonDataFormatCheckAction action =
                new CommonDataFormatCheckAction(new ActionConfig(Map.of("img", "image_base64")));
        Map<String, Object> out = action.execute(Map.of("arguments", Map.of("img", noisy)));
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) out.get("arguments");
        assertThat(args.get("img")).isEqualTo(noisy);
    }

    @Test
    void l33_numberRange_stringStaysFloatEvenWhenEndsAreInts() {
        NumberRangeValidateAction action =
                new NumberRangeValidateAction(new ActionConfig(Map.of("age", List.of(0, 100))));
        Map<String, Object> out = action.execute(Map.of("arguments", Map.of("age", "30")));
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) out.get("arguments");
        assertThat(args.get("age")).isEqualTo(30.0D);
    }

    @Test
    void l33_numberRange_boolAcceptedAsPythonInt() {
        NumberRangeValidateAction action =
                new NumberRangeValidateAction(new ActionConfig(Map.of("flag", List.of(0, 1))));
        Map<String, Object> out = action.execute(Map.of("arguments", Map.of("flag", true)));
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) out.get("arguments");
        assertThat(args.get("flag")).isEqualTo(1L);
    }

    @Test
    void l14_blankThinkingType_throws() {
        Map<String, Object> conf = minimalLlmConf();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("modelName", "m");
        model.put("modelType", "openai");
        model.put("hyperParameters", Map.of("thinking", Map.of("type", "")));
        conf.put("model", model);
        assertThatThrownBy(() -> LlmChainConfig.from("llm", conf))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("model thinking type is not valid");
    }

    @Test
    void l24_missingBranches_throws() {
        assertThatThrownBy(() -> IntentDetectionConfig.fromNodeConfigs(Map.of("prompt", "x")))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("FAILED TO MATCH VALID CATEGORIES");
    }

    @Test
    void l7_maxIterationOver100_throws() {
        assertThatThrownBy(
                        () ->
                                FlowAgentConfig.from(
                                        "a1",
                                        Map.of(
                                                "strategy_name",
                                                "ReAct",
                                                "strategy_provider",
                                                "JiuWen",
                                                "max_iteration",
                                                150,
                                                "agentId",
                                                "aid",
                                                "url",
                                                "http://x")))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("must be <= 100");
    }

    @Test
    void l8_invokeException_returnsFlatErrorWithoutUserFields() {
        StudioEngineTestSupport.clear();
        StudioEngineTestSupport.installFlowAgent(
                flowAgentBridge(
                        mapped -> {
                            throw new IllegalStateException("oracle-flat-error");
                        }));
        try {
            FlowAgentEngine engine =
                    StudioEngineTestSupport.createFlowAgent("a1", minimalFlowAgentConf());
            Map<String, Object> out =
                    engine.invoke(
                            Map.of("userFields", Map.of("query", "q")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(out).doesNotContainKey("userFields");
            assertThat(out).containsEntry("result_type", "error");
            assertThat(String.valueOf(out.get("output"))).contains("oracle-flat-error");
        } finally {
            StudioEngineTestSupport.clear();
        }
    }

    @Test
    void l8_softErrorResult_stillWrappedInUserFields() {
        StudioEngineTestSupport.clear();
        StudioEngineTestSupport.installFlowAgent(
                flowAgentBridge(
                        mapped ->
                                Map.of(
                                        "output",
                                        "Max iterations reached without completion",
                                        "result_type",
                                        "error")));
        try {
            FlowAgentEngine engine =
                    StudioEngineTestSupport.createFlowAgent("a1", minimalFlowAgentConf());
            Map<String, Object> out =
                    engine.invoke(
                            Map.of("userFields", Map.of("query", "q")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(out).containsKey("userFields");
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
            assertThat(uf).containsEntry("result_type", "error");
            assertThat(uf.get("output")).isEqualTo("Max iterations reached without completion");
        } finally {
            StudioEngineTestSupport.clear();
        }
    }

    @Test
    void l11_frequencyPenalty_passthrough() {
        ModelRequestConfig req =
                StudioModelConfigs.buildRequest(
                        "m", Map.of("frequency_penalty", 0.3), 0.5, 0.5);
        assertThat(req.getExtraFields()).containsEntry("frequency_penalty", 0.3);
    }

    @Test
    void l29_ragFlow_missingCode_throws() {
        assertThatThrownBy(() -> RagFlowAdapter.parseResponse(Map.of("data", Map.of("chunks", List.of()))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-zero code");
    }

    @Test
    void l29_ragFlow_stringZero_throws() {
        assertThatThrownBy(
                        () ->
                                RagFlowAdapter.parseResponse(
                                        Map.of("code", "0", "data", Map.of("chunks", List.of()))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void l34_dotDate_parses() {
        assertThat(DateUtilCompatibleParser.tryParse("2024.05.20"))
                .isPresent()
                .get()
                .extracting(LocalDateTime::toLocalDate)
                .asString()
                .isEqualTo("2024-05-20");
    }

    @Test
    void l34_cnPointTime_parses() {
        LocalDateTime dt =
                DateUtilCompatibleParser.tryParse("2024年5月20日 10点30分").orElseThrow();
        assertThat(dt.getHour() + ":" + dt.getMinute()).isEqualTo("10:30");
    }

    @Test
    void l34_alreadyMatchingTarget_returnsOriginal() {
        DateTimeFormatValidateAction action =
                new DateTimeFormatValidateAction(new ActionConfig(Map.of("t", "%Y-%m-%d")));
        Map<String, Object> out = action.execute(Map.of("arguments", Map.of("t", "2024-05-20")));
        Object args = out.get("arguments");
        assertThat(args).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) args;
        assertThat(m.get("t")).isEqualTo("2024-05-20");
    }

    @Test
    void l18_httpBodyLimit_matchesOracle10Mb() {
        assertThat(OutboundUrlSafety.MAX_HTTP_BODY_BYTES).isEqualTo(10 * 1024 * 1024);
    }

    @Test
    void l27_workflowVersion_required_schemaVersionIgnored() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowVersion", "0.6.0");
        ir.put("components", List.of(Map.of("id", "only", "type", "jiuwen.message", "configs", Map.of())));
        assertThatCode(() -> IrSchemaValidator.validate(ir)).doesNotThrowAnyException();
        ir.remove("workflowVersion");
        assertThatThrownBy(() -> IrSchemaValidator.validate(ir))
                .isInstanceOf(IrAssembleException.class)
                .hasMessageContaining("workflowVersion");
    }

    @Test
    void l30_lakeSearch_noSubtitleTitleFallback_noChunkIdFileId_noKbType() {
        Map<String, Object> resp =
                Map.of(
                        "doc_list",
                        List.of(
                                Map.of(
                                        "content",
                                        "body",
                                        "score",
                                        0.5,
                                        "title",
                                        "DocTitle",
                                        "chunk_id",
                                        "chunk-1",
                                        "knowledge_base_type",
                                        "faq")));
        List<KBSearchResult> hits = LakeSearchAdapter.parseResponse(resp, "src");
        assertThat(hits).hasSize(1);
        KBSearchResult hit = hits.get(0);
        assertThat(hit.documentName()).isEqualTo("DocTitle");
        assertThat(hit.subtitle()).isEmpty();
        assertThat(hit.fileId()).isEmpty();
        assertThat(hit.knowledgeBaseType()).isEmpty();
    }

    @Test
    void l30_lakeSearch_fileIdAndSubtitle_passthroughWhenPresent() {
        Map<String, Object> resp =
                Map.of(
                        "doc_list",
                        List.of(
                                Map.of(
                                        "content",
                                        "body",
                                        "score",
                                        0.5,
                                        "title",
                                        "DocTitle",
                                        "subtitle",
                                        "Sub",
                                        "file_id",
                                        "file-1")));
        List<KBSearchResult> hits = LakeSearchAdapter.parseResponse(resp, "src");
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).subtitle()).isEqualTo("Sub");
        assertThat(hits.get(0).fileId()).isEqualTo("file-1");
    }

    @Test
    void l35_topLevelInputsQuery_ignored_whenNoUserFieldsOrSession() {
        KnowledgeRetrievalEngine engine =
                new KnowledgeRetrievalEngine(
                        "k1",
                        Map.of(
                                "kbConfig",
                                Map.of(
                                        "connection",
                                        Map.of("connector_type", "FakeKB", "endpoint", "http://x"),
                                        "knowledge_bases",
                                        List.of(Map.of("external_id", "e1")),
                                        "retrieval_params",
                                        Map.of("topK", 3))));
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", "top-level-only");
        inputs.put("userFields", Map.of());
        assertThatThrownBy(() -> engine.invoke(inputs, null))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("Query must be a non-empty string");
    }

    @Test
    void l35_sessionQuery_winsOverTopLevelInputsQuery() {
        KBAdapterFactory.register("FakeKB", () -> (q, c, k, p) -> List.of());
        KnowledgeRetrievalEngine engine =
                new KnowledgeRetrievalEngine(
                        "k1",
                        Map.of(
                                "kbConfig",
                                Map.of(
                                        "connection",
                                        Map.of("connector_type", "FakeKB", "endpoint", "http://x"),
                                        "knowledge_bases",
                                        List.of(
                                                Map.of(
                                                        "external_id",
                                                        "e1",
                                                        "status",
                                                        "OPEN",
                                                        "knowledge_base_id",
                                                        "kb1")),
                                        "retrieval_params",
                                        Map.of("topK", 3))));
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("query"))).thenReturn("from-session");
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", "from-top-level");
        inputs.put("userFields", Map.of());
        Map<String, Object> out = engine.invoke(inputs, session);
        assertThat(out.get("query")).isEqualTo("from-session");
    }

    @Test
    void l35_userFieldsQuery_stillPreferred() {
        KBAdapterFactory.register("FakeKB", () -> (q, c, k, p) -> List.of());
        KnowledgeRetrievalEngine engine =
                new KnowledgeRetrievalEngine(
                        "k1",
                        Map.of(
                                "kbConfig",
                                Map.of(
                                        "connection",
                                        Map.of("connector_type", "FakeKB", "endpoint", "http://x"),
                                        "knowledge_bases",
                                        List.of(
                                                Map.of(
                                                        "external_id",
                                                        "e1",
                                                        "status",
                                                        "OPEN",
                                                        "knowledge_base_id",
                                                        "kb1")),
                                        "retrieval_params",
                                        Map.of("topK", 3))));
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("query"))).thenReturn("from-session");
        Map<String, Object> out =
                engine.invoke(Map.of("query", "from-top", "userFields", Map.of("query", "from-uf")), session);
        assertThat(out.get("query")).isEqualTo("from-uf");
    }

    @Test
    void l36_emptyKbBody_throwsParseError() {
        assertThatThrownBy(() -> KbHttp.parseResponseBody(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("empty or not valid JSON");
        assertThatThrownBy(() -> KbHttp.parseResponseBody(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("empty or not valid JSON");
        assertThatThrownBy(() -> KbHttp.parseResponseBody("   "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("empty or not valid JSON");
    }

    @Test
    void l36_objectKbBody_parses() {
        assertThat(KbHttp.parseResponseBody("{\"ok\":true}")).containsEntry("ok", Boolean.TRUE);
    }

    @Test
    void l37_multiAction_doesNotInheritPriorFields() {
        Map<String, Object> railsConfig =
                Map.of(
                        "rails",
                        Map.of(
                                "execution",
                                List.of(
                                        Map.of("action", "length_limit_validate"),
                                        Map.of("action", "number_range_validate"))),
                        "actions_config",
                        List.of(
                                Map.of(
                                        "action",
                                        "length_limit_validate",
                                        "action_extra_args",
                                        Map.of("name", 5)),
                                Map.of(
                                        "action",
                                        "number_range_validate",
                                        "action_extra_args",
                                        Map.of("age", List.of(0, 120)))));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("name", "abcdef");
        args.put("age", 30);
        Map<String, Object> out =
                RailsRegistry.executeRails(railsConfig, Map.of("arguments", args, "user_input", ""));
        assertThat(out).doesNotContainKey("name");
        assertThat(out.get("age")).isNull();
    }

    @Test
    void end_aliasTemplate_acceptedAtAssembleAndRender() {
        // Studio wider than oracle: template/response aliases OK; missing template does not throw.
        FlowEndConfig cfg =
                FlowEndConfig.fromNodeConfigs(
                        Map.of("template", "from-alias", "response", "from-response"), "end");
        assertThat(cfg.responseTemplate()).isEqualTo("from-alias");
        assertThat(FlowEndConfig.fromNodeConfigs(Map.of(), "end").responseTemplate()).isEmpty();

        FlowEndNode end =
                FlowEndNode.fromConfigs("end", Map.of("template", "Hi {{name}}!"));
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        end.invoke(
                                Map.of("userFields", Map.of("name", "Ada")),
                                mock(NodeSessionApi.class),
                                null);
        assertThat(out.get("answer")).isEqualTo("Hi Ada!");
    }

    @Test
    void end_missingTemplate_fallsBackToAnswerField() {
        FlowEndNode end = FlowEndNode.fromConfigs("end", Map.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        end.invoke(
                                Map.of("userFields", Map.of("answer", "field-answer")),
                                mock(NodeSessionApi.class),
                                null);
        assertThat(out.get("answer")).isEqualTo("field-answer");
    }

    @Test
    void l1_end_rendersOnlyResponseTemplate() {
        FlowEndNode end =
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "Hi {{name}}!"));
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        end.invoke(
                                Map.of("userFields", Map.of("name", "Ada")),
                                mock(NodeSessionApi.class),
                                null);
        assertThat(out.get("answer")).isEqualTo("Hi Ada!");
    }

    @Test
    void l1_end_noFieldFallbackWhenTemplatePresent() {
        // Template present but vars missing → render empty slots; must not fall back to answer field.
        FlowEndNode end =
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "tpl:{{missing}}"));
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        end.invoke(
                                Map.of("userFields", Map.of("answer", "field-answer")),
                                mock(NodeSessionApi.class),
                                null);
        assertThat(String.valueOf(out.get("answer"))).doesNotContain("field-answer");
    }

    @Test
    void l2_card_blankTemplate_throws() {
        assertThatThrownBy(() -> FlowCardConfig.fromNodeConfigs(Map.of("template", "")))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("Card template is required");
    }

    @Test
    void l2_card_nestedOnly_throws() {
        assertThatThrownBy(
                        () ->
                                FlowCardConfig.fromNodeConfigs(
                                        Map.of("card", Map.of("template", "nested"))))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("Card template is required");
    }

    @Test
    void l4_castToStrFalse_keepsNonStrAndThrowsOnFinalConcat() {
        DictStreamTransformConfig cfg =
                DictStreamTransformConfig.fromDict(
                        Map.of(
                                "frame_template",
                                Map.of("result", "{{value}}"),
                                "emit_final_concat_frame",
                                true,
                                "variables",
                                List.of(
                                        Map.of(
                                                "name",
                                                "value",
                                                "src_path",
                                                "input",
                                                "concat",
                                                true,
                                                "cast_to_str_for_concat",
                                                false))));
        DictStreamTransformer transformer = new DictStreamTransformer(cfg);
        assertThatThrownBy(
                        () ->
                                transformer.transform(
                                        List.of(Map.of("input", 1), Map.of("input", 2))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("can only concatenate str");
    }

    @Test
    void l4_castToStrTrue_joinsNonStrParts() {
        DictStreamTransformConfig cfg =
                DictStreamTransformConfig.fromDict(
                        Map.of(
                                "frame_template",
                                Map.of("result", "{{value}}"),
                                "emit_final_concat_frame",
                                true,
                                "variables",
                                List.of(
                                        Map.of(
                                                "name",
                                                "value",
                                                "src_path",
                                                "input",
                                                "concat",
                                                true,
                                                "cast_to_str_for_concat",
                                                true))));
        List<Map<String, Object>> out =
                new DictStreamTransformer(cfg)
                        .transform(List.of(Map.of("input", 1), Map.of("input", 2)));
        assertThat(out).isNotEmpty();
        assertThat(out.get(out.size() - 1).get("result")).isEqualTo("12");
    }

    @Test
    void l5_flowInput_illegalString_throws() {
        FlowInputEngine engine = new FlowInputEngine("fi", Map.of());
        assertThatThrownBy(() -> engine.invoke("{not-json", mock(NodeSessionApi.class)))
                .isInstanceOf(NodeExecutionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .cause()
                .hasMessageContaining("not a valid Python literal");
    }

    @Test
    void l5_flowInput_pythonDictString_coercesWithoutThrow() {
        FlowInputEngine engine = new FlowInputEngine("fi", Map.of());
        NodeSessionApi session = mock(NodeSessionApi.class);
        // Oracle ast.literal_eval: single-quoted dict with Python True.
        Map<String, Object> out = engine.invoke("{'ready': True}", session);
        assertThat(out).isNotNull();
    }

    @Test
    void l5_flowInput_pythonSingleQuoteDict_coerces() {
        FlowInputEngine engine = new FlowInputEngine("fi", Map.of());
        NodeSessionApi session = mock(NodeSessionApi.class);
        Map<String, Object> out = engine.invoke("{'a': 1}", session);
        assertThat(out).isNotNull();
    }

    @Test
    void l5_flowInput_jsonTrue_throwsLikeOracle() {
        FlowInputEngine engine = new FlowInputEngine("fi", Map.of());
        assertThatThrownBy(() -> engine.invoke("true", mock(NodeSessionApi.class)))
                .isInstanceOf(NodeExecutionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .cause()
                .hasMessageContaining("not a valid Python literal");
    }

    @Test
    void l6_end_stream_terminalFrames_fixedIndex01() {
        FlowEndNode end =
                FlowEndNode.fromConfigs(
                        "end", Map.of("responseTemplate", "Hello {{name}}!", "stream_output", true));
        List<Object> frames = new ArrayList<>();
        end.stream(Map.of("userFields", Map.of("name", "World")), mock(NodeSessionApi.class), null)
                .forEachRemaining(frames::add);
        List<Map<?, ?>> terminals = new ArrayList<>();
        for (Object f : frames) {
            if (f instanceof Map<?, ?> m) {
                Object type = m.get("type");
                if (StudioStreamFrames.MESSAGE_NODE_END.equals(type)
                        || StudioStreamFrames.WORKFLOW_END.equals(type)) {
                    terminals.add(m);
                }
            }
        }
        assertThat(terminals).hasSize(2);
        assertThat(terminals.get(0).get("type")).isEqualTo(StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(terminals.get(0).get("index")).isEqualTo(0);
        assertThat(terminals.get(1).get("type")).isEqualTo(StudioStreamFrames.WORKFLOW_END);
        assertThat(terminals.get(1).get("index")).isEqualTo(1);
        // Partial content may exist before terminals; indices of terminals stay fixed 0/1.
        long partials =
                frames.stream()
                        .filter(
                                f ->
                                        f instanceof Map<?, ?> m
                                                && StudioStreamFrames.PARTIAL_CONTENT.equals(
                                                        m.get("type")))
                        .count();
        assertThat(partials).isGreaterThan(0);
    }

    @Test
    void l12_missingUserFields_usesEmptyMapNotWholeInputs() {
        StudioEngineTestSupport.installLlm(
                new LlmChainEngine.ModelBridge() {
                    @Override
                    public AssistantMessage invoke(List<BaseMessage> messages) {
                        return new AssistantMessage("ok");
                    }

                    @Override
                    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                        return Collections.emptyIterator();
                    }
                });
        try {
            LlmChainEngine engine =
                    StudioEngineTestSupport.createLlmChain("llm", minimalLlmConf());
            // Flat inputs without userFields key: oracle uses {} → placeholder {{q}} unresolved.
            assertThatThrownBy(
                            () ->
                                    engine.invoke(
                                            Map.of("q", "hi"),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("Error parsing the placeholder `q`")
                    .hasMessageContaining("pythonErrorCode=100054");
        } finally {
            StudioEngineTestSupport.clear();
        }
    }

    @Test
    void l13_missingDeployMode_throws() {
        Map<String, Object> conf = minimalLlmConf();
        conf.remove("deployMode");
        assertThatThrownBy(() -> LlmChainConfig.from("llm", conf))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("deployMode required");
    }

    @Test
    void l13_missingResponseFormat_throws() {
        Map<String, Object> conf = minimalLlmConf();
        conf.remove("responseFormat");
        assertThatThrownBy(() -> LlmChainConfig.from("llm", conf))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("responseFormat required");
    }

    @Test
    void l15_usageFlatten_includesAllUsageMetadataFields() {
        UsageMetadata usage = new UsageMetadata();
        usage.setCode(0);
        usage.setErrMsg("ok");
        usage.setPrompt("p");
        usage.setTaskId("t");
        usage.setModelName("m");
        usage.setTotalLatency(1.5);
        usage.setFirstTokenTime("ft");
        usage.setRequestStartTime("rs");
        usage.setInputTokens(1);
        usage.setOutputTokens(2);
        usage.setTotalTokens(3);
        usage.setCacheTokens(4);
        StudioEngineTestSupport.installLlm(
                new LlmChainEngine.ModelBridge() {
                    @Override
                    public AssistantMessage invoke(List<BaseMessage> messages) {
                        AssistantMessage msg = new AssistantMessage("x");
                        msg.setUsageMetadata(usage);
                        return msg;
                    }

                    @Override
                    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                        return Collections.emptyIterator();
                    }
                });
        try {
            LlmChainEngine engine =
                    StudioEngineTestSupport.createLlmChain("llm", minimalLlmConf());
            Map<String, Object> out =
                    engine.invoke(
                            Map.of("userFields", Map.of("q", "hi")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(out)
                    .containsEntry("input_tokens", 1)
                    .containsEntry("output_tokens", 2)
                    .containsEntry("total_tokens", 3)
                    .containsEntry("cache_tokens", 4)
                    .containsEntry("err_msg", "ok")
                    .containsEntry("model_name", "m");
        } finally {
            StudioEngineTestSupport.clear();
        }
    }

    @Test
    void l16_renderPrompt_messageAndErrorCode() {
        StudioEngineTestSupport.installLlm(
                new LlmChainEngine.ModelBridge() {
                    @Override
                    public AssistantMessage invoke(List<BaseMessage> messages) {
                        return new AssistantMessage("x");
                    }

                    @Override
                    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                        return Collections.emptyIterator();
                    }
                });
        try {
            LlmChainEngine engine =
                    StudioEngineTestSupport.createLlmChain("llm", minimalLlmConf());
            assertThatThrownBy(
                            () ->
                                    engine.invoke(
                                            Map.of("userFields", Map.of()),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining(
                            "Missing or unexpected key-value pairs passed in as arguments")
                    .hasMessageContaining("root cause=Error parsing the placeholder `q`")
                    .hasMessageContaining("pythonErrorCode=100054");
        } finally {
            StudioEngineTestSupport.clear();
        }
    }

    @Test
    void l19_flowApi_genericFailure_includesCauseDetail() {
        FlowApiEngine engine =
                StudioEngineTestSupport.createFlowApi(
                        "plugin",
                        (apiId, inputs, headers) -> {
                            throw new IllegalStateException("upstream down");
                        });
        engine.init(Map.of());
        assertThatThrownBy(
                        () ->
                                engine.invoke(
                                        Map.of("userFields", Map.of()),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("cause: IllegalStateException: upstream down")
                .hasMessageContaining("pythonErrorCode=101745")
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void l17_flowApi_alwaysInjectsTraceHeaders_evenWhenBlank() {
        AtomicReference<Map<String, String>> captured = new AtomicReference<>();
        FlowApiEngine engine =
                StudioEngineTestSupport.createFlowApi(
                        "plugin",
                        (apiId, inputs, headers) -> {
                            captured.set(Map.copyOf(headers));
                            // Success envelope: oracle outputs.get("errCode", 101745) treats a
                            // missing key as a failure, so the bridge must answer errCode=0.
                            return Map.of("errCode", 0, "data", Map.of("ok", true));
                        });
        engine.init(Map.of());
        engine.invoke(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(captured.get())
                .containsEntry("x-request-id", "")
                .containsEntry("x-execution-id", "");
    }

    @Test
    void l17_flowApi_traceHeaders_fromSession() {
        AtomicReference<Map<String, String>> captured = new AtomicReference<>();
        FlowApiEngine engine =
                StudioEngineTestSupport.createFlowApi(
                        "plugin",
                        (apiId, inputs, headers) -> {
                            captured.set(Map.copyOf(headers));
                            // Success envelope: oracle outputs.get("errCode", 101745) treats a
                            // missing key as a failure, so the bridge must answer errCode=0.
                            return Map.of("errCode", 0, "data", Map.of("ok", true));
                        });
        engine.init(Map.of());
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("request_id"))).thenReturn("req-1");
        when(session.getGlobalState(eq("execution_id"))).thenReturn("exec-9");
        engine.invoke(Map.of("userFields", Map.of()), session, null);
        assertThat(captured.get())
                .containsEntry("x-request-id", "req-1")
                .containsEntry("x-execution-id", "exec-9");
    }

    private static Map<String, Object> minimalFlowAgentConf() {
        return Map.of(
                "strategy_name",
                "ReAct",
                "strategy_provider",
                "JiuWen",
                "max_iteration",
                5,
                "streaming",
                false,
                "system_prompt",
                "x",
                "llm_config",
                Map.of(
                        "model_name",
                        "m",
                        "model_provider",
                        "openai",
                        "api_key",
                        "k",
                        "api_base",
                        "http://localhost"));
    }

    private static FlowAgentEngine.ReactBridge flowAgentBridge(
            java.util.function.Function<Map<String, Object>, Map<String, Object>> invokeFn) {
        return new FlowAgentEngine.ReactBridge() {
            @Override
            public Map<String, Object> invoke(Map<String, Object> mappedInputs) {
                return invokeFn.apply(mappedInputs);
            }

            @Override
            public Iterator<Object> stream(Map<String, Object> mappedInputs) {
                return Collections.emptyIterator();
            }
        };
    }

    private static Map<String, Object> minimalLlmConf() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("model", Map.of("modelName", "m", "modelType", "openai"));
        conf.put("deployMode", "cloud");
        conf.put(
                "templateContent",
                List.of(Map.of("role", "user", "content", "hi {{q}}")));
        conf.put(
                "userFields",
                Map.of("outputs", List.of(Map.of("id", "answer", "type", "string"))));
        conf.put("responseFormat", Map.of("type", "text"));
        return conf;
    }
}
