/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.outline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.mvp.model.AgentDefinition;
import com.openjiuwen.mvp.model.WorkflowDefinition;
import com.openjiuwen.mvp.runtime.structure.FrozenStructure;
import com.openjiuwen.mvp.runtime.structure.OutlineGenerator;
import com.openjiuwen.mvp.runtime.structure.OutlineNode;
import com.openjiuwen.mvp.runtime.structure.OutlineValidator;
import com.openjiuwen.mvp.runtime.structure.OutlineValidator.Conflict;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * P-1 大纲闸门服务（通用方案 §3 三层结构模型 + §12.6 双入口控制面）。
 * 
 * <p>核心流程：start_report（outline_gate=review）→ 生成 L2 草案（{@link #generateDraft}）落库
 * → 编排器挂起（等用户确认）→ 面板编辑（{@link #editOutline}，实时校验）→ 确认冻结
 * （{@link #confirmOutline}，全量复检→L3 快照→解锁编排器 P0 调度）。
 * 
 * <p>确认后下游从 L3 派生（块划分/样板/L0 期望节/检索词切片），不读 L2/Skill 原文。
 * 冻结后改结构 = 结构变更 RewritePlan（贵，闸门存在理由）。
 * 
 * <p>双入口：REST（面板按钮，本服务直调）+ DeepAgent confirm 工具（对话路径，等价汇聚本服务）。
 *
 * @since v1.0.0
 */
@Service
public class OutlineService {
    private static final Logger log = LoggerFactory.getLogger(OutlineService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final OutlineInstanceRepository repo;

    public OutlineService(OutlineInstanceRepository repo) {
        this.repo = repo;
    }

    /**
     * 生成 L2 草案并落库（start_report 闸门开启时调用）。返回草案 JSON 供前端展示。 
     *
     * @param sessionId 会话ID。
     * @param agentId 智能体ID。
     * @param def 定义。
     * @return 返回处理结果。
     */
    public OutlineInstanceEntity generateDraft(String sessionId, String agentId, AgentDefinition def) {
        // 已有冻结→直接返回（start_report 二次调用，断点续写跳过闸门）
        Optional<OutlineInstanceEntity> frozen = repo.findBySessionIdAndStatus(sessionId, "frozen");
        if (frozen.isPresent()) {
            return frozen.get();
        }
        // 已有 draft→返回现有（不重复生成覆盖用户编辑）
        Optional<OutlineInstanceEntity> existing = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId);
        if (existing.isPresent() && "draft".equals(existing.get().getStatus())) {
            return existing.get();
        }

        List<OutlineNode> nodes = OutlineGenerator.generateDraft(def);
        String l2Json = nodesToJson(nodes);

        OutlineInstanceEntity entity = new OutlineInstanceEntity();
        entity.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 32));
        entity.setSessionId(sessionId);
        entity.setAgentId(agentId);
        entity.setL2OutlineJson(l2Json);
        entity.setL3FrozenJson(null);
        entity.setStatus("draft");
        entity.setVersion(1);
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        return repo.save(entity);
    }

    /**
     * 取会话的大纲实例（draft 或 frozen）。 
     *
     * @param sessionId 会话ID。
     * @return 返回获取的结果。
     */
    public Optional<OutlineInstanceEntity> get(String sessionId) {
        return repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId);
    }

    // ===== 自由写作（v5 §3.2 L2 / §7-J）=====

    /**
     * <b>覆盖式</b>落 L2 草案（自由写作 propose_outline 每次重提案必须生效）。
     * 
     * <p>与 {@link #generateDraft(String, String, AgentDefinition)} 的区别：<b>不走 :46-54 幂等</b>
     * ——「已有 draft 直接返回不覆盖」在自由写作上会让第二次 {@code propose_outline(topic, feedback)}
     * 拿回旧骨架，<b>细化循环死锁</b>（R4）。存量无 providedNodes 路径的幂等一字不动。
     * 
     * <p>frozen 被重新 propose → 回退 draft 态（同会话新课题重来，R2）；版本号自增留痕。
     * 在途 RUNNING/PAUSED 的拒绝在工具层（{@code ProposeOutlineTool} 的 R8-①），本方法不重复判。
     *
     * @param providedNodes 新骨架（必填非空）
     * @param researchOverviewJson 课题理解 JSON（null=保留旧值）
     * @param sessionId 会话ID。
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    public OutlineInstanceEntity generateDraft(String sessionId, String agentId,
            List<OutlineNode> providedNodes, String researchOverviewJson) {
        if (providedNodes == null || providedNodes.isEmpty()) {
            throw new IllegalArgumentException("providedNodes 不能为空（自由写作骨架至少一章）");
        }
        OutlineInstanceEntity entity = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId)
            .orElseGet(() -> {
                OutlineInstanceEntity e = new OutlineInstanceEntity();
                e.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 32));
                e.setSessionId(sessionId);
                e.setCreatedAt(LocalDateTime.now());
                return e;
            });
        entity.setAgentId(agentId);
        entity.setL2OutlineJson(nodesToJson(providedNodes));
        // 重提案即回退 draft：L3 作废（新课题/新骨架下旧冻结无意义，R2）
        entity.setL3FrozenJson(null);
        entity.setStatus("draft");
        entity.setConfirmedAt(null);
        entity.setConfirmedBy(null);
        entity.setConflictsJson(null);
        if (researchOverviewJson != null) {
            entity.setResearchOverviewJson(researchOverviewJson);
        }
        entity.setVersion(entity.getVersion() == null ? 1 : entity.getVersion() + 1);
        entity.setUpdatedAt(LocalDateTime.now());
        log.info("free writing L2 overwrite persist: session={} chapters={} version={}", sessionId,
            providedNodes.size(), entity.getVersion());
        return repo.save(entity);
    }

    /**
     * 读当前 L2 草案节点（自由写作 diff 播报的「上一版」）。无实例 / 已冻结 → 空表。
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    public List<OutlineNode> loadDraftNodes(String sessionId) {
        Optional<OutlineInstanceEntity> e = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId);
        if (e.isEmpty() || !"draft".equals(e.get().getStatus())) {
            return List.of();
        }
        return nodesFromJson(e.get().getL2OutlineJson());
    }

    /**
     * 确认大纲便捷版（自由写作 {@code confirm_outline}）：读 L2 → 全量复检 → 冻结 L3 →
     * 返回 <b>selected</b> 的冻结章节。
     * 
     * <p><b>幂等</b>：已 frozen 直接返回现 L3（R9 历史会话续写/重复确认的前提）。
     *
     * @param sessionId 会话ID。
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     * @throws IllegalStateException 无 L2 草案（调用方转成「请先 propose_outline」引导，R8-③）
     */
    public List<OutlineNode> confirmOutline(String sessionId, String agentId) {
        Optional<OutlineInstanceEntity> found = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId);
        if (found.isEmpty()) {
            throw new IllegalStateException("会话 " + sessionId + " 无大纲实例（未生成草案）");
        }
        if (!"frozen".equals(found.get().getStatus())) {
            List<OutlineNode> nodes = nodesFromJson(found.get().getL2OutlineJson());
            if (nodes.isEmpty()) {
                throw new IllegalStateException("会话 " + sessionId + " 的 L2 草案为空");
            }
            // 自由写作骨架无 depends_on_chapters → workflowDeps 空表（无跨章引用可查）
            confirmOutline(sessionId, nodes, Map.of(), "free_writing");
        }
        return selectedOf(getFrozen(sessionId)
            .map(FrozenStructure::getChapters)
            .orElseThrow(() -> new IllegalStateException("冻结失败：L3 快照缺失")));
    }

    /**
     * 取课题（researchOverview.subject）——自由写作 confirm_outline 的报告主题来源（工具无 topic 入参）。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    public Optional<String> researchOverviewSubject(String sessionId) {
        Optional<OutlineInstanceEntity> e = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId);
        if (e.isEmpty() || e.get().getResearchOverviewJson() == null) {
            return Optional.empty();
        }
        try {
            Map<String, Object> m = MAPPER.readValue(e.get().getResearchOverviewJson(), new TypeReference<>() {});
            Object s = m.get("subject");
            return s == null ? Optional.empty() : Optional.of(String.valueOf(s));
        } catch (JsonProcessingException ex) {
            log.warn("parse researchOverviewJson failed session={}: {}", sessionId, ex.getMessage());
            return Optional.empty();
        }
    }

    private static List<OutlineNode> selectedOf(List<OutlineNode> nodes) {
        List<OutlineNode> out = new ArrayList<>();
        if (nodes != null) {
            for (OutlineNode n : nodes) {
                if (n != null && n.isSelected()) {
                    out.add(n);
                }
            }
        }
        return out;
    }

    /**
     * <b>原地覆盖已冻结的 L3</b>（自由写作 {@code revise_outline} 专用，2026-10-10）。
     * 
     * <p>与 {@link #confirmOutline(String, List, Map, String)} 的区别：后者对已冻结实体**幂等短路**
     * （见其 :222），冻结后改不动；本方法专治「冻结后按用户意见就地改骨架」——status <b>保持
     * {@code frozen}</b>，刻意不产生中间 draft 态（否则会出现「骨架已改但没人确认」的半途状态，
     * 正文与骨架静默错位），version 自增留痕，L2 同步为新骨架。
     * 
     * <p>复检照做（block 级冲突同样拒绝，口径与首次冻结一致）。<b>本方法不做「章号平移」安全判据</b>
     * ——那是调用方（{@code ReviseOutlineTool}）的责任，且必须在调本方法**之前**完成。
     *
     * @param sessionId 会话ID。
     * @param nodes 节点列表。
     * @param updatedBy 本次修改人标识（写入 version 留痕）。
     * @throws IllegalStateException 无实例 / 未冻结 / 骨架为空 / block 级冲突
     */
    public void updateFrozen(String sessionId, List<OutlineNode> nodes, String updatedBy) {
        OutlineInstanceEntity entity = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId)
            .orElseThrow(() -> new IllegalStateException("会话 " + sessionId + " 无大纲实例（未生成草案）"));
        if (!"frozen".equals(entity.getStatus())) {
            throw new IllegalStateException("大纲尚未冻结，无法就地修改（请走 propose_outline → confirm_outline）");
        }
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalStateException("新骨架为空（至少保留一章）");
        }
        List<Conflict> conflicts = OutlineValidator.validate(nodes, Map.of());
        if (OutlineValidator.hasBlocking(conflicts)) {
            throw new IllegalStateException("存在 block 级冲突未豁免，拒绝改骨架: "
                + conflicts.stream().filter(c -> "block".equals(c.level())).map(Conflict::message)
                .reduce((a, b) -> a + "; ").orElse(""));
        }
        int nextVersion = (entity.getVersion() == null ? 1 : entity.getVersion()) + 1;
        FrozenStructure frozen = new FrozenStructure();
        frozen.setFrozenAt(LocalDateTime.now().toString());
        frozen.setChapters(nodes);
        frozen.setConflicts(OutlineValidator.conflictsToJson(conflicts));
        frozen.setVersion(nextVersion);

        entity.setL2OutlineJson(nodesToJson(nodes));
        entity.setL3FrozenJson(toJson(frozen.toJson()));
        entity.setConflictsJson(conflictsToJson(OutlineValidator.conflictsToJson(conflicts)));
        entity.setConfirmedAt(LocalDateTime.now());
        entity.setConfirmedBy(updatedBy);
        entity.setVersion(nextVersion);
        entity.setUpdatedAt(LocalDateTime.now());
        repo.save(entity);
        log.info("free writing L3 overwrite in place: session={} chapters={} version={}", sessionId,
            nodes.stream().filter(OutlineNode::isSelected).count(), nextVersion);
    }

    /**
     * L2 JSON → 节点表（解析失败返回空表，不抛——调用方按「无草案」处理）。 
     *
     * @param json JSON。
     * @return 返回节点列表源JSON的结果。
     */
    private List<OutlineNode> nodesFromJson(String json) {
        List<OutlineNode> out = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return out;
        }
        try {
            List<Map<String, Object>> list = MAPPER.readValue(json, new TypeReference<>() {});
            for (Map<String, Object> m : list) {
                if (m != null) {
                    out.add(nodeFromJson(m));
                }
            }
        } catch (JsonProcessingException e) {
            log.warn("parse L2 outline JSON failed: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 编辑 L2 大纲（面板提交修改后的节点树）。返回校验冲突供前端展示。 
     *
     * @param sessionId 会话ID。
     * @param nodes 节点列表。
     * @param workflowDeps 工作流依赖。
     * @return 返回处理结果。
     */
    public OutlineInstanceEntity editOutline(String sessionId, List<OutlineNode> nodes, Map<String,
            List<String>> workflowDeps) {
        OutlineInstanceEntity entity = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId)
            .orElseThrow(() -> new IllegalStateException("会话 " + sessionId + " 无大纲实例（未生成草案）"));
        if ("frozen".equals(entity.getStatus())) {
            throw new IllegalStateException("大纲已冻结，修改结构需走结构变更 RewritePlan（成本更高）");
        }
        List<Conflict> conflicts = OutlineValidator.validate(nodes, workflowDeps);
        entity.setL2OutlineJson(nodesToJson(nodes));
        entity.setConflictsJson(conflictsToJson(OutlineValidator.conflictsToJson(conflicts)));
        entity.setUpdatedAt(LocalDateTime.now());
        return repo.save(entity);
    }

    /**
     * 确认大纲（全量复检→冻结 L3→解锁编排器）。block 级未豁免 = 拒绝。 
     *
     * @param sessionId 会话ID。
     * @param nodes 节点列表。
     * @param workflowDeps 工作流依赖。
     * @param confirmedBy 参数 confirmedBy。
     * @return 返回处理结果。
     */
    public OutlineInstanceEntity confirmOutline(String sessionId, List<OutlineNode> nodes,
            Map<String, List<String>> workflowDeps, String confirmedBy) {
        OutlineInstanceEntity entity = repo.findFirstBySessionIdOrderByUpdatedAtDesc(sessionId)
            .orElseThrow(() -> new IllegalStateException("会话 " + sessionId + " 无大纲实例"));
        if ("frozen".equals(entity.getStatus())) {
            return entity;  // 幂等：已冻结直接返回
        }
        List<Conflict> conflicts = OutlineValidator.validate(nodes, workflowDeps);
        if (OutlineValidator.hasBlocking(conflicts)) {
            // block 级冲突未豁免→拒绝，但落库冲突让前端展示
            entity.setL2OutlineJson(nodesToJson(nodes));
            entity.setConflictsJson(conflictsToJson(OutlineValidator.conflictsToJson(conflicts)));
            entity.setUpdatedAt(LocalDateTime.now());
            repo.save(entity);
            throw new IllegalStateException("存在 block 级冲突未豁免，拒绝冻结: "
                + conflicts.stream().filter(c -> "block".equals(c.level())).map(Conflict::message)
                .reduce((a, b) -> a + "; " + b).orElse(""));
        }

        // 冻结 L3：从 L2 拷贝固化（仅 selected 章）
        FrozenStructure frozen = new FrozenStructure();
        frozen.setFrozenAt(LocalDateTime.now().toString());
        frozen.setChapters(nodes);
        frozen.setConflicts(OutlineValidator.conflictsToJson(conflicts));  // warn 级冲突留档
        frozen.setVersion(entity.getVersion() != null ? entity.getVersion() : 1);

        entity.setL2OutlineJson(nodesToJson(nodes));
        entity.setL3FrozenJson(toJson(frozen.toJson()));
        entity.setConflictsJson(conflictsToJson(OutlineValidator.conflictsToJson(conflicts)));
        entity.setStatus("frozen");
        entity.setConfirmedAt(LocalDateTime.now());
        entity.setConfirmedBy(confirmedBy);
        entity.setUpdatedAt(LocalDateTime.now());
        log.info("P-1 outline frozen: session={} chapters={} version={}", sessionId,
            nodes.stream().filter(OutlineNode::isSelected).count(), frozen.getVersion());
        return repo.save(entity);
    }

    /**
     * L3 是否已冻结（start_report 闸门判定：已冻结则跳过闸门直接 P0）。 
     *
     * @param sessionId 会话ID。
     * @return 返回布尔结果。
     */
    public boolean isFrozen(String sessionId) {
        return repo.isFrozen(sessionId);
    }

    /**
     * 取冻结结构（下游块划分/样板/L0 期望节唯一真值源）。未冻结返回空。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    public Optional<FrozenStructure> getFrozen(String sessionId) {
        Optional<OutlineInstanceEntity> entity = repo.findBySessionIdAndStatus(sessionId, "frozen");
        if (entity.isEmpty() || entity.get().getL3FrozenJson() == null) {
            return Optional.empty();
        }
        try {
            Map<String, Object> map = MAPPER.readValue(entity.get().getL3FrozenJson(), new TypeReference<>() {});
            FrozenStructure frozen = new FrozenStructure();
            if (map.get("frozenAt") instanceof String frozenAt) {
                frozen.setFrozenAt(frozenAt);
            }
            frozen.setVersion(map.get("version") instanceof Number n ? n.intValue() : 1);
            Object chs = map.get("chapters");
            if (chs instanceof List<?> list) {
                List<OutlineNode> nodes = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        nodes.add(nodeFromJson((Map<String, Object>) m));
                    }
                }
                frozen.setChapters(nodes);
            }
            return Optional.of(frozen);
        } catch (JsonProcessingException e) {
            log.error("parse L3 frozen structure failed session={}: {}", sessionId, e.getMessage());
            return Optional.empty();
        }
    }

    // ---- JSON 序列化辅助 ----

    private String nodesToJson(List<OutlineNode> nodes) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (OutlineNode n : nodes) {
            list.add(n.toJson());
        }
        return toJson(list);
    }

    private String conflictsToJson(List<Map<String, Object>> conflicts) {
        return conflicts == null ? "[]" : toJson(conflicts);
    }

    private String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("JSON 序列化失败", e);
        }
    }

    /**
     * L2/L3 JSON 条目 → 节点。**委托 {@link OutlineNode#fromJson}**（全仓唯一反序列化实现）——
     * 此前这里是一份手写解析、不读 {@code children}，与 {@code OutlineController} 那份同款，
     * 两处都漏小节（硬门②）。收敛后只有一份，读得出 {@code toJson} 写的全部字段。
     *
     * @param m 参数 m。
     * @return 返回节点源JSON的结果。
     */
    private OutlineNode nodeFromJson(Map<String, Object> m) {
        return OutlineNode.fromJson(m);
    }
}
