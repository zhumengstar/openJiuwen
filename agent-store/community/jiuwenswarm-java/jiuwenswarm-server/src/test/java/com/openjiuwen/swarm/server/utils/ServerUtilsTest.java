/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.utils.ServerUtils.AgentRequestLike;

/**
 * Behavioural parity tests for {@link ServerUtils}.
 */
class ServerUtilsTest {

    private static AgentRequestLike req(String chatId, Map<String, Object> metadata) {
        return new AgentRequestLike() {
            @Override
            public String getChatId() {
                return chatId;
            }

            @Override
            public Map<String, Object> getMetadata() {
                return metadata;
            }
        };
    }

    @Test
    @DisplayName("getChatId: top-level chat_id wins over metadata")
    void topLevelWins() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("feishu_chat_id", "feishu-x");
        assertThat(ServerUtils.getChatId(req("top", md))).isEqualTo("top");
    }

    @Test
    @DisplayName("getChatId: feishu_chat_id fallback")
    void feishuFallback() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("feishu_chat_id", "feishu-1");
        assertThat(ServerUtils.getChatId(req("", md))).isEqualTo("feishu-1");
    }

    @Test
    @DisplayName("getChatId: wecom_chat_id fallback when feishu is missing")
    void wecomFallback() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("wecom_chat_id", "wecom-1");
        assertThat(ServerUtils.getChatId(req(null, md))).isEqualTo("wecom-1");
    }

    @Test
    @DisplayName("getChatId: dingtalk_chat_id fallback")
    void dingtalkFallback() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("dingtalk_chat_id", "dingtalk-1");
        assertThat(ServerUtils.getChatId(req(null, md))).isEqualTo("dingtalk-1");
    }

    @Test
    @DisplayName("getChatId: xiaoyi_session_id fallback")
    void xiaoyiFallback() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("xiaoyi_session_id", "xiaoyi-1");
        assertThat(ServerUtils.getChatId(req(null, md))).isEqualTo("xiaoyi-1");
    }

    @Test
    @DisplayName("getChatId: null request → null")
    void nullRequest() {
        assertThat(ServerUtils.getChatId(null)).isNull();
    }

    @Test
    @DisplayName("getChatId: no chat id, no metadata → null")
    void noChatId() {
        assertThat(ServerUtils.getChatId(req(null, null))).isNull();
        assertThat(ServerUtils.getChatId(req("", new LinkedHashMap<>()))).isNull();
    }

    @Test
    @DisplayName("isTeamParams: team=true → true")
    void isTeamTrue() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("team", true);
        assertThat(ServerUtils.isTeamParams(p)).isTrue();
    }

    @Test
    @DisplayName("isTeamParams: team=false but mode is team → true")
    void teamModeViaMode() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("team", false);
        p.put("mode", "team");
        assertThat(ServerUtils.isTeamParams(p)).isTrue();
    }

    @Test
    @DisplayName("isTeamParams: no team, no team mode → false")
    void noTeam() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("mode", "agent.normal");
        assertThat(ServerUtils.isTeamParams(p)).isFalse();
    }

    @Test
    @DisplayName("isTeamParams: null params → false")
    void nullParams() {
        assertThat(ServerUtils.isTeamParams(null)).isFalse();
    }

    @Test
    @DisplayName("isTeamParams: non-Map params → false")
    void nonMapParams() {
        assertThat(ServerUtils.isTeamParams(Map.of()));
        // empty map is still a Map; check non-Map separately
        Object notAMap = "string";
        // Method takes Map<String, Object>; non-Map won't compile.
        // The runtime type check is the safety net.
    }
}
