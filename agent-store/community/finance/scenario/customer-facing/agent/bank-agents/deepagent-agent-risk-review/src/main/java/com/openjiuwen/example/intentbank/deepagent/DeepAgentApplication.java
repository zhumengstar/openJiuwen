/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.intentbank.deepagent;

import com.openjiuwen.example.intentbank.common.BankDemoProperties;
import com.openjiuwen.example.intentbank.deepagent.rails.SkillResultPrintRail;
import com.openjiuwen.example.intentbank.deepagent.tools.CashflowReviewTool;
import com.openjiuwen.example.intentbank.deepagent.tools.FlowCsvClient;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DeepAgent runtime exposing the risk-review cashflow agent over A2A.
 *
 * <p>Mirrors the balance-agent-runtime A2A shell, but swaps the core for the
 * agent-core-java examples/risk_review_cashflow DeepAgent: a skill-driven
 * business-flow review agent (fund_cashflow_review_skill_java) that calls the
 * deterministic {@code cashflow_review} tool against local CSV data. Skill and
 * data files are packaged as classpath resources and extracted to the runtime
 * workspace at startup, since the skill scanner needs real filesystem paths.</p>
 *
 * @since 0.1.1
 */
@SpringBootApplication
@EnableConfigurationProperties(BankDemoProperties.class)
public class DeepAgentApplication {
    private static final String AGENT_ID = "deepagent-agent";
    private static final String SKILL_ID = "fund_cashflow_review_skill_java";
    private static final String WORKSPACE_PATH = "target/deepagent-agent-workspace";
    private static final String SYSTEM_PROMPT = "你是一位银行对公客户风险复核助手。\n"
            + "请先阅读并遵循已加载的 fund_cashflow_review_skill_java 技能指引：\n"
            + "当一期COT/结论包含经营流水下滑、负现金流、收入持续下降、长期无收入时，"
            + "必须调用 cashflow_review 工具（party_id 必填）获取示例经营性流水数据，"
            + "然后仅基于工具返回的事实数据撰写复核意见，不做主观臆断，"
            + "不做是否下滑的布尔判断（交主复核）。若工具返回失败，如实说明失败原因。";

    public static void main(String[] args) {
        SpringApplication.run(DeepAgentApplication.class, args);
    }

    /**
     * Builds the A2A-exposed agent handler backed by the cashflow-review DeepAgent.
     *
     * @param properties shared model properties (bank.demo.llm.*)
     * @return handler wrapping the configured DeepAgent
     * @throws IOException if skill or data resources cannot be extracted
     */
    @Bean
    AgentHandler deepAgentHandler(BankDemoProperties properties) throws IOException {
        properties.requireLlm();

        Path workspacePath = Paths.get(WORKSPACE_PATH).toAbsolutePath().normalize();
        Files.createDirectories(workspacePath);

        Map<String, Object> modelConfig = new LinkedHashMap<>(properties.modelConfig());
        modelConfig.put("max_tokens", 4096);
        modelConfig.put("enable_thinking", false);

        Path skillDir = extractSkill();
        DeepAgentConfig config = DeepAgentConfig.builder()
                .skillDirectories(List.of(skillDir.getParent().toString()))
                .skillMode("all")
                .skills(List.of(SKILL_ID))
                .enableTaskLoop(true)
                .enableTaskPlanning(false)
                .enableTenantIsolation(false)
                .workspacePath(workspacePath.toString())
                .systemPrompt(SYSTEM_PROMPT)
                .maxIterations(properties.getLlm().getMaxIterations())
                .completionTimeout((double) properties.getLlm().getCompletionTimeout().toSeconds())
                .language("cn")
                .model(modelConfig)
                .backend(properties.backendConfig())
                .rails(List.of(new SkillResultPrintRail()))
                .build();

        AgentCard card = AgentCard.builder().id(AGENT_ID).name(AGENT_ID)
                .description("DeepAgent 经营流水复核（Java tool + 本地 CSV 数据）").build();
        Workspace workspace = Workspace.builder().rootPath(workspacePath.toString()).language("cn").build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, config, workspace);
        Path csvFile = extractData();
        FlowCsvClient csvClient = new FlowCsvClient(csvFile);
        agent.registerHarnessTool(new CashflowReviewTool(csvClient));
        agent.ensureInitialized();
        return new JiuwenCoreAgentHandler(agent);
    }

    private static Path extractSkill() throws IOException {
        Path skillDir = Paths.get(WORKSPACE_PATH, "skills", SKILL_ID).toAbsolutePath().normalize();
        Files.createDirectories(skillDir);
        copyResource("skills/" + SKILL_ID + "/SKILL.md", skillDir.resolve("SKILL.md"));
        return skillDir;
    }

    private static Path extractData() throws IOException {
        Path dataFile = Paths.get(WORKSPACE_PATH, "data", "demo_flow_analysis.csv")
                .toAbsolutePath().normalize();
        Files.createDirectories(dataFile.getParent());
        copyResource("data/demo_flow_analysis.csv", dataFile);
        return dataFile;
    }

    private static void copyResource(String classpathLocation, Path target) throws IOException {
        ClassPathResource resource = new ClassPathResource(classpathLocation);
        try (InputStream input = resource.getInputStream()) {
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
