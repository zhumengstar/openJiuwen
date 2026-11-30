/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.sandbox;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.service.SkillPackService;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.JiuwenBoxClient;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.JiuwenBoxClient.ExecResponse;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxNotFoundException;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxOperationException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 沙箱工作区定向部署器单元测试。
 *
 * <p>验证定向部署（上传 tar.gz + exec 解压）成功/幂等/失败/健康状态流转，
 * 以及空技能目录跳过部署行为。</p>
 */
class SandboxWorkspaceDeployerTest {
    private static final String DEPLOY_PATH = "/app/skills";

    @TempDir
    Path tempDir;

    private final JiuwenBoxClient client = mock(JiuwenBoxClient.class);

    private final SkillPackService packService = new SkillPackService();

    private Path skillsDir;

    @BeforeEach
    void setUp() throws IOException {
        skillsDir = Files.createDirectories(tempDir.resolve("skills"));
        Files.writeString(skillsDir.resolve("faq.md"), "# faq skill");
        when(client.exec(anyString(), anyList(), anyString(), any(), any(), any()))
                .thenReturn(successExec());
    }

    private ExecResponse successExec() {
        ExecResponse response = new ExecResponse();
        response.setExitCode(0);
        return response;
    }

    private SandboxWorkspaceDeployer newDeployer(Path dir) {
        return new SandboxWorkspaceDeployer("inst-a", dir, DEPLOY_PATH, packService, client);
    }

    @Test
    void deployTo_absentSkillsDirSkipsDeployAndStaysHealthy() {
        SandboxWorkspaceDeployer deployer = newDeployer(tempDir.resolve("missing"));
        assertTrue(deployer.deployTo("sbx-1", "after_create"));
        assertTrue(deployer.isHealthy());
        verify(client, never()).uploadBytes(anyString(), anyString(), any());
    }

    @Test
    void deployTo_successUploadsAndExtracts() throws IOException {
        SandboxWorkspaceDeployer deployer = newDeployer(skillsDir);
        assertTrue(deployer.deployTo("sbx-1", "after_create"));
        assertTrue(deployer.isHealthy());
        verify(client).uploadBytes(eq("sbx-1"), eq(DEPLOY_PATH + "/skills.tar.gz"), any());
        verify(client).exec(eq("sbx-1"), eq(List.of("tar", "-xzf", DEPLOY_PATH + "/skills.tar.gz", "-C", DEPLOY_PATH)),
                eq(DEPLOY_PATH), any(), isNull(), isNull());
    }

    @Test
    void deployTo_sameSandboxIdIsIdempotent() throws IOException {
        SandboxWorkspaceDeployer deployer = newDeployer(skillsDir);
        assertTrue(deployer.deployTo("sbx-1", "after_create"));
        assertTrue(deployer.deployTo("sbx-1", "after_recreate"));
        verify(client, times(1)).uploadBytes(anyString(), anyString(), any());
        verify(client, times(1)).exec(anyString(), anyList(), anyString(), any(), any(), any());
    }

    @Test
    void deployTo_uploadFailureMarksUnhealthyAndAllowsRetry() {
        doThrow(new SandboxOperationException("connection refused")).when(client).uploadBytes(anyString(), anyString(),
                any());
        SandboxWorkspaceDeployer deployer = newDeployer(skillsDir);
        assertFalse(deployer.deployTo("sbx-1", "after_create"));
        assertFalse(deployer.isHealthy());
        verify(client, times(1)).uploadBytes(anyString(), anyString(), any());

        doNothing().when(client).uploadBytes(anyString(), anyString(), any());
        assertTrue(deployer.deployTo("sbx-1", "after_recreate"));
        assertTrue(deployer.isHealthy());
        verify(client, times(2)).uploadBytes(anyString(), anyString(), any());
    }

    @Test
    void deployTo_nonZeroExitCodeMarksUnhealthy() {
        ExecResponse failed = new ExecResponse();
        failed.setExitCode(2);
        failed.setStderr("tar: unexpected EOF");
        when(client.exec(anyString(), anyList(), anyString(), any(), any(), any())).thenReturn(failed);
        SandboxWorkspaceDeployer deployer = newDeployer(skillsDir);
        assertFalse(deployer.deployTo("sbx-1", "after_create"));
        assertFalse(deployer.isHealthy());
    }

    @Test
    void initialStateIsHealthy_andMarkUnhealthyFlips() {
        SandboxWorkspaceDeployer deployer = newDeployer(skillsDir);
        assertTrue(deployer.isHealthy());
        deployer.markUnhealthy("manual mark");
        assertFalse(deployer.isHealthy());
    }

    @Test
    void deployTo_sandboxNotFoundDoesNotPoisonInstanceHealth() {
        SandboxWorkspaceDeployer deployer = newDeployer(skillsDir);
        assertTrue(deployer.deployTo("sbx-1", "after_create"));
        doThrow(new SandboxNotFoundException("sbx-2", 404, "not found")).when(client).uploadBytes(eq("sbx-2"),
                anyString(), any());
        assertFalse(deployer.deployTo("sbx-2", "after_create"));
        assertTrue(deployer.isHealthy());

        doNothing().when(client).uploadBytes(eq("sbx-2"), anyString(), any());
        assertTrue(deployer.deployTo("sbx-2", "after_recreate"));
        verify(client, times(2)).uploadBytes(eq("sbx-2"), anyString(), any());
    }

    @Test
    void deployTo_unexpectedRuntimeFailureCleansMarkAndAllowsRetry() {
        doThrow(new NullPointerException("Invalid upload URL")).when(client).uploadBytes(anyString(), anyString(),
                any());
        SandboxWorkspaceDeployer deployer = newDeployer(skillsDir);
        assertFalse(deployer.deployTo("sbx-1", "after_create"));
        assertFalse(deployer.isHealthy());

        doNothing().when(client).uploadBytes(anyString(), anyString(), any());
        assertTrue(deployer.deployTo("sbx-1", "after_recreate"));
        assertTrue(deployer.isHealthy());
        verify(client, times(2)).uploadBytes(anyString(), anyString(), any());
    }
}
