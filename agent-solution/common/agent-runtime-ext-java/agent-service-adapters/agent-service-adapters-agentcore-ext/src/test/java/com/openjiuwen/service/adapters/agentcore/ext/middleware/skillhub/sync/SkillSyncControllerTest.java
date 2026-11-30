/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;

import org.junit.jupiter.api.Test;

import java.time.Instant;

/**
 * Management routes authenticate before any sync state or hub access happens.
 *
 * @since 2026-10-23
 */
class SkillSyncControllerTest {
    @Test
    void authenticationRunsBeforeAnyStateOrHubAccess() {
        var service = mock(SkillSyncService.class);
        var controller = new SkillSyncController(service, "admin");
        assertThat(controller.sync(null).getStatusCode().value()).isEqualTo(401);
        assertThat(controller.sync("outbound").getStatusCode().value()).isEqualTo(401);
        assertThat(controller.report("wrong").getStatusCode().value()).isEqualTo(401);
        verifyNoInteractions(service);
    }

    @Test
    void acceptedConflictCooldownAndUnavailablePreserveServiceStatus() {
        var service = mock(SkillSyncService.class);
        var controller = new SkillSyncController(service, "admin");
        for (int status : new int[]{202, 409, 429, 503}) {
            var result = new SkillSyncService.RequestResult(
                    status, "instance:task", "instance", "RUNNING", Instant.now(), 17, "/manage/skillhub/report");
            when(service.requestSync(SkillSyncService.TriggerSource.MANUAL)).thenReturn(result);
            var response = controller.sync("admin");
            assertThat(response.getStatusCode().value()).isEqualTo(status);
            assertThat(response.getBody()).isSameAs(result);
            assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo(status == 429 ? "17" : null);
        }
    }

    @Test
    void reportIsReadOnlyAndDistinguishesNoRecordFromRunning() {
        var service = mock(SkillSyncService.class);
        var controller = new SkillSyncController(service, "admin");
        when(service.report()).thenReturn(new SkillSyncService.ReportView(null, null));
        assertThat(controller.report("admin").getStatusCode().value()).isEqualTo(404);
        when(service.report())
                .thenReturn(
                new SkillSyncService.ReportView(
                        new SkillSyncService.Running("i:t", "i", "MANUAL", Instant.now(), "CATALOG"), null));
        assertThat(controller.report("admin").getStatusCode().value()).isEqualTo(200);
        verify(service, never()).requestSync(any());
        verify(service, never()).publishedSnapshot();
    }

    @Test
    void credentialsAreIndependentAndFailuresDoNotExposeOriginalException() {
        CredentialDecryptor decryptor = mock(CredentialDecryptor.class);
        when(decryptor.decrypt("hub-cipher")).thenReturn("hub-token");
        when(decryptor.decrypt("admin-cipher")).thenReturn("admin-token");
        var resolver = new SkillHubCredentialResolver(decryptor);
        assertThat(resolver.outbound("hub-cipher")).isEqualTo("hub-token");
        assertThat(resolver.admin("admin-cipher")).contains("admin-token");
        when(decryptor.decrypt("broken")).thenThrow(new IllegalStateException("ciphertext-secret"));
        assertThatThrownBy(() -> resolver.admin("broken")).hasMessage("SkillHub credential decryption" + " failed")
                .hasNoCause().hasMessageNotContaining("ciphertext-secret");
        assertThat(new SkillHubCredentialResolver(null).admin("encrypted")).isEmpty();
    }
}
