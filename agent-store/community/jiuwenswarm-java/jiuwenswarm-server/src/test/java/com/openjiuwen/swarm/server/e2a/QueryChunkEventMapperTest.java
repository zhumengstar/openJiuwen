package com.openjiuwen.swarm.server.e2a;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.List;

class QueryChunkEventMapperTest {
    @Test
    void deliversPreparedFilesOnceAndKeepsThemInHistoryWithParentSessionUrls() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper(0, "", "session-parent");
        Map<String, Object> prepared = Map.of("success", true, "files", List.of(Map.of(
                "path", "/project/a b.html", "name", "a b.html", "size", 12, "mime_type", "text/html")));
        QueryChunk result = new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_result",
                "payload", Map.of("tool_result", Map.of("tool_name", "send_file_to_user",
                        "tool_call_id", "file-call", "raw_output", prepared))));
        var events = mapper.visibleEvents(result);
        assertThat(events).hasSize(2);
        assertThat(events.get(1)).containsEntry("event_type", "chat.file").containsEntry("tool_call_id", "file-call");
        Map<?, ?> file = (Map<?, ?>) ((List<?>) events.get(1).get("files")).getFirst();
        assertThat(file.get("download_url")).isEqualTo(
                "/file-api/download?session_id=session-parent&path=%2Fproject%2Fa+b.html");
        assertThat(mapper.visibleEvents(result)).isEmpty();
        assertThat(mapper.toolEvents()).hasSize(2);
        assertThat(mapper.toolEvents().get(1)).isEqualTo(events.get(1));
        QueryChunk encoded = new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_output",
                "payload", Map.of("tool_name", "send_file_to_user", "tool_call_id", "second-call",
                        "output", com.openjiuwen.swarm.common.Json.stringify(prepared))));
        assertThat(mapper.visibleEvents(encoded)).hasSize(2);
        QueryChunk failed = new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_output",
                "payload", Map.of("tool_name", "send_file_to_user", "tool_call_id", "failed-call",
                        "output", Map.of("success", false, "error", "missing"))));
        assertThat(mapper.visibleEvents(failed)).singleElement().satisfies(
                event -> assertThat(event).containsEntry("event_type", "chat.tool_result")
                        .containsEntry("success", false));
        assertThat(new QueryChunkEventMapper().visibleEvents(result)).hasSize(1);
    }

    @Test
    void unknownModelWindowDoesNotExposeCoresFallbackCapacity() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper(0, "unknown-model");
        assertThat(mapper.visibleEvent(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "context.usage",
                "payload", Map.of("tokens_used", 123, "context_max", 200000)))).orElseThrow())
                .containsEntry("tokens_used", 123).containsEntry("context_max", 0)
                .containsEntry("context_max_known", false).containsEntry("rate", 0D);
    }
    @Test
    void cancellationClosesOnlyUnfinishedCallsAndPersistsTheirResultOnce() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();
        mapper.visibleEvents(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_call",
                "payload", Map.of("id", "waiting", "name", "bash", "arguments", Map.of()))));
        assertThat(mapper.closePendingTools(true)).singleElement().satisfies(event ->
                assertThat(event).containsEntry("success", false).containsEntry("cancelled", true)
                        .containsEntry("tool_call_id", "waiting"));
        assertThat(mapper.closePendingTools(true)).isEmpty();
        assertThat(mapper.toolEvents()).hasSize(2);
    }

    @Test
    void mapsRailEventsWithoutDuplicatingCoreEventsOrLeakingToolText() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();
        for (String id : List.of("first", "second")) {
            Map<String, Object> call = Map.of("tool_call_id", id, "name", "read_file",
                    "arguments", Map.of("path", "a.txt"), "display_name", "Read a.txt");
            QueryChunk rail = new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "tool_call", "payload", Map.of("tool_call", call)));
            assertThat(mapper.visibleEvents(rail)).singleElement().satisfies(event ->
                    assertThat(event).containsEntry("tool_call_id", id));
            assertThat(mapper.visibleEvents(rail)).isEmpty();
            QueryChunk result = new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_result",
                    "payload", Map.of("tool_result", Map.of("tool_call_id", id, "tool_name", "read_file",
                            "raw_output", Map.of("success", false, "error", "missing"), "success", false))));
            assertThat(mapper.visibleEvents(result)).singleElement().satisfies(event ->
                    assertThat(event).containsEntry("success", false));
            assertThat(mapper.visibleEvents(result)).isEmpty();
        }
        assertThat(mapper.text()).isEmpty();
        assertThat(mapper.toolEvents()).hasSize(4);
        assertThat(mapper.visibleEvents(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_update",
                "payload", Map.of("tool_update", Map.of("tool_call_id", "first", "content", "progress"))))))
                .singleElement().satisfies(event -> assertThat(event).containsEntry("event_type", "chat.tool_update"));
    }

    @Test
    void mapsSupportedTextFormsAndSuppressesEmptyAndTerminalChunks() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();

        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_CHUNK, "a")).orElseThrow())
                .containsEntry("event_type", "chat.delta").containsEntry("content", "a");
        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("content", "b"))).orElseThrow())
                .containsEntry("content", "b");
        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("content", "")))).isEmpty();
        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_INTERRUPT, "hidden"))).isEmpty();
        assertThat(mapper.text()).isEqualTo("ab");
        assertThat(mapper.finalEvent(false)).containsEntry("content", "ab").containsEntry("is_complete", true);
        assertThat(mapper.errorEvent("BROKEN", "failed")).containsEntry("event_type", "chat.error")
                .containsEntry("code", "BROKEN");
    }

    @Test
    void mapsAgentCoreReasoningAndBuffersItSeparatelyFromAnswerText() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();

        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_output", "index", 1,
                "payload", Map.of("content", "hello", "result_type", "answer")))).orElseThrow())
                .containsEntry("content", "hello");
        assertThat(mapper.visibleEvent(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_reasoning", "payload", Map.of("content", "think ")))).orElseThrow())
                .containsEntry("event_type", "chat.reasoning").containsEntry("content", "think ")
                .containsKey("timestamp");
        assertThat(mapper.visibleEvent(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_reasoning", "payload", Map.of("output", "again")))).orElseThrow())
                .containsEntry("content", "again");
        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_usage", "payload", Map.of("output", "hidden"))))).isEmpty();
        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "answer", "payload", Map.of("output", "hello"))))).isEmpty();
        assertThat(mapper.text()).isEqualTo("hello");
        assertThat(mapper.reasoning()).isEqualTo("think again");
        assertThat(mapper.reasoningUpdatedAt()).isGreaterThan(1_000_000_000_000D);
        assertThat(mapper.finalEvent(false)).containsEntry("reasoning_content", "think again")
                .containsEntry("reasoning_updated_at", mapper.reasoningUpdatedAt());
    }

    @Test
    void extractsFallbackAnswerFromNestedOutput() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();

        assertThat(mapper.delta(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "answer", "payload", Map.of("output", Map.of("content", "fallback")))))
                .orElseThrow()).containsEntry("content", "fallback");
    }

    @Test
    void mapsProviderUsageAndFallsBackToMarkedLocalEstimate() {
        QueryChunkEventMapper providerMapper = new QueryChunkEventMapper(8192, "model-a");
        UsageMetadata usage = new UsageMetadata();
        usage.setInputTokens(1024);
        usage.setTotalTokens(1280);

        assertThat(providerMapper.visibleEvent(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_usage", "payload", Map.of("usage_metadata", usage)))).orElseThrow())
                .containsEntry("event_type", "context.usage")
                .containsEntry("tokens_used", 1024)
                .containsEntry("context_max", 8192)
                .containsEntry("estimated", false)
                .containsEntry("source", "provider");
        assertThat(providerMapper.fallbackUsageEvent()).isEmpty();

        QueryChunkEventMapper fallbackMapper = new QueryChunkEventMapper(4096, "model-b");
        fallbackMapper.setEstimatedTokens(256);
        assertThat(fallbackMapper.fallbackUsageEvent().orElseThrow())
                .containsEntry("tokens_used", 256)
                .containsEntry("context_max", 4096)
                .containsEntry("estimated", true)
                .containsEntry("source", "local_estimate");
        assertThat(fallbackMapper.fallbackUsageEvent()).isEmpty();
    }

    @Test
    void mapsAndBuffersToolCallsAndResultsInWireOrder() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();
        ToolCall call = ToolCall.builder().index(0).id("call-1").type("function")
                .name("read_file").arguments("{\"path\":\"README.md\"}").build();

        Map<String, Object> callEvent = mapper.visibleEvent(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_output", "index", 1, "payload", Map.of("tool_calls", List.of(call)))))
                .orElseThrow();
        assertThat(callEvent).containsEntry("event_type", "chat.tool_call")
                .containsEntry("tool_name", "read_file").containsEntry("tool_call_id", "call-1");
        @SuppressWarnings("unchecked")
        Map<String, Object> toolCall = (Map<String, Object>) callEvent.get("tool_call");
        assertThat(toolCall)
                .containsEntry("id", "call-1").containsEntry("name", "read_file")
                .containsEntry("arguments", "{\"path\":\"README.md\"}");

        Map<String, Object> resultEvent = mapper.visibleEvent(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "tool_output", "index", 1, "payload", Map.of(
                        "tool_name", "read_file", "tool_call_id", "call-1",
                        "content", Map.of("success", true, "data", "text")))))
                .orElseThrow();
        assertThat(resultEvent).containsEntry("event_type", "chat.tool_result")
                .containsEntry("tool_name", "read_file").containsEntry("tool_call_id", "call-1")
                .containsEntry("success", true);
        assertThat(mapper.toolEvents()).extracting(event -> event.get("event_type"))
                .containsExactly("chat.tool_call", "chat.tool_result");
    }

    @Test
    void mergesFragmentedToolArgumentsAndEmitsCallOnlyOnce() {
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();
        ToolCall first = ToolCall.builder().index(0).id("call-fragment").type("function")
                .name("echo").arguments("{\"text\":").build();
        ToolCall second = ToolCall.builder().index(0).arguments("\"hello\"}").build();

        assertThat(mapper.visibleEvents(chunk(first))).isEmpty();
        assertThat(mapper.visibleEvents(chunk(second))).singleElement()
                .satisfies(event -> assertThat(event).containsEntry("event_type", "chat.tool_call"));
        assertThat(mapper.visibleEvents(chunk(ToolCall.builder().index(0).id("call-fragment")
                .name("echo").arguments("{\"text\":\"hello\"}").build()))).isEmpty();
    }

    private static QueryChunk chunk(ToolCall call) {
        return new QueryChunk(QueryChunk.TYPE_CHUNK,
                Map.of("type", "llm_output", "payload", Map.of("tool_calls", List.of(call))));
    }
}
