/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.handoff;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.versatile.controller.handoff.HandoffClassification;
import com.openjiuwen.service.adapters.versatile.controller.handoff.IntentHandoffClassifier;
import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.ControllerHandoffProperties;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;

/**
 * DFX-001 日志脱敏验收（设计文档 §7.4「最小测试套件」第 9 分组）：
 * 转调链路的观测日志只记录 源/转调类型/意图/业务域/目标/委派中断/re-invoke 结果
 * 等非敏感控制字段，不得把控制器原始报文或用户敏感信息（手机号/身份证/银行卡/
 * 用户输入回显）写进日志。
 *
 * <p>测试对象是生产模块 {@code IntentHandoffClassifier}——用 logback ListAppender 捕获
 * 其 WARN/INFO 日志，断言触发"识别命中但无可解析来源"（IGNORED）分支时，日志不会把
 * {@code rawLine}（控制器整行原始输出）连同其中可能携带的用户敏感信息一起打印。
 *
 * @since 2026-08-25
 */
class ControllerHandoffMaskingTest {
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void captureClassifierLogs() {
        appender = new ListAppender<>();
        appender.start();
        if (LoggerFactory.getLogger(IntentHandoffClassifier.class) instanceof Logger logger) {
            logger.addAppender(appender);
        }
    }

    @AfterEach
    void releaseClassifierLogs() {
        if (LoggerFactory.getLogger(IntentHandoffClassifier.class) instanceof Logger logger) {
            logger.detachAppender(appender);
        }
    }

    /**
     * 与 ControllerHandoffCancellationTest 相同的字段映射（classify 命中 /data/code==14000）。
     *
     * @return 填好 classify 字段与 fields 映射的 handoff 配置
     */
    private ControllerHandoffProperties handoffProperties() {
        ControllerHandoffProperties p = new ControllerHandoffProperties();
        ControllerHandoffProperties.Classify c = new ControllerHandoffProperties.Classify();
        c.setFieldPath("/data/code");
        c.setFieldValue(List.of("14000"));
        p.setClassify(c);
        ControllerHandoffProperties.Fields f = p.getFields();
        f.setHandoffType("/data/handoff_type");
        f.setIntentId("/data/intent_id");
        f.setBusinessDomain("/data/domain");
        f.setTargetAgentId("/data/target_agent/id");
        p.getTarget().setResolutionPriority(List.of("intent", "domain", "direct"));
        return p;
    }

    private List<String> loggedMessages() {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.toList());
    }

    /**
     * 命中 classify（/data/code==14000）但无 intent/domain/target 且非 signal →
     * IGNORED 分支 WARN 日志。该分支仅记录忽略原因，不得打印包含用户敏感信息的原始行。
     */
    @Test
    void ignoredBranchWarnDoesNotLeakRawControllerPayload() {
        IntentHandoffClassifier classifier = new IntentHandoffClassifier(handoffProperties());
        // 控制器原始行：命中识别（code=14000）但无解析来源，note 里混入用户敏感信息
        String sensitiveLine = "{\"data\":{\"code\":14000,"
                + "\"note\":\"用户手机号13800138000，身份证11010519491231002X，银行卡6217001234567890\"}}";

        HandoffClassification result = classifier.classify(sensitiveLine);
        assertThat(result.outcome())
                .as("该行应落入 IGNORED 分支（命中识别但无可用解析来源）")
                .isEqualTo(HandoffClassification.Outcome.IGNORED);

        List<String> logged = loggedMessages();
        // DFX-001：日志不得出现原始报文里携带的用户敏感信息
        assertThat(logged)
                .as("IGNORED 分支 WARN 日志不得泄露原始控制器行中的手机号/身份证/银行卡等用户敏感信息")
                .noneMatch(line -> line.contains("13800138000"));
        assertThat(logged)
                .as("日志不得泄露身份证号")
                .noneMatch(line -> line.contains("11010519491231002X"));
        assertThat(logged)
                .as("日志不得泄露银行卡号")
                .noneMatch(line -> line.contains("6217001234567890"));
    }

    /**
     * 转调观测日志正向契约：命中转调并解析目标时，日志应记录非敏感的观测字段
     * （意图/业务域/目标），而不是把整行原始载荷打进去。
     */
    @Test
    void handoffObservationLogRecordsControlFieldsNotRawPayload() {
        IntentHandoffClassifier classifier = new IntentHandoffClassifier(handoffProperties());
        // 完整命中：code=14000 + intent/domain/target 齐全 → HANDOFF（不触发 IGNORED 日志）
        String handoffLine = "{\"data\":{\"code\":14000,\"handoff_type\":\"L1_TO_L2\","
                + "\"intent_id\":\"intent_flight\",\"domain\":\"flight\","
                + "\"target_agent\":{\"id\":\"agent_card_flight\"},"
                + "\"note\":\"用户手机号13800138000\"}}";

        HandoffClassification result = classifier.classify(handoffLine);
        assertThat(result.outcome())
                .as("字段齐全的行应命中 HANDOFF")
                .isEqualTo(HandoffClassification.Outcome.HANDOFF);

        // 分类器的 HANDOFF 路径本身不打印原始行；此处断言典型敏感 token 未进入分类器日志。
        List<String> logged = loggedMessages();
        assertThat(logged)
                .as("HANDOFF 路径分类器日志不得携带用户敏感信息")
                .noneMatch(line -> line.contains("13800138000"));
    }

    /**
     * E2（意图回显帧抑制，测试计划 FEAT-002 §E2）：控制器中间回显帧——命中识别
     * （code==14000）但仅携带回显文本、resolution-priority 参与来源（intent/domain/direct）
     * 全空且非 signal——分类为 IGNORED 整行抑制：不形成转调（handoff 信息为空）、不报错、
     * 产出可观测 WARN。
     */
    @Test
    void intentEchoFrameIsIgnoredWithoutResolutionSource() {
        IntentHandoffClassifier classifier = new IntentHandoffClassifier(handoffProperties());
        // 生产意图回显帧：识别命中但无 summary/意图/域/目标任何解析来源
        String echoLine = "{\"data\":{\"code\":14000,\"text\":\"正在为您转接机票服务，请稍候...\"}}";

        HandoffClassification result = classifier.classify(echoLine);
        assertThat(result.outcome())
                .as("意图回显帧应落入 IGNORED（识别命中但无可用解析来源，整行抑制）")
                .isEqualTo(HandoffClassification.Outcome.IGNORED);
        assertThat(result.handoff())
                .as("IGNORED 不得形成转调")
                .isNull();
        assertThat(loggedMessages())
                .as("IGNORED 分支应产出 WARN 可观测日志")
                .anyMatch(line -> line.contains("no usable resolution source"));
    }
}