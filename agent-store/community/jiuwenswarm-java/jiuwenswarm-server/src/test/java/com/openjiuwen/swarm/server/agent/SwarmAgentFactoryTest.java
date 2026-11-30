package com.openjiuwen.swarm.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.harness.rails.security.SecurityRail;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.rails.SysOperationRail;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.server.agent.prompt.ResponsePromptRail;
import com.openjiuwen.swarm.server.agent.prompt.RuntimePromptRail;
import com.openjiuwen.swarm.server.agent.prompt.SwarmPromptTemplates;
import com.openjiuwen.swarm.agents.harness.common.rails.JiuSwarmStreamEventRail;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SwarmAgentFactoryTest {
    @TempDir
    Path temporaryDirectory;

    @ParameterizedTest
    @CsvSource({"openai, false", "AscendAffinity, true", "ascend_affinity, true"})
    void preservesAffinitySelectionThroughCoreFactory(String provider, boolean enabled) {
        ResolvedLlmConfig config = ResolvedLlmConfig.builder()
                .provider(provider).apiKey("fixture-key").apiBase("http://127.0.0.1")
                .modelName("fixture-model").timeout(Duration.ofSeconds(5)).build();
        var agent = SwarmAgentFactory.build(config);
        assertThat(agent.getConfig().isEnableKvCacheAffinity()).isEqualTo(enabled);
    }

    private Path originalHome;

    @BeforeEach
    void isolateConfigHome() throws Exception {
        originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory.resolve("home"), false);
        Files.createDirectories(Paths.getConfigDir());
        Files.createDirectories(Paths.getAgentWorkspaceDir());
        Config.setConfig(Map.of("kv_cache_affinity_config",
                Map.of("enable_kv_cache_affinity", true, "enable_kv_cache_release", false)));
    }

    @AfterEach
    void restoreHome() {
        Paths.setUserHome(originalHome, false);
    }

    @Test
    void buildsDefaultAndExplicitDeepAgentsWithTaskLoopOptions() {
        ResolvedLlmConfig config = ResolvedLlmConfig.builder()
                .provider("openai").apiKey("test-key").apiBase("http://127.0.0.1")
                .modelName("test-model").sslVerify(false).systemPrompt("system")
                .temperature(0.2).topP(0.9).timeout(Duration.ofSeconds(5))
                .contextWindowLimit(4096).maxIterations(3).build();

        var defaultAgent = SwarmAgentFactory.build(config);
        assertThat(defaultAgent.getConfig().isEnableTaskLoop()).isTrue();
        assertThat(defaultAgent.getConfig().getSystemPrompt())
                .isEqualTo(SwarmPromptTemplates.identityAndTaskExecution())
                .contains("# 身份", "# 任务执行策略");
        assertThat(defaultAgent.getConfig().getRails()).anyMatch(RuntimePromptRail.class::isInstance)
                .anyMatch(ResponsePromptRail.class::isInstance)
                .anyMatch(JiuSwarmStreamEventRail.class::isInstance)
                .anyMatch(SysOperationRail.class::isInstance)
                .anyMatch(SkillUseRail.class::isInstance)
                .anyMatch(SecurityRail.class::isInstance)
                .anyMatch(SwarmPermissionRail.class::isInstance);
        Set<String> toolNames = defaultAgent.getConfig().getTools().stream()
                .map(tool -> ((com.openjiuwen.core.foundation.tool.Tool) tool).getCard().getName())
                .collect(Collectors.toSet());
        assertThat(toolNames).contains("echo", "list_files", "read_file", "write_file",
                "web_fetch_webpage", "web_free_search", "todo_create", "todo_list", "todo_get", "todo_modify",
                "memory_search", "memory_get", "write_memory", "edit_memory", "read_memory",
                "run_external_script");
        assertThat(defaultAgent.getConfig().getModel()).isInstanceOf(com.openjiuwen.core.foundation.llm.Model.class);
        com.openjiuwen.core.foundation.llm.Model model =
                (com.openjiuwen.core.foundation.llm.Model) defaultAgent.getConfig().getModel();
        // agent-core-java 0.1.15+ ModelRequestConfig.temperature/topP are primitives;
        // provider sampling defaults are expressed as the 0.95/0.1 field defaults.
        assertThat(model.getModelConfig().getTemperature()).isEqualTo(0.95D);
        assertThat(model.getModelConfig().getTopP()).isEqualTo(0.1D);
        assertThat(model.getModelClientConfig().getClientProvider())
                .isEqualTo(SwarmOpenAiCompatibleModelClient.PROVIDER_NAME);
        assertThat(SwarmAgentFactory.build("agent-1", "Agent", "Description", config)
                .getConfig().isEnableTaskLoop()).isTrue();
        assertThat(SwarmAgentFactory.build("agent-2", "Agent", "Description", config, List.of(), false)
                .getConfig().isEnableTaskLoop()).isFalse();
        assertThat(SwarmAgentFactory.build("agent-3", "Agent", "Description", config,
                List.of(), null, true).getConfig().isEnableTaskLoop()).isTrue();
        var scopedAgent = SwarmAgentFactory.build("agent-scoped", "Agent", "Description", config,
                List.of(), List.of(), true,
                com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings.none(), temporaryDirectory);
        assertThat(scopedAgent.getConfig().getWorkspacePath())
                .isEqualTo(temporaryDirectory.toAbsolutePath().normalize().toString());
    }

    @Test
    void declaresAscendAffinityCapabilityOnlyForAffinityProviderModels() {
        ResolvedLlmConfig affinityConfig = ResolvedLlmConfig.builder()
                .provider("AscendAffinity").apiKey("test-key").apiBase("http://127.0.0.1")
                .modelName("test-model").sslVerify(false).systemPrompt("system")
                .temperature(0.2).topP(0.9).timeout(Duration.ofSeconds(5))
                .contextWindowLimit(4096).maxIterations(3).build();
        ResolvedLlmConfig plainConfig = ResolvedLlmConfig.builder()
                .provider("openai").apiKey("test-key").apiBase("http://127.0.0.1")
                .modelName("test-model").sslVerify(false).systemPrompt("system")
                .temperature(0.2).topP(0.9).timeout(Duration.ofSeconds(5))
                .contextWindowLimit(4096).maxIterations(3).build();

        var affinityAgent = SwarmAgentFactory.build(affinityConfig);
        assertThat(affinityAgent.getConfig().isEnableKvCacheAffinity()).isTrue();
        assertThat(modelClientConfig(affinityAgent).getExtraFields())
                .containsEntry("extensions", Map.of("kv_cache", Map.of("mode", "affinity")));

        var plainAgent = SwarmAgentFactory.build(plainConfig);
        assertThat(plainAgent.getConfig().isEnableKvCacheAffinity()).isFalse();
        assertThat(modelClientConfig(plainAgent).getExtraFields()).doesNotContainKey("extensions");
    }

    @Test
    void gatesAscendAffinityOnTheWebUiMasterSwitch() {
        ResolvedLlmConfig affinityConfig = ResolvedLlmConfig.builder()
                .provider("AscendAffinity").apiKey("test-key").apiBase("http://127.0.0.1")
                .modelName("test-model").sslVerify(false).systemPrompt("system")
                .temperature(0.2).topP(0.9).timeout(Duration.ofSeconds(5))
                .contextWindowLimit(4096).maxIterations(3).build();
        Config.setConfig(Map.of("kv_cache_affinity_config",
                Map.of("enable_kv_cache_affinity", false, "enable_kv_cache_release", false)));

        var agent = SwarmAgentFactory.build(affinityConfig);

        assertThat(agent.getConfig().isEnableKvCacheAffinity()).isFalse();
        // The capability declaration stays provider-based; the switch gates usage.
        assertThat(modelClientConfig(agent).getExtraFields())
                .containsEntry("extensions", Map.of("kv_cache", Map.of("mode", "affinity")));
    }

    private static com.openjiuwen.core.foundation.llm.schema.ModelClientConfig modelClientConfig(
            com.openjiuwen.harness.deep_agent.DeepAgent agent) {
        return ((com.openjiuwen.core.foundation.llm.Model) agent.getConfig().getModel()).getModelClientConfig();
    }
}
