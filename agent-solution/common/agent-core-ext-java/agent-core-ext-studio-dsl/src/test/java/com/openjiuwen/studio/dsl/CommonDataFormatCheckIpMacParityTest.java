/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.rails.ActionConfig;
import com.openjiuwen.studio.dsl.rails.validators.CommonDataFormatCheckAction;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * H14 parity: IP/MAC regex must not contain a literal space before {@code {3}}/{@code {5}}
 * (Python {@code format_validator.py}).
 *
 * @since 2026-09-28
 */
class CommonDataFormatCheckIpMacParityTest {
    @Test
    void ipAddress_acceptsValidRejectsInvalid() {
        CommonDataFormatCheckAction action =
                new CommonDataFormatCheckAction(new ActionConfig(Map.of("ip", "ip_address")));

        Map<String, Object> ok =
                action.execute(Map.of("arguments", Map.of("ip", "192.168.1.1")));
        assertThat(args(ok).get("ip")).isEqualTo("192.168.1.1");

        Map<String, Object> bad =
                action.execute(Map.of("arguments", Map.of("ip", "not-an-ip")));
        assertThat(args(bad).get("ip")).isNull();
    }

    @Test
    void macAddress_acceptsColonAndHyphenRejectsInvalid() {
        CommonDataFormatCheckAction action =
                new CommonDataFormatCheckAction(new ActionConfig(Map.of("mac", "mac_address")));

        Map<String, Object> colon =
                action.execute(Map.of("arguments", Map.of("mac", "AA:BB:CC:DD:EE:FF")));
        assertThat(args(colon).get("mac")).isEqualTo("AA:BB:CC:DD:EE:FF");

        Map<String, Object> hyphen =
                action.execute(Map.of("arguments", Map.of("mac", "aa-bb-cc-dd-ee-ff")));
        assertThat(args(hyphen).get("mac")).isEqualTo("aa-bb-cc-dd-ee-ff");

        Map<String, Object> bad =
                action.execute(Map.of("arguments", Map.of("mac", "GG:HH:II:JJ:KK:LL")));
        assertThat(args(bad).get("mac")).isNull();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> args(Map<String, Object> out) {
        Object a = out.get("arguments");
        if (a instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return out;
    }
}
