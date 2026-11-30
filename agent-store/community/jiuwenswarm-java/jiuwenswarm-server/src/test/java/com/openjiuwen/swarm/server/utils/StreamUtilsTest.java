/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Behavioural parity tests for {@link StreamUtils}.
 */
class StreamUtilsTest {

    @Test
    @DisplayName("parseStreamChunk: null → null")
    void nullChunk() {
        assertThat(StreamUtils.parseStreamChunk(null, false)).isNull();
    }

    @Test
    @DisplayName("parseStreamChunk: dict with event_type → passthrough")
    void dictWithEventType() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("event_type", "chat.delta");
        in.put("content", "hi");
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, false);
        assertThat(out).containsEntry("event_type", "chat.delta");
        assertThat(out).containsEntry("content", "hi");
    }

    @Test
    @DisplayName("parseStreamChunk: dict with type=tool_call → tool.use")
    void dictToolCall() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("type", "tool_call");
        in.put("name", "x");
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, false);
        assertThat(out).containsEntry("event_type", "tool.use");
        assertThat(out).containsEntry("name", "x");
    }

    @Test
    @DisplayName("parseStreamChunk: dict with type=tool_result → tool.result")
    void dictToolResult() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("type", "tool_result");
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, false);
        assertThat(out).containsEntry("event_type", "tool.result");
    }

    @Test
    @DisplayName("parseStreamChunk: dict with content → chat.delta when not streamed yet")
    void dictContentDelta() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("content", "hello");
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, false);
        assertThat(out).containsEntry("event_type", "chat.delta");
        assertThat(out).containsEntry("content", "hello");
    }

    @Test
    @DisplayName("parseStreamChunk: dict with content + streamed → chat.final")
    void dictContentFinal() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("content", "hello");
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, true);
        assertThat(out).containsEntry("event_type", "chat.final");
    }

    @Test
    @DisplayName("parseStreamChunk: empty content → null")
    void dictEmptyContent() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("content", "");
        assertThat(StreamUtils.parseStreamChunk(in, false)).isNull();
        in.put("content", "   ");
        assertThat(StreamUtils.parseStreamChunk(in, false)).isNull();
    }

    @Test
    @DisplayName("parseStreamChunk: output with result_type=error → chat.error")
    void dictErrorOutput() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("output", "boom");
        in.put("result_type", "error");
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, false);
        assertThat(out).containsEntry("event_type", "chat.error");
        assertThat(out).containsEntry("error", "boom");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with llm_output → chat.delta")
    void typedLlmOutput() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "llm_output";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("content", "abc");
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.delta");
        assertThat(out).containsEntry("content", "abc");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with answer and not streamed → chat.final")
    void typedAnswerFinal() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "answer";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("output", Map.of("output", "done"));
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.final");
        assertThat(out).containsEntry("content", "done");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with answer and streamed + chunked → chat.delta")
    void typedAnswerDelta() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "answer";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("output", Map.of("output", "done", "chunked", true));
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, true);
        assertThat(out).containsEntry("event_type", "chat.delta");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with answer + result_type=error → chat.error")
    void typedAnswerError() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "answer";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("output", "boom", "result_type", "error");
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.error");
        assertThat(out).containsEntry("error", "boom");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with tool_call → chat.tool_call")
    void typedToolCall() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "tool_call";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("tool_call", Map.of("name", "x"));
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.tool_call");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with tool_result → chat.tool_result with tool_name")
    void typedToolResult() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "tool_result";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("tool_result", Map.of(
                        "name", "x", "tool_call_id", "call-1", "result", "ok"));
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.tool_result");
        assertThat(out).containsEntry("tool_name", "x");
        assertThat(out).containsEntry("tool_call_id", "call-1");
        assertThat(out).containsEntry("result", "ok");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with error → chat.error")
    void typedError() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "error";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("error", "boom");
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.error");
        assertThat(out).containsEntry("error", "boom");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with thinking → chat.processing_status")
    void typedThinking() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "thinking";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of();
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.processing_status");
        assertThat(out).containsEntry("is_processing", true);
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with todo.updated → todo.updated")
    void typedTodoUpdated() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "todo.updated";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("todos", List.of("a", "b"));
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "todo.updated");
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with context.usage → context.usage")
    void typedContextUsage() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "context.usage";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("rate", 0.5, "context_max", 8000, "tokens_used", 1234);
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "context.usage");
        assertThat(out).containsEntry("tokens_used", 1234);
    }

    @Test
    @DisplayName("parseStreamChunk: TypedChunk with chat.ask_user_question → preserves payload")
    void typedAskUser() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "chat.ask_user_question";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("questions", List.of("q1"));
                return p;
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.ask_user_question");
        assertThat(out).containsKey("questions");
    }

    @Test
    @DisplayName("parseStreamChunk: dict with type and unknown value → uses type as event_type")
    void dictUnknownType() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("type", "custom.event");
        in.put("foo", "bar");
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, false);
        assertThat(out).containsEntry("event_type", "custom.event");
        assertThat(out).containsEntry("foo", "bar");
    }

    @Test
    @DisplayName("parseStreamChunk: empty dict → returns the empty dict")
    void emptyDict() {
        Map<String, Object> in = new LinkedHashMap<>();
        Map<String, Object> out = StreamUtils.parseStreamChunk(in, false);
        assertThat(out).isNotNull();
        assertThat(out).isEmpty();
    }

    @Test
    @DisplayName("parseStreamChunk: unknown object → chat.delta with toString")
    void unknownObject() {
        Object chunk = new Object() {
            @Override
            public String toString() {
                return "raw";
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.delta");
        assertThat(out).containsEntry("content", "raw");
    }

    @Test
    @DisplayName("parseAskUserQuestionPayload: copies payload, promotes _evolution_meta")
    void askUserEvolution() {
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("x", 1);
        payload.put("_evolution_meta", legacy);
        payload.put("question", "what?");
        Map<String, Object> out = StreamUtils.parseAskUserQuestionPayload(payload);
        assertThat(out).containsEntry("event_type", "chat.ask_user_question");
        assertThat(out).containsEntry("question", "what?");
        assertThat(out).containsKey("evolution_meta");
        assertThat(out).doesNotContainKey("_evolution_meta");
    }

    @Test
    @DisplayName("parseAskUserQuestionPayload: null payload → empty payload, no exception")
    void askUserNull() {
        Map<String, Object> out = StreamUtils.parseAskUserQuestionPayload(null);
        assertThat(out).containsEntry("event_type", "chat.ask_user_question");
    }

    @Test
    @DisplayName("parseStreamChunk: chat.retract preserves the payload dict")
    void typedChatRetract() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "chat.retract";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                return Map.of("reason", "undo");
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "chat.retract");
        assertThat(out).containsEntry("reason", "undo");
    }

    @Test
    @DisplayName("parseStreamChunk: __interaction__ → parseInteractionPayload shape")
    void typedInteraction() {
        Object chunk = new Object() {
            @SuppressWarnings("unused")
            public String getType() {
                return "__interaction__";
            }

            @SuppressWarnings("unused")
            public Map<String, Object> getPayload() {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("interaction_type", "activate_confirm");
                p.put("interaction_id", "iid-1");
                p.put("extension_name", "ext");
                return p;
            }
        };
        Map<String, Object> out = StreamUtils.parseStreamChunk(chunk, false);
        assertThat(out).containsEntry("event_type", "harness.activate_interaction");
        assertThat(out).containsEntry("interaction_type", "activate_confirm");
    }
}
