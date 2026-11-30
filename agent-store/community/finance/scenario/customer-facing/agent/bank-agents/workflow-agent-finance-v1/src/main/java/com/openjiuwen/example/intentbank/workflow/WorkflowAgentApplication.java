/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.intentbank.workflow;

import com.openjiuwen.core.application.schema.DefaultResponse;
import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.foundation.llm.schema.BaseModelInfo;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.core.workflow.component.llm.FieldInfo;
import com.openjiuwen.core.workflow.component.llm.QuestionerComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerConfig;
import com.openjiuwen.example.intentbank.common.BankDemoProperties;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.Map;

/**
 * WorkflowAgent runtime exposing transfer / wealth / balance workflows over A2A.
 *
 * <p>Mirrors the balance-agent-runtime A2A shell, but swaps the DeepAgent core for
 * agent-core-java's {@link WorkflowAgent}: intents are routed by the workflow
 * controller into one of three deterministic workflows (start -> questioner -> end),
 * with missing fields collected via questioner interactions.</p>
 *
 * @since 0.1.1
 */
@SpringBootApplication
@EnableConfigurationProperties(BankDemoProperties.class)
public class WorkflowAgentApplication {
    private static final String AGENT_ID = "workflow-agent";
    private static final String WORKFLOW_VERSION = "1.0";
    private static final String DEFAULT_RESPONSE = "我目前只支持转账、理财和余额查询三类金融流程，请明确说明你的需求。";
    private static final String SYSTEM_PROMPT = "你是一个金融业务助手。"
            + "当用户提出转账、理财或余额查询需求时，必须选择最合适的工作流处理。"
            + "如果信息不完整，就通过工作流里的提问节点补齐缺失字段。"
            + "如果用户需求不属于这三类业务，就直接返回默认回复。";

    public static void main(String[] args) {
        SpringApplication.run(WorkflowAgentApplication.class, args);
    }

    /**
     * Builds the A2A-exposed agent handler backed by a multi-workflow agent.
     *
     * @param properties shared model properties (bank.demo.llm.*)
     * @return handler wrapping the configured WorkflowAgent
     */
    @Bean
    AgentHandler workflowAgentHandler(BankDemoProperties properties) {
        properties.requireLlm();
        WorkflowAgent agent = new WorkflowAgent(WorkflowAgentConfig.builder()
                .id(AGENT_ID)
                .description("多工作流金融助手：转账、理财、余额查询")
                .model(createModelConfig(properties))
                .promptTemplate(List.of(Map.of("role", "system", "content", SYSTEM_PROMPT)))
                .defaultResponse(DefaultResponse.builder().text(DEFAULT_RESPONSE).build())
                .build());
        agent.addWorkflows(List.of(
                buildFinancialWorkflow(properties,
                        new WorkflowSpec("transfer_flow", "转账服务",
                                "处理用户转账、汇款、打款、transfer、remittance 请求。"
                                        + "典型例句：\"给客户甲转100元\"\"我要转账\"\"帮我汇款500块\"\"转钱给朋友\"。"
                                        + "用户提到转账、汇款、打钱给别人或 transfer money 时应选择这个流程。"),
                        "amount",
                        "转账金额，必须是数字或带货币单位的金额描述。",
                        "转账服务完成，记录的转账金额为 {{amount}}。"),
                buildFinancialWorkflow(properties,
                        new WorkflowSpec("invest_flow", "理财服务",
                                "处理理财、投资、购买理财产品、investment、wealth management 请求。"
                                        + "典型例句：\"我想买理财产品\"\"推荐一个稳健理财\"\"帮我做点投资\"。"
                                        + "用户提到理财、投资、基金、稳健产品或 investment 时应选择这个流程。"),
                        "product",
                        "理财产品名称，例如稳健理财、现金管理类产品。",
                        "理财服务完成，选择的理财产品为 {{product}}。"),
                buildFinancialWorkflow(properties,
                        new WorkflowSpec("balance_flow", "余额查询",
                                "处理账户余额、银行卡余额、账户剩余金额查询请求。"
                                        + "典型例句：\"帮我查一下余额\"\"查余额\"\"查询账户余额\""
                                        + "\"工资卡还有多少钱\"。用户提到余额、剩余金额、还有多少钱或 "
                                        + "check balance 时应选择这个流程。"),
                        "account",
                        "需要查询余额的账户号码。",
                        "余额查询完成，登记的账户号码为 {{account}}，余额为18000元。")));
        return new JiuwenCoreAgentHandler(agent);
    }

    private static ModelConfig createModelConfig(BankDemoProperties properties) {
        BankDemoProperties.Llm llm = properties.getLlm();
        BaseModelInfo modelInfo = BaseModelInfo.builder()
                .apiKey(llm.getApiKey())
                .apiBase(llm.getApiBase())
                .modelName(llm.getModelName())
                .temperature(llm.getTemperature())
                .topP(llm.getTopP())
                .timeout((int) llm.getTimeout().toSeconds())
                .build();
        return new ModelConfig(llm.getProvider(), modelInfo);
    }

    private static Workflow buildFinancialWorkflow(BankDemoProperties properties, WorkflowSpec spec,
            String fieldName, String fieldDescription, String responseTemplate) {
        QuestionerConfig questionerConfig = new QuestionerConfig();
        BankDemoProperties.Llm llm = properties.getLlm();
        questionerConfig.setModelClientConfig(ModelClientConfig.builder()
                .clientProvider(llm.getProvider())
                .apiKey(llm.getApiKey())
                .apiBase(llm.getApiBase())
                .verifySsl(llm.isSslVerify())
                .timeout((double) llm.getTimeout().toSeconds())
                .build());
        questionerConfig.setModelConfig(ModelRequestConfig.builder()
                .modelName(llm.getModelName())
                .temperature(llm.getTemperature())
                .topP(llm.getTopP())
                .maxTokens(2048)
                .build());
        questionerConfig.setQuestionContent("请补充" + fieldDescription);
        questionerConfig.setExtractFieldsFromResponse(true);
        questionerConfig.setFieldNames(List.of(FieldInfo.builder()
                .fieldName(fieldName)
                .description(fieldDescription)
                .required(true)
                .build()));
        questionerConfig.setWithChatHistory(false);
        questionerConfig.setMaxResponse(10);

        WorkflowCard card = WorkflowCard.builder()
                .id(spec.id())
                .name(spec.name())
                .version(WORKFLOW_VERSION)
                .description(spec.description())
                .inputParams(defaultInputSchema())
                .build();
        Workflow workflow = new Workflow(card);
        workflow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        workflow.addWorkflowComp(
                "questioner",
                new QuestionerComponent(questionerConfig),
                Map.of("query", "${start.query}"),
                null
        );
        workflow.setEndComp(
                "end",
                new End(Map.of("responseTemplate", responseTemplate)),
                Map.of(fieldName, "${questioner." + fieldName + "}"),
                null
        );
        workflow.addConnection("start", "questioner");
        workflow.addConnection("questioner", "end");
        return workflow;
    }

    private record WorkflowSpec(String id, String name, String description) {
    }

    private static Map<String, Object> defaultInputSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of(
                                "type", "string",
                                "description", "用户输入"
                        )
                ),
                "required", List.of("query")
        );
    }
}
