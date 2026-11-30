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

import com.openjiuwen.edp.service.SkillPackService;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.JiuwenBoxClient;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.JiuwenBoxClient.ExecResponse;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxNotFoundException;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxOperationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 沙箱工作区定向部署器（per-instance）。
 *
 * <p>将宿主机技能目录打包并定向部署到指定沙箱实例：复用 core
 * {@link JiuwenBoxClient} 直接调用 jiuwenbox REST（上传 tar.gz + exec 解压），
 * 不经 gateway/op 链——规避 after_recreate 事件先于 extraParams 回写的时序问题。
 * 部署失败自捕获并标记不健康，不向调用方（core 生命周期回调）外传异常。</p>
 *
 * @since 2026-09-17
 */
public class SandboxWorkspaceDeployer {
    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxWorkspaceDeployer.class);

    private static final String ARCHIVE_NAME = "skills.tar.gz";

    private final String instanceName;

    private final Path skillsDir;

    private final String skillDeployPath;

    private final SkillPackService packService;

    private final JiuwenBoxClient client;

    private final int timeoutSeconds;

    private final Map<String, Boolean> deployedSandboxes = new ConcurrentHashMap<>();

    private volatile boolean healthy = true;

    private volatile String lastError = "";

    /**
     * 构造定向部署器（生产构造器，内部创建 jiuwenbox REST 客户端）。
     *
     * @param instanceName 实例名
     * @param skillsDir 宿主机技能目录
     * @param skillDeployPath 沙箱内部署路径（如 /app/skills）
     * @param baseUrl jiuwenbox 服务地址
     * @param timeoutSeconds REST 请求超时秒数
     * @param packService 技能打包服务
     */
    public SandboxWorkspaceDeployer(String instanceName, Path skillsDir, String skillDeployPath, String baseUrl,
            int timeoutSeconds, SkillPackService packService) {
        this(instanceName, skillsDir, skillDeployPath, packService,
                new JiuwenBoxClient(baseUrl, timeoutSeconds));
    }

    /**
     * 构造定向部署器（测试注入构造器）。
     *
     * @param instanceName 实例名
     * @param skillsDir 宿主机技能目录
     * @param skillDeployPath 沙箱内部署路径
     * @param packService 技能打包服务
     * @param client 注入的 jiuwenbox REST 客户端
     */
    SandboxWorkspaceDeployer(String instanceName, Path skillsDir, String skillDeployPath,
            SkillPackService packService, JiuwenBoxClient client) {
        this.instanceName = instanceName;
        this.skillsDir = skillsDir;
        this.skillDeployPath = skillDeployPath;
        this.packService = packService;
        this.client = client;
        this.timeoutSeconds = 30;
    }

    /**
     * 定向部署工作区资产到指定沙箱实例（幂等）。
     *
     * <p>已部署记录命中直接返回 true；技能目录不存在视为无需部署；
     * 成功后记录已部署并恢复健康；任何失败自捕获、清理已部署标记，
     * 不向调用方外传异常。失败语义按影响面区分：沙箱不存在
     * （{@code SandboxNotFoundException}）属沙箱级失败，不影响实例健康；
     * 其余失败（网络/服务异常、非法配置）标记实例不健康。</p>
     *
     * @param sandboxId 目标沙箱实例 id（取自生命周期事件 context）
     * @param trigger 触发事件名（after_create / after_recreate）
     * @return 部署成功或已部署记录命中返回 true；失败返回 false
     */
    public boolean deployTo(String sandboxId, String trigger) {
        if (deployedSandboxes.putIfAbsent(sandboxId, Boolean.TRUE) != null) {
            LOGGER.debug("[EDP-SANDBOX-REDEPLOY] sandbox already deployed, instance={}, sandboxId={}", instanceName,
                    sandboxId);
            return true;
        }
        if (skillsDir == null || !Files.exists(skillsDir)) {
            LOGGER.info("[EDP-SANDBOX-REDEPLOY] skills dir absent, skip deploy, instance={}, sandboxId={}",
                    instanceName, sandboxId);
            return true;
        }
        long startAt = System.currentTimeMillis();
        Path tarGz = null;
        boolean isDeployed = false;
        try {
            tarGz = packService.packSkills(skillsDir);
            String remotePath = skillDeployPath + "/" + ARCHIVE_NAME;
            client.uploadBytes(sandboxId, remotePath, Files.readAllBytes(tarGz));
            ExecResponse result = client.exec(sandboxId,
                    List.of("tar", "-xzf", remotePath, "-C", skillDeployPath), skillDeployPath, timeoutSeconds,
                    null, null);
            verifyExecResult(result);
            healthy = true;
            lastError = "";
            isDeployed = true;
            LOGGER.info("[EDP-SANDBOX-REDEPLOY] success=true, instance={}, sandboxId={}, trigger={}, elapsedMs={}",
                    instanceName, sandboxId, trigger, System.currentTimeMillis() - startAt);
            return true;
        } catch (SandboxNotFoundException e) {
            LOGGER.warn("[EDP-SANDBOX-REDEPLOY] sandbox not found, instance health untouched, instance={}, "
                    + "sandboxId={}, error={}", instanceName, sandboxId, e.getMessage());
            return false;
        } catch (IOException | SandboxOperationException | NullPointerException | IllegalStateException e) {
            markUnhealthy(e.getMessage());
            LOGGER.warn("[EDP-SANDBOX-REDEPLOY] success=false, instance={}, sandboxId={}, trigger={}, error={}",
                    instanceName, sandboxId, trigger, e.getMessage());
            return false;
        } finally {
            if (!isDeployed) {
                deployedSandboxes.remove(sandboxId);
            }
            packService.cleanup(tarGz);
        }
    }

    /**
     * 查询工作区健康状态。
     *
     * @return 最近一次部署成功后为 true；失败标记后为 false
     */
    public boolean isHealthy() {
        return healthy;
    }

    /**
     * 标记实例工作区未恢复。
     *
     * @param error 失败原因摘要
     */
    public void markUnhealthy(String error) {
        this.healthy = false;
        this.lastError = error == null ? "" : error;
    }

    /**
     * 清理沙箱的已部署记录（after_delete 事件联动调用，防止记录无界累积）。
     *
     * @param sandboxId 沙箱实例 id
     */
    public void forget(String sandboxId) {
        deployedSandboxes.remove(sandboxId);
    }

    /**
     * 校验解压命令执行结果，失败时抛出部署异常。
     *
     * @param result 沙箱 exec 响应
     * @throws SandboxOperationException 响应为空或退出码非 0 时抛出，携带 stderr 摘要
     */
    private void verifyExecResult(ExecResponse result) {
        if (result == null || result.getExitCode() != 0) {
            String stderr = result == null ? "empty exec response"
                    : result.getStderr() == null || result.getStderr().isEmpty()
                            ? "exit code " + result.getExitCode() : result.getStderr();
            throw new SandboxOperationException("extract skills archive failed: " + stderr);
        }
    }

    /**
     * 获取最近一次失败原因。
     *
     * @return 最近一次失败原因摘要，健康时为空串
     */
    public String lastError() {
        return lastError;
    }
}
