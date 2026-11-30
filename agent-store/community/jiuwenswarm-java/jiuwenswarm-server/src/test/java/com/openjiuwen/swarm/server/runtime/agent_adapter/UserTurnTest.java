/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.SkillsUseResult;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.StatuslinePromptResult;
import com.openjiuwen.swarm.server.runtime.agent_adapter.UserTurn.UserTurnRec;

/**
 * Compatibility tests for {@link UserTurn}, mirroring Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/user_turn.py}.
 */
class UserTurnTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void teamUserTurnKeyMatchesPython() {
            assertThat(UserTurn.TEAM_USER_TURN_KEY).isEqualTo("_user_turn");
        }

        @Test
        void systemChannelsContainsCronAndHeartbeat() {
            assertThat(UserTurn.SYSTEM_CHANNELS).containsExactlyInAnyOrder("cron", "heartbeat");
        }

        @Test
        void asiaShanghaiIsShanghai() {
            assertThat(UserTurn.ASIA_SHANGHAI.getId()).isEqualTo("Asia/Shanghai");
        }
    }

    @Nested
    @DisplayName("UserTurnRec record")
    class Record {

        @Test
        void nullCollectionsBecomeEmpty() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null, null);
            assertThat(t.files()).isEmpty();
            assertThat(t.trustedDirs()).isEmpty();
            assertThat(t.skills()).isEmpty();
            assertThat(t.metadata()).isEmpty();
        }

        @Test
        void withTextReplacesOnlyText() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en",
                    Map.of("a", 1), List.of("/d"), List.of("Read"),
                    Map.of("k", "v"));
            UserTurnRec t2 = t.withText("hello");
            assertThat(t2.text()).isEqualTo("hello");
            assertThat(t2.channel()).isEqualTo("web");
            assertThat(t2.files()).containsEntry("a", 1);
        }

        @Test
        void collectionsAreImmutable() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en",
                    null, null, null, null);
            assertThatThrownBy(() -> t.files().put("x", 1))
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        void isSystemTrueForCron() {
            UserTurnRec t = new UserTurnRec("hi", "cron", "en", null, null, null, null);
            assertThat(t.isSystem()).isTrue();
        }

        @Test
        void isSystemTrueForHeartbeat() {
            UserTurnRec t = new UserTurnRec("hi", "heartbeat", "en", null, null, null, null);
            assertThat(t.isSystem()).isTrue();
        }

        @Test
        void isSystemFalseForWeb() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null, null);
            assertThat(t.isSystem()).isFalse();
        }
    }

    @Nested
    @DisplayName("buildEnvelope")
    class Envelope {

        @Test
        void systemChannelOmitsUserFiles() {
            UserTurnRec t = new UserTurnRec("hi", "cron", "en",
                    Map.of("u", 1), List.of(), List.of(), Map.of());
            Map<String, Object> env = UserTurn.buildEnvelope(t, "hi");
            assertThat(env.get("source")).isEqualTo("system");
            assertThat(env.get("type")).isEqualTo("cron");
            assertThat(env).doesNotContainKey("files_updated_by_user");
        }

        @Test
        void userChannelIncludesFilesJson() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en",
                    Map.of("uploaded_documents", List.of("a.pdf")), List.of(), List.of(), Map.of());
            Map<String, Object> env = UserTurn.buildEnvelope(t, "hi");
            assertThat(env.get("source")).isEqualTo("web");
            assertThat(env.get("type")).isEqualTo("user input");
            String filesJson = (String) env.get("files_updated_by_user");
            assertThat(filesJson).contains("a.pdf");
        }

        @Test
        void timezoneIsAsiaShanghai() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null, null);
            Map<String, Object> env = UserTurn.buildEnvelope(t, "hi");
            assertThat(env.get("timezone")).isEqualTo("Asia/Shanghai");
        }

        @Test
        void trustedDirsSerializedAsJson() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null,
                    List.of("/d1", "/d2"), List.of(), Map.of());
            Map<String, Object> env = UserTurn.buildEnvelope(t, "hi");
            String dirs = (String) env.get("trusted_dirs");
            assertThat(dirs).contains("/d1").contains("/d2");
        }

        @Test
        void skillsToUseFromExplicitList() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null,
                    List.of("Read", "Grep"), Map.of());
            Map<String, Object> env = UserTurn.buildEnvelope(t, "hi");
            assertThat(env).containsEntry("skills_to_use", List.of("Read", "Grep"));
        }
    }

    @Nested
    @DisplayName("senderFields")
    class SenderFields {

        @Test
        void emptyMetadataReturnsEmpty() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null, null);
            assertThat(UserTurn.senderFields(t)).isEmpty();
        }

        @Test
        void chatTypeFromMetadata() {
            UserTurnRec t = new UserTurnRec("hi", "feishu", "en", null, null, null,
                    Map.of("chat_type", "group"));
            Map<String, String> f = UserTurn.senderFields(t);
            assertThat(f).containsEntry("chat_type", "group");
        }

        @Test
        void chatTypeFallsBackToImChatType() {
            UserTurnRec t = new UserTurnRec("hi", "feishu", "en", null, null, null,
                    Map.of("im_chat_type", "dm"));
            Map<String, String> f = UserTurn.senderFields(t);
            assertThat(f).containsEntry("chat_type", "dm");
        }

        @Test
        void senderNameAppears() {
            UserTurnRec t = new UserTurnRec("hi", "feishu", "en", null, null, null,
                    Map.of("sender_name", "Alice"));
            Map<String, String> f = UserTurn.senderFields(t);
            assertThat(f).containsEntry("sender", "Alice");
        }

        @Test
        void blankSenderIgnored() {
            UserTurnRec t = new UserTurnRec("hi", "feishu", "en", null, null, null,
                    Map.of("sender_name", "   "));
            assertThat(UserTurn.senderFields(t)).doesNotContainKey("sender");
        }
    }

    @Nested
    @DisplayName("interactionPrefix")
    class InteractionPrefix {

        @Test
        void emptyMetadataReturnsEmpty() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null, null);
            assertThat(UserTurn.interactionPrefix(t)).isEmpty();
        }

        @Test
        void nonEmptyContextBecomesBlock() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null,
                    Map.of("interaction_context", "ctx"));
            assertThat(UserTurn.interactionPrefix(t)).isEqualTo("\nctx\n\n");
        }

        @Test
        void blankContextReturnsEmpty() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null,
                    Map.of("interaction_context", "   "));
            assertThat(UserTurn.interactionPrefix(t)).isEmpty();
        }
    }

    @Nested
    @DisplayName("leadIn")
    class LeadIn {

        @Test
        void englishGeneric() {
            assertThat(UserTurn.leadIn("web", "en"))
                    .isEqualTo("You receive a new message:\n");
        }

        @Test
        void englishCron() {
            assertThat(UserTurn.leadIn("cron", "en"))
                    .startsWith("You receive a new message. For query tasks");
        }

        @Test
        void chineseGeneric() {
            assertThat(UserTurn.leadIn("web", "zh"))
                    .isEqualTo("你收到一条消息：\n");
        }

        @Test
        void chineseCron() {
            assertThat(UserTurn.leadIn("cron", "zh"))
                    .startsWith("你收到一条消息，对于查询类任务");
        }

        @Test
        void unknownLanguageFallsBackToEnglish() {
            assertThat(UserTurn.leadIn("web", "fr"))
                    .isEqualTo("You receive a new message:\n");
        }
    }

    @Nested
    @DisplayName("resolveSkills")
    class ResolveSkills {

        @Test
        void explicitListWinsOverText() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null,
                    List.of("Read"), Map.of());
            assertThat(UserTurn.resolveSkills(t, "/skills use Grep")).containsExactly("Read");
        }

        @Test
        void nonStringContentReturnsEmpty() {
            UserTurnRec t = new UserTurnRec(42, "web", "en", null, null, List.of(), Map.of());
            assertThat(UserTurn.resolveSkills(t, 42)).isEmpty();
        }

        @Test
        void emptyListsReturnsEmpty() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null, null);
            assertThat(UserTurn.resolveSkills(t, "/skills use Read")).isEmpty();
        }
    }

    @Nested
    @DisplayName("slash parsers")
    class SlashParsers {

        @Test
        void skillsSlashParsesPythonCommaSyntax() {
            SkillsUseResult r = UserTurn.parseSkillsUseSlash("/skills use Read, inspect this");
            assertThat(r.skillList()).containsExactly("Read");
            assertThat(r.remainingQuery()).isEqualTo("inspect this");
        }

        @Test
        void statuslineSlashReturnsNullDispatch() {
            StatuslinePromptResult r = UserTurn.parseStatuslinePromptCommand("foo");
            assertThat(r.dispatchPrompt()).isEmpty();
            assertThat(r.description()).isEqualTo("foo");
        }

        @Test
        void incompleteSkillsCommandIsNotRewritten() {
            assertThat(UserTurn.parseSkillsUseSlash("").skillList()).isEmpty();
        }
    }

    @Nested
    @DisplayName("render")
    class Render {

        @Test
        void renderProducesPythonCompatibleEnvelope() {
            UserTurnRec t = new UserTurnRec("hi", "web", "en", null, null, null, null);
            assertThat(UserTurn.render(t).toString())
                    .startsWith("You receive a new message:\n{")
                    .contains("\"source\":\"web\"")
                    .contains("\"content\":\"hi\"")
                    .contains("\"timezone\":\"Asia/Shanghai\"");
        }
    }
}
