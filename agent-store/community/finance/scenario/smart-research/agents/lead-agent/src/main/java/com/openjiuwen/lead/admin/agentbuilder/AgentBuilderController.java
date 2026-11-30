/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.openjiuwen.framework.citation.TraceabilityContractValidator;
import com.openjiuwen.mvp.model.AgentDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Agent Builder 管理面 API。
 * 
 * 端点：
 *   POST   /api/admin/agent-builder/build        — 根据 SOP 生成 agent-def
 *   POST   /api/admin/agent-builder/build-from-doc — 上传文档 + SOP 生成
 *   GET    /api/admin/agent-builder/list          — 列出所有 agent 定义
 *   GET    /api/admin/agent-builder/{id}          — 获取单个 agent 定义
 *   PUT    /api/admin/agent-builder/{id}          — 更新 agent 定义
 *   POST   /api/admin/agent-builder/{id}/publish  — 发布 agent
 *   DELETE /api/admin/agent-builder/{id}          — 删除 agent（注销+删规则+删定义）
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/admin/agent-builder")
public class AgentBuilderController {
    private static final Logger log = LoggerFactory.getLogger(AgentBuilderController.class);

    private final AgentBuilderService service;
    private final FragmentAutogenNotifier fragmentAutogenNotifier;

    public AgentBuilderController(AgentBuilderService service, FragmentAutogenNotifier fragmentAutogenNotifier) {
        this.service = service;
        this.fragmentAutogenNotifier = fragmentAutogenNotifier;
    }

    // ── Build ──

    /**
     * 发布前检查（发布确认页）：代码硬校验（名称重复/章节依赖顺序/技能存在）+ 模型语义复核（软提示，失败降级）。 
     *
     * @param req 请求。
     * @return 返回处理结果。
     */
    @PostMapping("/review")
    public ResponseEntity<Map<String, Object>> review(@RequestBody Map<String, String> req) {
        String agentName = req.getOrDefault("agentName", "");
        String definitionJson = req.get("definitionJson");
        if (definitionJson == null || definitionJson.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "definitionJson is required"));
        }
        try {
            return ResponseEntity.ok(service.reviewForPublish(agentName, definitionJson));
        } catch (AgentBuilderService.AgentOperationException | DataAccessException
                 | IllegalArgumentException | IllegalStateException e) {
            // 边界兜底：复核服务（构建器故障/仓储/参数校验），统一映射为 HTTP 500
            log.error("Review failed", e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 生成 agent-def。两种模式：
     * <ul>
     *   <li>手动编排（向导，推荐）：带 {@code definitionJson}（前端 toDefinition 确定性构造）→
     *       零 LLM、秒级返回，agentId 后端确定性生成；</li>
     *   <li>legacy：仅 sopDescription → BuilderDeepAgent LLM 编排（文档理解等）。</li>
     * </ul>
     *
     * @param req 请求。
     * @return 返回构建的结果。
     */
    @PostMapping("/build")
    public ResponseEntity<Map<String, Object>> build(@RequestBody Map<String, String> req) {
        String sopDescription = req.get("sopDescription");
        String definitionJson = req.get("definitionJson");  // 手动编排：前端确定性构造，零 LLM
        String agentName = req.getOrDefault("agentName", "未命名报告");
        String reportType = req.getOrDefault("reportType", "generic");
        String createdBy = req.getOrDefault("createdBy", "admin");

        if ((sopDescription == null || sopDescription.isBlank())
                && (definitionJson == null || definitionJson.isBlank())) {
            return ResponseEntity.badRequest().body(Map.of("error", "sopDescription or definitionJson is required"));
        }

        try {
            AgentDefinition def = (definitionJson != null && !definitionJson.isBlank())
                ? service.buildFromDefinition(definitionJson, sopDescription, reportType)
                : service.build(sopDescription, reportType);
            String json = def.toJson();

            // 保存到数据库
            AgentDefinitionEntity entity = service.save(
                def.getAgentId(), agentName, reportType, json, createdBy);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", entity.getId());
            result.put("agentId", entity.getAgentId());
            result.put("agentName", entity.getAgentName());
            result.put("definitionJson", json);
            result.put("status", entity.getStatus());
            result.put("traceabilityWarnings", traceWarnings(entity.getAgentId(), json));
            return ResponseEntity.ok(result);
        } catch (IllegalStateException e) {
            // 业务拒绝（如自由写作不允许新建）→ 409，不是 500：这是「按规则不允许」，不是服务端故障
            log.warn("Build rejected: reason={}", e.getMessage());
            return ResponseEntity.status(org.springframework.http.HttpStatus.CONFLICT)
                .body(Map.of("error", e.getMessage() == null ? "不允许新建" : e.getMessage()));
        } catch (AgentBuilderService.AgentOperationException | DataAccessException | IllegalArgumentException e) {
            // 边界兜底：构建失败（服务端包装）/落库（DAO）/序列化参数（运行时）
            log.error("Build failed", e);
            return ResponseEntity.internalServerError()
                .body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 上传文档 + SOP 描述生成 agent-def.json 
     *
     * @param file 文件。
     * @param sopDescription SOP描述。
     * @param agentName 智能体名称。
     * @param reportType 报告类型。
     * @param createdBy 参数 createdBy。
     * @return 返回构建源文档的结果。
     */
    @PostMapping("/build-from-doc")
    public ResponseEntity<Map<String, Object>> buildFromDoc(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "sopDescription", required = false) String sopDescription,
            @RequestParam(value = "agentName", defaultValue = "未命名报告") String agentName,
            @RequestParam(value = "reportType", defaultValue = "generic") String reportType,
            @RequestParam(value = "createdBy", defaultValue = "admin") String createdBy) {
        try {
            // 保存上传文件到临时目录
            Path tmpDir = Files.createTempDirectory("agent-builder-");
            Path docPath = tmpDir.resolve(Objects.requireNonNull(file.getOriginalFilename()));
            file.transferTo(docPath.toFile());

            AgentDefinition def = service.build(docPath, sopDescription, reportType);
            String json = def.toJson();

            AgentDefinitionEntity entity = service.save(
                def.getAgentId(), agentName, reportType, json, createdBy);

            // 清理临时文件
            try {
                Files.deleteIfExists(docPath);
                Files.deleteIfExists(tmpDir);
            } catch (IOException ignored) {
                // 可忽略：临时文件清理失败不影响已生成的构建结果，残留文件位于系统临时目录待回收
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", entity.getId());
            result.put("agentId", entity.getAgentId());
            result.put("agentName", entity.getAgentName());
            result.put("definitionJson", json);
            result.put("status", entity.getStatus());
            result.put("traceabilityWarnings", traceWarnings(entity.getAgentId(), json));
            return ResponseEntity.ok(result);
        } catch (IOException | AgentBuilderService.AgentOperationException | DataAccessException
                 | IllegalArgumentException | NullPointerException e) {
            // 边界兜底：文件落盘（IO）/构建包装/落库（DAO）/上传参数（运行时）
            log.error("Build from doc failed", e);
            return ResponseEntity.internalServerError()
                .body(Map.of("error", e.getMessage()));
        }
    }

    // ── Query ──

    /**
     * 列出所有 agent 定义 
     *
     * @return 返回列表的结果。
     */
    @GetMapping("/list")
    public ResponseEntity<List<Map<String, Object>>> list() {
        List<AgentDefinitionEntity> entities = service.listAll();
        List<Map<String, Object>> result = new ArrayList<>();
        for (AgentDefinitionEntity e : entities) {
            result.add(toSummary(e));
        }
        return ResponseEntity.ok(result);
    }

    /**
     * 获取单个 agent 定义 
     *
     * @param id ID。
     * @return 返回ID对应的结果。
     */
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getById(@PathVariable String id) {
        AgentDefinitionEntity entity = service.getById(id);
        if (entity == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(toDetail(entity));
    }

    // ── Update ──

    /**
     * 更新 agent 定义 JSON 
     *
     * @param id ID。
     * @param req 请求。
     * @return 返回更新的结果。
     */
    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(
            @PathVariable String id, @RequestBody Map<String, String> req) {
        String definitionJson = req.get("definitionJson");
        if (definitionJson == null || definitionJson.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "definitionJson is required"));
        }
        try {
            AgentDefinitionEntity entity = service.update(id, definitionJson);
            Map<String, Object> detail = toDetail(entity);
            detail.put("traceabilityWarnings", traceWarnings(entity.getAgentId(), definitionJson));
            return ResponseEntity.ok(detail);
        } catch (DataAccessException | NoSuchElementException e) {
            // 边界兜底：更新落库（DAO）+ id 不存在
            log.error("Update failed", e);
            return ResponseEntity.internalServerError()
                .body(Map.of("error", e.getMessage()));
        }
    }

    // ── Publish ──

    /**
     * 发布 agent。
     *  body（可选）：{agentName, definitionJson}。definitionJson 非空时后端先落库再发布，
     *  保证发布的是用户编辑后的版本（治"可视化编辑不落库"P0）。缺省时行为不变（发库里现有 def）。 
     *
     * @param id ID。
     * @param req 请求。
     * @return 返回发布的结果。
     */
    @PostMapping("/{id}/publish")
    public ResponseEntity<Map<String, Object>> publish(@PathVariable String id,
            @RequestBody(required = false) Map<String, String> req) {
        try {
            String agentName = req != null ? req.getOrDefault("agentName", null) : null;
            String definitionJson = req != null ? req.get("definitionJson") : null;
            AgentDefinitionEntity entity = service.publish(id, agentName, definitionJson);
            // 碎片自动生成触发（C6）：afterCommit 语义 + 异步 fire-and-forget + 全吞错，
            // 失败绝不影响发布；fragment.autogen.enabled=false（默认）时为空操作。
            fragmentAutogenNotifier.notifyPublished(entity.getAgentId(), entity.getDefinitionJson());
            Map<String, Object> detail = toDetail(entity);
            // 校验实际落库的 def(带 definitionJson 发布时即新版本;缺省发布时为库里现有版本)
            detail.put("traceabilityWarnings", traceWarnings(entity.getAgentId(), entity.getDefinitionJson()));
            return ResponseEntity.ok(detail);
        } catch (AgentBuilderService.AgentOperationException | IllegalStateException
                 | NoSuchElementException | DataAccessException e) {
            // 边界兜底：发布包装（注册/解析失败）+ 自由写作双向护栏（业务拒绝）+ id 不存在 + 最后落库（DAO）
            log.error("Publish failed", e);
            return ResponseEntity.internalServerError()
                .body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 删除 agent 定义：注销注册 + 删定义行 
     *
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        try {
            service.delete(id);
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (IllegalStateException e) {
            // 业务拒绝（如自由写作不可删）→ 409，不是 500。
            // 500 会让前端把它当服务端故障，而这是「按规则不允许」，语义完全不同。
            log.warn("Delete rejected: id={} reason={}", id, e.getMessage());
            return ResponseEntity.status(org.springframework.http.HttpStatus.CONFLICT)
                .body(Map.of("error", e.getMessage() == null ? "不允许删除" : e.getMessage()));
        } catch (DataAccessException | NoSuchElementException e) {
            // 边界兜底：删除落库（DAO）+ id 不存在
            log.error("Delete failed", e);
            return ResponseEntity.internalServerError()
                .body(Map.of("error", e.getMessage()));
        }
    }

    // ── Helpers ──

    /**
     * 溯源契约软警告(dd-溯源修复 Task 6):保存/发布时校验 traceability 声明与渠道一致性,
     * 违约附到保存响应(traceabilityWarnings)+ warn 日志,<b>不拦保存</b>
     * (存量 def 不拦截;硬拦截待配置开关)。校验自身异常也全吞——警告链路绝不能影响保存主链。
     *
     * @param agentId 智能体ID。
     * @param definitionJson 定义JSON。
     * @return 返回链路告警列表的结果。
     */
    private List<String> traceWarnings(String agentId, String definitionJson) {
        try {
            List<String> violations = TraceabilityContractValidator.validate(definitionJson);
            if (!violations.isEmpty()) {
                log.warn("[traceability contract] agentId={} traceability contract soft warning (does not block save): "
                        + "{}", agentId, String.join(" | ", violations));
            }
            return violations;
        } catch (IllegalArgumentException | IllegalStateException e) {
            // 边界兜底：校验器内部已自吞 JSON 解析异常，其余运行期异常（参数/状态）不阻断保存主链
            log.warn("[traceability contract] agentId={} contract validation exception (does not block save): {}",
                agentId, e.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> toSummary(AgentDefinitionEntity e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("agentId", e.getAgentId());
        m.put("agentName", e.getAgentName());
        m.put("reportType", e.getReportType());
        m.put("status", e.getStatus());
        m.put("version", e.getVersion());
        m.put("createdAt", e.getCreatedAt());
        // 自由写作标志（2026-10-09）：列表页要据此禁用「删除」按钮，但 summary 不带 definitionJson，
        // 前端无从判断——在此解析一次给出布尔。判据与后端护栏同源（AgentBuilderService.isFreeWritingJson）。
        m.put("freeWriting", AgentBuilderService.isFreeWritingJson(e.getDefinitionJson()));
        return m;
    }

    private Map<String, Object> toDetail(AgentDefinitionEntity e) {
        Map<String, Object> m = toSummary(e);
        m.put("definitionJson", e.getDefinitionJson());
        m.put("createdBy", e.getCreatedBy());
        m.put("updatedAt", e.getUpdatedAt());
        return m;
    }
}