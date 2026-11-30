/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.skill;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Skill 分发端点（C15 层2：中央存储 + 按 Agent 分发）。
 * 
 * <p>子 Agent 启动时调 {@code GET /registry/skills?agentId=xxx} 拉取「绑给我的 skill 列表」，
 * 再逐个 {@code GET /api/skills/{name}/download} 下载压缩包解压加载（SkillFetcher）。
 * 
 * <p><b>分发规则</b>（Skill 表 agentIds 为权威，与层1 语义一致）：
 * <ul>
 *   <li>status = published 的 skill 才分发（草稿不分发）。</li>
 *   <li>agentIds 为空 → 所有 Agent 共享，任何 agentId 都能拉到。</li>
 *   <li>agentIds 非空 → 仅 agentIds 数组含该 agentId 的 skill 才分发。</li>
 * </ul>
 * 
 * <p>独立于 {@link SkillController}（后者 @RequestMapping("/api/skills") 是管理 API，路径前缀不同）。
 * 本端点走 /registry 前缀（与 /registry/agents、/registry/model-config 同级，供子 Agent 内网拉取）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/registry/skills")
public class SkillRegistryController {
    private static final Logger log = LoggerFactory.getLogger(SkillRegistryController.class);

    private final SkillRepository repo;

    public SkillRegistryController(SkillRepository repo) {
        this.repo = repo;
    }

    /**
     * 拉取绑给某 Agent 的已发布 skill 列表（子 Agent 启动时调）。
     *
     * @param agentId 拉 skill 的 Agent ID（必填）
     * @return skill 列表 [{name, description, downloadUrl}]，无匹配返回空数组
     */
    @GetMapping
    public List<Map<String, Object>> fetchForAgent(@RequestParam("agentId") String agentId) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (agentId == null || agentId.isBlank()) {
            return result;
        }
        for (SkillEntity e : repo.findAll()) {
            if (!"published".equals(e.getStatus())) {
                continue;
            }
            if (!matchesAgent(e.getAgentIds(), agentId)) {
                continue;
            }
            result.add(toDispatchView(e));
        }
        log.info("Skills dispatched: {} skill(s) for agentId={}", result.size(), agentId);
        return result;
    }

    /**
     * agentIds 为空=共享（所有 agent 可拉）；非空=仅数组含该 agentId 才分发。agentIds 存 JSON 字符串。 
     *
     * @param agentIdsJson 智能体ID列表JSON。
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    private boolean matchesAgent(String agentIdsJson, String agentId) {
        if (agentIdsJson == null || agentIdsJson.isBlank() || "[]".equals(agentIdsJson.trim())) {
            return true;  // 空=共享
        }
        try {
            @SuppressWarnings("unchecked")
            List<String> ids = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(agentIdsJson, List.class);
            return ids.contains(agentId);
        } catch (JsonProcessingException ex) {
            // JSON 解析失败：保守不分发（避免误下发格式错误的绑定）
            log.warn("Skill agentIds parse failed, not dispatched: {} - {}", agentIdsJson, ex.getMessage());
            return false;
        }
    }

    private Map<String, Object> toDispatchView(SkillEntity e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", e.getName());
        v.put("skillNameCn", e.getSkillNameCn());
        v.put("description", e.getDescription());
        // 子 Agent 经此 URL 下载（走 lead-agent 代理，不直连 MinIO，子 Agent 无需 MinIO 凭证）
        v.put("downloadUrl", "/api/skills/" + e.getName() + "/download");
        return v;
    }
}
