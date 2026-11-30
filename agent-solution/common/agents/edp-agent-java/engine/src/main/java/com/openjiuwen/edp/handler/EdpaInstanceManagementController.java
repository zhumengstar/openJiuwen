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

package com.openjiuwen.edp.handler;

import com.openjiuwen.edp.assembly.EdpaAssemblyResult;
import com.openjiuwen.edp.assembly.InstanceAssemblyResult;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * EDPA 多实例运维管理 Controller（设计文档 §3.7 运维可观测接口）.
 *
 * <p>仅多实例模式激活（@ConditionalOnBean hostedAgentDefinitions）。
 * 提供按实例检索会话数据的运维观测面。</p>
 *
 * <p>Redis 访问通过 {@link RuntimeRedisClient} SPI，构造 scoped 物理 key 前缀
 * （与 runtime 层 {@code ScopedRuntimeRedisClient.namespace()} 格式一致）。</p>
 *
 * @since 2026-01-01
 */
@RestController
@RequestMapping("/edpa/manage")
@ConditionalOnBean(name = "hostedAgentDefinitions")
public class EdpaInstanceManagementController {
    private final EdpaAssemblyResult assemblyResult;
    private final ObjectProvider<RuntimeRedisClient> redisClientProvider;
    private final String applicationName;

    /**
     * 构造运维管理 Controller.
     *
     * @param assemblyResult       EDPA 装配结果（单一事实源）
     * @param redisClientProvider  RuntimeRedisClient ObjectProvider（共享非 scoped 实例）
     * @param environment          Spring Environment
     */
    public EdpaInstanceManagementController(
            EdpaAssemblyResult assemblyResult,
            ObjectProvider<RuntimeRedisClient> redisClientProvider,
            Environment environment) {
        this.assemblyResult = assemblyResult;
        this.redisClientProvider = redisClientProvider;
        this.applicationName = environment.getProperty("spring.application.name", "default");
    }

    /**
     * 构造 scoped Redis key 前缀（与 ScopedRuntimeRedisClient.namespace() 格式一致）.
     *
     * @param agentId 代理 ID
     * @return Base64 编码后的 scoped key 前缀字符串
     */
    private String scopedPrefix(String agentId) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return "runtime:hosted:v1:"
                + encoder.encodeToString(applicationName.getBytes(StandardCharsets.UTF_8))
                + ":" + encoder.encodeToString(agentId.getBytes(StandardCharsets.UTF_8)) + ":";
    }

    /**
     * GET /edpa/manage/instances — 返回已装配实例清单.
     *
     * @return 实例信息列表（实例名、工作空间路径、初始化状态）
     */
    @GetMapping("/instances")
    public List<Map<String, Object>> listInstances() {
        List<Map<String, Object>> result = new ArrayList<>();
        if (assemblyResult.isMultiInstance()) {
            for (InstanceAssemblyResult r : assemblyResult.getInstances()) {
                Map<String, Object> info = new HashMap<>();
                info.put("instanceName", r.getInstanceName());
                info.put("workspace", r.getMergedConfig().getWorkspacePath());
                info.put("initialized", r.getInitResult().getDeepAgent().isInitialized());
                result.add(info);
            }
        }
        return result;
    }

    /**
     * GET /edpa/manage/instances/{instanceName}/sessions — 返回指定实例的会话列表.
     *
     * <p>通过 RuntimeRedisClient.scanIter() 按 scoped 物理 key 前缀检索。
     * scanIter 底层使用 SCAN 游标迭代，不会阻塞 Redis。</p>
     *
     * @param instanceName 实例名
     * @return 会话 ID 列表
     */
    @GetMapping("/instances/{instanceName}/sessions")
    public List<String> listSessions(@PathVariable String instanceName) {
        RuntimeRedisClient redisClient = redisClientProvider.getIfAvailable();
        if (redisClient == null) {
            return List.of();
        }

        // 构造 scoped 物理 key pattern
        // 逻辑 key 格式: {instanceName}:{conversationId}:agent:{instanceName}:agent_state_blobs
        // 物理 key 格式: runtime:hosted:v1:<base64(app)>:<base64(agentId)>:{逻辑key}
        String prefix = scopedPrefix(instanceName);
        String pattern = prefix + instanceName + ":*:agent:" + instanceName + ":agent_state_blobs";
        List<String> physicalKeys = redisClient.scanIter(pattern);

        List<String> sessions = new ArrayList<>();
        for (String physicalKey : physicalKeys) {
            // 从物理 key 中去除 scoped 前缀，提取逻辑 key
            String logicalKey = physicalKey.startsWith(prefix)
                    ? physicalKey.substring(prefix.length()) : physicalKey;
            // 从逻辑 key 中提取 conversationId
            // 逻辑 key 格式: {instanceName}:{conversationId}:agent:{instanceName}:agent_state_blobs
            String[] parts = logicalKey.split(":");
            if (parts.length >= 2) {
                sessions.add(parts[1]);
            }
        }
        return sessions;
    }

    /**
     * GET /edpa/manage/instances/{instanceName}/sessions/{conversationId} — 返回会话存储状态.
     *
     * @param instanceName    实例名
     * @param conversationId  会话 ID
     * @return 会话存储 key 与状态摘要
     */
    @GetMapping("/instances/{instanceName}/sessions/{conversationId}")
    public Map<String, Object> getSessionDetail(
            @PathVariable String instanceName,
            @PathVariable String conversationId) {
        Map<String, Object> detail = new HashMap<>();
        RuntimeRedisClient redisClient = redisClientProvider.getIfAvailable();
        if (redisClient == null) {
            detail.put("error", "RuntimeRedisClient not available");
            return detail;
        }

        String prefix = scopedPrefix(instanceName);

        // Runtime 层 checkpoint key（scoped）
        String checkpointLogicalKey = instanceName + ":" + conversationId
                + ":agent:" + instanceName + ":agent_state_blobs";
        String checkpointPhysicalKey = prefix + checkpointLogicalKey;
        detail.put("checkpointKey", checkpointLogicalKey);
        detail.put("checkpointExists", redisClient.exists(checkpointPhysicalKey));

        // EDPA 自有存储 key（非 scoped，直接使用共享 Redis）
        String toolCountKey = "edpa:toolcount:" + instanceName + ":" + conversationId;
        detail.put("toolCountKey", toolCountKey);
        detail.put("toolCountExists", redisClient.exists(toolCountKey));

        return detail;
    }
}
