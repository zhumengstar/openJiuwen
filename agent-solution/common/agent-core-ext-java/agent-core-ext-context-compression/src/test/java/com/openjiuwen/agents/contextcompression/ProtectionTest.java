/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.openjiuwen.core.context.schema.OffloadUserMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Verifies complete API rounds and exact identifier protection.
 *
 * @since 2026-10-15
 */
class ProtectionTest {
    @Test
    void protectsRelativePathsInOrdinaryTextWithoutExtractingUrlFragments() {
        IdentifierProtector.Selection selection = new IdentifierProtector().select(
                List.of(new UserMessage("Edit src/main/App.java and README.md; see https://example.test/a/b")), 300);
        assertThat(selection.selected()).containsExactly("README.md", "src/main/App.java", "https://example.test/a/b");
    }

    @Test
    void scansJsonPrefixAndTrailingTextWithoutLosingDecodedValues() {
        IdentifierProtector.Selection selection = new IdentifierProtector().select(
                List.of(new UserMessage(
                        "{\"doc_id\":\"custom-id\",\"path\":\"C:\\\\work\\\\file.java\"}\nArtifact: /tmp/report.csv")),
                300);
        assertThat(selection.selected()).containsExactly("/tmp/report.csv", "C:\\work\\file.java", "custom-id");
    }

    @Test
    void preservedBlockRemainsProtectableAcrossRepeatedCompactions() {
        var protector = new IdentifierProtector();
        var first = protector.select(
                List.of(new OffloadUserMessage("record", "fieldOnlyHandle", "in_memory"),
                        call("one", "{\"doc_id\":\"custom-anchor\",\"page_id\":\"p7\",\"path\":\"/tmp/a b.java\"}")),
                300);
        var summary = new UserMessage(protector.repair("facts", first).text());
        var second = protector.select(List.of(summary), 300);
        assertThat(second.selected()).containsExactlyElementsOf(first.selected());
        assertThat(second.selected()).doesNotContain("/preserved_identifiers", "/tmp/a");
    }
    @Test
    void preservesTypedOffloadTypeAndHandleAsOneHighestPriorityEntry() {
        var message = new OffloadUserMessage("historical record /tmp/file.java", "fieldOnlyHandle", "in_memory");
        var protector = new IdentifierProtector();
        var selection = protector.select(List.of(message), 1);
        assertThat(selection.selected()).hasSize(1);
        assertThat(selection.selected().get(0)).contains("fieldOnlyHandle", "in_memory");
        assertThat(protector.repair("facts", selection).text()).contains("fieldOnlyHandle", "in_memory");
        message.setContent("[[OFFLOAD: handle=fieldOnlyHandle, type=in_memory, path=/tmp/file.java]]");
        assertThat(protector.select(List.of(message), 300).selected()).containsExactly(message.getContentAsString());
    }
    @Test
    void keepsParallelResultsAndIncompleteSuffixInOriginalOrder() {
        var assistant = call("one", "{}");
        assistant.setToolCalls(List.of(new ToolCall("one", "function", "read", "{}", null),
                new ToolCall("two", "function", "read", "{}", null)));
        List<BaseMessage> messages = List.of(new UserMessage("old"), new AssistantMessage("done"),
                new UserMessage("new"), assistant, new ToolMessage("two first", "two"),
                new ToolMessage("one second", "one"), call("unfinished", "{}"));
        var result = new ApiRoundPartitioner().partition(messages, 2);
        assertThat(result.middleGroups()).containsExactly(messages.subList(0, 2));
        assertThat(result.protectedTail()).containsExactlyElementsOf(messages.subList(2, 7));
    }

    @Test
    void tailTargetCountsMessagesRatherThanTheirTokenSize() {
        List<BaseMessage> history = List.of(new UserMessage("old"), new AssistantMessage("old answer"),
                new UserMessage("middle"), new AssistantMessage("middle answer"), new UserMessage("latest"),
                new AssistantMessage("x".repeat(10000)));
        ApiRoundPartitioner.Partition partition = new ApiRoundPartitioner().partition(history, 3);
        assertThat(partition.middleGroups()).containsExactly(history.subList(0, 2));
        assertThat(partition.protectedTail()).containsExactlyElementsOf(history.subList(2, 6));
    }

    @Test
    void decodesWindowsPathsWithoutInventingEscapeOrUrlIdentifiers() {
        var protector = new IdentifierProtector();
        var result = protector.select(
                List.of(call("x", "{\"path\":\"C:\\\\work\\\\file.java\"," + "\"url\":\"https://example.test/a/b\"}")),
                300);
        assertThat(result.selected()).containsExactly("C:\\work\\file.java", "https://example.test/a/b");
    }

    @Test
    void scansLongUnterminatedHandleTextWithoutCatastrophicBacktracking() {
        org.junit.jupiter.api.Assertions.assertTimeout(java.time.Duration.ofSeconds(3), () -> {
            var result = new IdentifierProtector()
                    .select(List.of(new UserMessage("[[OFFLOAD:".repeat(20000) + " /tmp/valid.java")), 300);
            assertThat(result.selected()).contains("/tmp/valid.java");
        });
    }
    @Test
    void coversConsecutiveUsersAndProtectsLatestRoundAndSuffix() {
        var call = call("one", "{\"path\":\"/tmp/only-in-arguments.java\"}");
        var result = new ToolMessage("done", "one");
        List<BaseMessage> history = List.of(new SystemMessage("sys"), new UserMessage("first"),
                new UserMessage("second"), new AssistantMessage("answer"), new UserMessage("latest"), call, result,
                new UserMessage("pending"));
        var partition = new ApiRoundPartitioner().partition(history, 2);
        assertThat(partition.systemPrefix()).containsExactly(history.get(0));
        assertThat(partition.middleGroups()).containsExactly(history.subList(1, 4));
        assertThat(partition.protectedTail()).containsExactlyElementsOf(history.subList(4, 8));
    }

    @Test
    void includesCrossingMessageTargetWholeGroupAndRefusesUnsafeSequences() {
        List<BaseMessage> history = List.of(new UserMessage("old"), new AssistantMessage("a"),
                new UserMessage("middle"), new AssistantMessage("b"), new UserMessage("new"),
                new AssistantMessage("c"));
        var result = new ApiRoundPartitioner().partition(history, 3);
        assertThat(result.middleGroups()).containsExactly(history.subList(0, 2));
        assertThat(result.protectedTail()).containsExactlyElementsOf(history.subList(2, 6));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ApiRoundPartitioner().partition(List.of(call("x", "{}"), new UserMessage("interrupted")), 1));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ApiRoundPartitioner().partition(List.of(new ToolMessage("orphan", "unknown")), 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiRoundPartitioner()
                .partition(List.of(new UserMessage("a"), new SystemMessage("middle")), 1));
    }

    @Test
    void selectsAndAuditsOnePrioritizedSetIncludingArguments() {
        String offload = "[[OFFLOAD: handle=abc, type=text]]";
        var identifiers = new IdentifierProtector();
        var selection = identifiers.select(List.of(
                new UserMessage("https://example.test/a doc_abc page_xyz " + offload + " /tmp/z.java /tmp/a.java"),
                call("x", "{\"doc_id\":\"custom-anchor\",\"path\":\"C:\\\\work\\\\a.java\"}")), 3);
        assertThat(selection.selected()).containsExactly(offload, "/tmp/a.java", "/tmp/z.java");
        assertThat(selection.truncatedCount()).isGreaterThan(0);
        var repaired = identifiers.repair("facts", selection);
        assertThat(repaired.text()).contains(offload, "/tmp/a.java", "/tmp/z.java")
                .doesNotContain("https://example.test/a", "custom-anchor");
        assertThat(repaired.repairedCount()).isEqualTo(3);
        var all = identifiers
                .select(List.of(call("x", "{\"doc_id\":\"custom-anchor\",\"path\":\"C:\\\\work\\\\a.java\"}")), 300);
        assertThat(all.selected()).contains("custom-anchor", "C:\\work\\a.java");
    }

    @Test
    void zeroKeepStillProtectsUnfinishedToolSuffix() {
        List<BaseMessage> messages = List.of(new UserMessage("old"), new AssistantMessage("done"),
                new UserMessage("pending"), call("unfinished", "{}"));
        ApiRoundPartitioner.Partition result = new ApiRoundPartitioner().partition(messages, 0);
        assertThat(result.middleGroups()).containsExactly(messages.subList(0, 2));
        assertThat(result.protectedTail()).containsExactlyElementsOf(messages.subList(2, 4));
        assertThat(new ApiRoundPartitioner().partition(messages.subList(0, 2), 0).protectedTail()).isEmpty();
    }

    private static AssistantMessage call(String id, String arguments) {
        var result = new AssistantMessage("");
        result.setToolCalls(List.of(new ToolCall(id, "function", "read", arguments, null)));
        return result;
    }
}
