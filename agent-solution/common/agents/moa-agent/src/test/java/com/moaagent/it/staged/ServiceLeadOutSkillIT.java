/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.leadout.ServiceLeadOutContext;
import com.moaagent.agent.leadout.skill.LeadOutModelContext;
import com.moaagent.agent.leadout.skill.SkillServiceLeadOutResolver;
import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;

/**
 * ServiceLeadOutSkillIT
 *
 * @since 2026-10-06
 */
class ServiceLeadOutSkillIT {
    @TempDir
    Path temporary;

    @Test
    void initializesLeadOutSessionWithCheckpointInputs() throws Exception {
        ScriptedModelFactory.ensureRegistered();
        ScriptedModelFactory.reset(ScriptedModelFactory.text("no suggestions"));
        var observedInputs = new ArrayList<Object>();
        Checkpointer previous = CheckpointerFactory.getCheckpointer();
        CheckpointerFactory.setDefaultCheckpointer(new Checkpointer() {
            @Override
            public void preAgentExecute(BaseSession session, Object inputs) {
                if (inputs != null) {
                    observedInputs.add(inputs);
                }
            }
        });
        try (var resolver = resolver(context -> Map.of(), Duration.ofSeconds(15))) {
            resolver.resolve(context());
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(previous);
        }
        assertThat(observedInputs).anySatisfy(value -> assertThat(value)
                .isInstanceOf(Map.class)
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsKeys("query", "conversation_id"));
    }

    @Test
    void readsAnotherSkillAndSubmitsWithoutBusinessToolsOrExtraModelTurn() throws Exception {
        ScriptedModelFactory.ensureRegistered();
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("read", "read_file", "{\"file_path\":\"details/SKILL.md\"}"),
                ScriptedModelFactory.toolCall("submit", "submit_lead_out", Json.write(Map.of("items", List.of(
                        Map.of("capabilityId", "cap.next", "hint", "可以查看后续服务"))))));
        try (var resolver = resolver(context -> Map.of(), Duration.ofSeconds(15))) {
            var result = resolver.resolve(context()).orElseThrow();
            assertThat(result.items()).hasSize(1);
            assertThat(result.source()).isEqualTo("SKILL");
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
            assertThat(String.join("\n", ScriptedModelFactory.prompts())).contains("DETAIL_RULE")
                    .doesNotContain("secret-token");
        }
    }

    @Test
    void plainTextIsNotAcceptedAsSuggestions() throws Exception {
        ScriptedModelFactory.ensureRegistered();
        ScriptedModelFactory.reset(ScriptedModelFactory.text("internal reasoning must not be published"));
        try (var resolver = resolver(context -> Map.of(), Duration.ofSeconds(15))) {
            assertThat(resolver.resolve(context())).isEmpty();
        }
    }

    @Test
    void timedOutWorkCannotPublishLateResults() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        try (var resolver = resolver(context -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException exception) {
                interrupted.countDown();
                throw new IllegalStateException("cancelled", exception);
            }
            return Map.of();
        }, Duration.ofMillis(200))) {
            assertThat(resolver.resolve(context())).isEmpty();
            assertThat(entered.getCount()).isZero();
            assertThat(interrupted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
    }

    private SkillServiceLeadOutResolver resolver(
            com.moaagent.agent.leadout.ServiceLeadOutContextContributor contributor,
                    Duration timeout) throws Exception {
        for (String name : List.of("entry", "details")) {
            Files.createDirectories(temporary.resolve(name));
            Files.writeString(temporary.resolve(name + "/SKILL.md"),
                    "---\nname: " + name + "\ndescription: test\n---\n"
                            + ("entry".equals(name) ? "Read details/SKILL.md" : "DETAIL_RULE"));
        }
        var model = new Model(ModelClientConfig.builder().clientProvider(ScriptedModelFactory.PROVIDER)
                .apiKey("test").apiBase("http://unused").build(),
                ModelRequestConfig.builder().modelName("test").build());
        return new SkillServiceLeadOutResolver(model, new SkillAssets(temporary.toString(), "entry"),
                new LeadOutModelContext(List.of("userAgent"), List.of(), contributor, 64000),
                new SkillServiceLeadOutResolver.Settings("lead-out-test", temporary.resolve("work").toString(),
                        4, timeout, 1));
    }

    private static ServiceLeadOutContext context() {
        var card = new CandidateCard("cap.next", "后续服务", "说明", List.of(), List.of(), "test", "test",
                CandidateCard.Risk.LOW, null, CandidateCard.Kind.AGENT);
        return new ServiceLeadOutContext("conversation", "办理业务", "task", "业务", "cap.done", "业务", "{}",
                List.of(), List.of(), List.of(card), Map.of("userAgent", "mobile", "token", "secret-token"), "", "moa");
    }
}
