/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.config.RuleConfig;
import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.agents.toolguardrail.rail.RiskHintResolver;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.security.PermissionInterruptRail;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 安装入口的契约测试：成功路径、误用拦截、装配断言与选项默认值。
 *
 * @since 0.1.1
 */
class ToolGuardrailInstallTest {
    @Test
    void optionsFillInTheDefaultsAHostDidNotSupply() {
        ToolGuardrailOptions options = ToolGuardrailOptions.builder(
                ToolGuardrailConfig.builder().enabled(true).build()).build();

        assertThat(options.auditListener()).isNotNull();
        assertThat(options.riskHintResolver()).isNotNull();
        assertThat(options.enrichAllowDecisions()).isFalse();
        assertThat(options.permissionsSnapshot()).containsEntry("enabled", true);
    }

    @Test
    void optionsKeepWhatTheHostDidSupply() {
        GuardrailAuditListener listener = record -> {
        };
        RiskHintResolver resolver = RiskHintResolver.defaults();

        ToolGuardrailOptions options = ToolGuardrailOptions.builder(
                ToolGuardrailConfig.builder().enabled(true).build())
                .auditListener(listener).riskHintResolver(resolver).enrichAllowDecisions(true).build();

        assertThat(options.auditListener()).isSameAs(listener);
        assertThat(options.riskHintResolver()).isSameAs(resolver);
        assertThat(options.enrichAllowDecisions()).isTrue();
    }

    @Test
    void installRegistersTheWholeChainOnTheAgent() {
        ReActAgent inner = mock(ReActAgent.class);
        DeepAgent agent = mock(DeepAgent.class);
        List<Object> registered = new ArrayList<>();
        when(agent.getAgent()).thenReturn(inner);
        when(agent.getRegisteredRails()).thenReturn(registered);
        when(agent.getWorkspace()).thenReturn(null);

        ToolGuardrail.install(agent, ToolGuardrailOptions.builder(enabledConfig()).build());

        ArgumentCaptor<AgentRail> rails = ArgumentCaptor.forClass(AgentRail.class);
        verify(inner, times(3)).registerRail(rails.capture());
        assertThat(rails.getAllValues()).extracting(rail -> rail.getClass().getSimpleName())
                .containsExactly("AllowedToolsGateRail", "GuardrailPermissionRail",
                        "GuardrailDecisionObserverRail");
        assertThat(rails.getAllValues()).extracting(AgentRail::getPriority)
                .containsExactly(ToolGuardrailPriorities.ALLOWED_TOOLS_GATE,
                        ToolGuardrailPriorities.PERMISSION_INTERRUPT,
                        ToolGuardrailPriorities.DECISION_OBSERVER);
        // 注册表同步维护，DeepAgent 关闭时能一并处理
        assertThat(registered).hasSize(3);
    }

    @Test
    void installRefusesAnAgentThatAlreadyCarriesAPermissionRail() {
        ReActAgent inner = mock(ReActAgent.class);
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getAgent()).thenReturn(inner);
        when(agent.getRegisteredRails())
                .thenReturn(new ArrayList<>(List.of(mock(PermissionInterruptRail.class))));

        assertThatThrownBy(() -> ToolGuardrail.install(agent, ToolGuardrailOptions.builder(enabledConfig()).build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Remove 'permissions' from DeepAgentConfig");
        verify(inner, never()).registerRail(any());
    }

    @Test
    void installRefusesAnAgentCarryingAForeignRailInTheReservedBand() {
        // 保留区间的约定过去只写在 javadoc 里。区间内的业务 Rail 与护栏并列执行，
        // 可以改写或跳过护栏刚判过的调用，安装期必须拦住。
        ReActAgent inner = mock(ReActAgent.class);
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getAgent()).thenReturn(inner);
        AgentRail foreign = railWithPriority(ToolGuardrailPriorities.RESERVED_FLOOR + 10);
        when(agent.getRegisteredRails()).thenReturn(new ArrayList<>(List.of(foreign)));
        when(agent.getWorkspace()).thenReturn(null);

        assertThatThrownBy(() -> ToolGuardrail.install(agent,
                ToolGuardrailOptions.builder(enabledConfig()).build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reserved band");
    }

    @Test
    void installAcceptsAnAgentWhoseRailsStayBelowTheReservedFloor() {
        ReActAgent inner = mock(ReActAgent.class);
        DeepAgent agent = mock(DeepAgent.class);
        AgentRail business = railWithPriority(ToolGuardrailPriorities.RESERVED_FLOOR - 1);
        List<Object> registered = new ArrayList<>(List.of(business));
        when(agent.getAgent()).thenReturn(inner);
        when(agent.getRegisteredRails()).thenReturn(registered);
        when(agent.getWorkspace()).thenReturn(null);

        ToolGuardrail.install(agent, ToolGuardrailOptions.builder(enabledConfig()).build());

        assertThat(registered).hasSize(4);
    }

    @Test
    void aConfigEditedAfterInstallationDoesNotChangeEnforcement() {
        List<String> mutable = new ArrayList<>(List.of("bash"));
        ToolGuardrailConfig config = ToolGuardrailConfig.builder().enabled(true).allowedTools(mutable).build();

        ToolGuardrailOptions options = ToolGuardrailOptions.builder(config).build();
        mutable.add("transfer_money");

        assertThat(options.permissionsSnapshot().get("allowed_tools"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST).containsExactly("bash");
    }

    @Test
    void installRefusesAConfigThatDoesNotDeclareTheEngineEnabled() {
        DeepAgent agent = mock(DeepAgent.class);

        assertThatThrownBy(() -> ToolGuardrail.install(agent, ToolGuardrailOptions.builder(
                ToolGuardrailConfig.builder().allowedTools(List.of("bash")).build()).build()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("enabled=true");
        verify(agent, never()).getAgent();
    }

    @Test
    void installingTwiceOnTheSameAgentIsASilentNoOp() {
        // 宿主把安装挂在每次执行前的统一安装点上，中断恢复必然重入；重复安装不能报错，
        // 也不能装出第二条 Rail 链。
        ReActAgent inner = mock(ReActAgent.class);
        DeepAgent agent = mock(DeepAgent.class);
        List<Object> registered = new ArrayList<>();
        when(agent.getAgent()).thenReturn(inner);
        when(agent.getRegisteredRails()).thenReturn(registered);
        when(agent.getWorkspace()).thenReturn(null);

        ToolGuardrail.install(agent, ToolGuardrailOptions.builder(enabledConfig()).build());
        ToolGuardrail.install(agent, ToolGuardrailOptions.builder(enabledConfig()).build());

        verify(inner, times(3)).registerRail(any());
        assertThat(registered).hasSize(3);
    }

    @Test
    void theEngineShapeIsDerivedFromTheTypedConfig() {
        // 引擎键名只在插件内出现一次：宿主填字段名，写错是编译错误而不是静默失效。
        ToolGuardrailConfig config = ToolGuardrailConfig.builder().enabled(true).allowedTools(List.of("bash"))
                .defaults("ask").tools(Map.of("bash", "ask"))
                .rules(List.of(new RuleConfig("deny_rm", "rm *", "deny", null))).build();

        Map<String, Object> snapshot = ToolGuardrailOptions.builder(config).build().permissionsSnapshot();

        assertThat(snapshot).containsEntry("schema", "tiered_policy").containsEntry("permission_mode", "normal")
                .containsEntry("enabled", true).containsEntry("defaults", Map.of("*", "ask"))
                .containsEntry("approval_overrides", List.of());
        assertThat(snapshot.get("rules")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .containsExactly(Map.of("id", "deny_rm", "pattern", "rm *", "action", "deny",
                        "tools", List.of("bash")));
    }

    @Test
    void theEnrichmentSwitchIsOffUnlessTheHostAsksForIt() {
        ReActAgent inner = mock(ReActAgent.class);
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getAgent()).thenReturn(inner);
        when(agent.getRegisteredRails()).thenReturn(new ArrayList<>());

        ToolGuardrail.install(agent,
                ToolGuardrailOptions.builder(enabledConfig()).enrichAllowDecisions(true).build());

        verify(inner, times(3)).registerRail(any());
    }

    private static AgentRail railWithPriority(int priority) {
        AgentRail rail = mock(AgentRail.class);
        when(rail.getPriority()).thenReturn(priority);
        return rail;
    }

    private static ToolGuardrailConfig enabledConfig() {
        return ToolGuardrailConfig.builder().enabled(true).defaults("ask").allowedTools(List.of("bash")).build();
    }

    @Test
    void thePriorityTableIsSelfConsistent() {
        assertThat(ToolGuardrailPriorities.ALLOWED_TOOLS_GATE)
                .isGreaterThan(ToolGuardrailPriorities.PERMISSION_INTERRUPT);
        assertThat(ToolGuardrailPriorities.PERMISSION_INTERRUPT)
                .isGreaterThan(ToolGuardrailPriorities.DECISION_OBSERVER);
        assertThat(ToolGuardrailPriorities.DECISION_OBSERVER)
                .isGreaterThan(ToolGuardrailPriorities.RESERVED_FLOOR);
    }
}
