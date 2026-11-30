/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller.admin;

import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.dto.admin.SkillDetailDto;
import com.wealthpilot.api.dto.admin.SkillImportResultDto;
import com.wealthpilot.api.dto.admin.SkillSummaryDto;
import com.wealthpilot.domain.skill.FileSkillStore;
import com.wealthpilot.domain.skill.SkillZipService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 技能管理 API（重写为文件系统真源，逐端点对齐 Python backend/app/api/admin_skills.py 与
 * frontend/src/api.ts 契约）：SKILL.md 就是运行时真源，写操作成功后
 * agentRuntime.dropAllAgents()（Python runtime.drop_all_agents() 同款），
 * 下一轮 chat 建 agent 时重读技能目录。
 *
 * <ul>
 * <li>GET "" → {"skills":[SkillSummaryDto]}</li>
 * <li>GET /export → 全量 zip（application/zip + Content-Disposition attachment）；
 * GET /{name}/export → 单技能 zip（"export" 为字面量模式，Spring 优先于 /{name} 模板）</li>
 * <li>GET /{name} → SkillDetailDto 裸对象</li>
 * <li>POST {name,description,content} → {name,description,created:true}（slug 不合法 400、已存在 409）</li>
 * <li>PUT /{name}（body 无 name：{description,content}）→ {name,description,updated:true}</li>
 * <li>DELETE /{name} → {name,deleted:true}</li>
 * <li>POST /import?overwrite=true|false → @RequestBody byte[]（Content-Type: application/zip，
 * <b>非 multipart</b>——前端 fetch 裸 body 契约）→ SkillImportResultDto 裸对象；
 * 空体/超 20MB/坏 zip/zip-slip → 400（SkillZipService 内校验，advice 映射）</li>
 * </ul>
 *
 * <p>400/404/409 语义由 domain/skill 三异常承载（SkillValidation/NotFound/Conflict），
 * GlobalExceptionHandler 已映射，detail 文案与 Python 逐字一致，控制器无需 try/catch。</p>
 *
 * @since 0.1.0
 */
@RestController
@RequestMapping("/api/admin/skills")
@RequiredArgsConstructor
public class SkillAdminController {
    private static final MediaType APPLICATION_ZIP = MediaType.parseMediaType("application/zip");

    private final FileSkillStore fileSkillStore;
    private final SkillZipService skillZipService;
    private final AgentRuntime agentRuntime;

    /**
     * Python list_skills：{"skills": [_list_one(d) ...]}（按目录名排序，store 内保证）
     */
    @GetMapping
    public Map<String, Object> list() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("skills", fileSkillStore.list().stream().map(SkillSummaryDto::from).toList());
        return body;
    }

    /**
     * Python export_all_skills：无可导出技能 → 404 "没有可导出的技能"（store 抛 NotFound）
     *
     * @return result
     */
    @GetMapping("/export")
    public ResponseEntity<byte[]> exportAll() {
        return zipResponse("skills-export.zip", skillZipService.exportAll());
    }

    /**
     * Python get_skill：详情裸对象 {name,description,content}（404 "技能不存在"）
     *
     * @param name name
     * @return result
     */
    @GetMapping("/{name}")
    public SkillDetailDto get(@PathVariable String name) {
        return SkillDetailDto.from(fileSkillStore.get(name));
    }

    /**
     * Python export_skill：单技能 zip，文件名 {slug}.zip（slug 校验在 exportOne 内）
     *
     * @param name name
     * @return result
     */
    @GetMapping("/{name}/export")
    public ResponseEntity<byte[]> exportOne(@PathVariable String name) {
        byte[] zip = skillZipService.exportOne(name);

        // Python: slug = _validate_slug(name) 后 f"{slug}.zip"——同一归一化（validateSlug 已 public）
        return zipResponse(FileSkillStore.validateSlug(name) + ".zip", zip);
    }

    /**
     * Python create_skill：name/description 必填（str(payload.get(x) or "").strip()）→
     * _validate_slug（400）→ 已存在（409）→ 写 SKILL.md → drop_all_agents →
     * {"name":slug,"description":...,"created":True}。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> payload) {
        String name = AdminPayloads.str(payload.get("name")).strip();
        String description = AdminPayloads.str(payload.get("description")).strip();
        String content = AdminPayloads.str(payload.get("content")).strip();
        if (name.isEmpty() || description.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name 和 description 必填");
        }
        String slug = fileSkillStore.create(name, description, content);
        agentRuntime.dropAllAgents(); // Python: 下一次建 agent 时重读技能目录
        return writeResult(slug, description, "created");
    }

    /**
     * Python update_skill：body 无 name（{description,content}）。校验顺序对齐 Python：
     * _validate_slug（400）→ SKILL.md 缺失（404）→ description 必填（400）→ 写回 → drop_all_agents。
     */
    @PutMapping("/{name}")
    public Map<String, Object> update(@PathVariable String name, @RequestBody Map<String, Object> payload) {
        String slug = FileSkillStore.validateSlug(name);      // Python 第一步：slug 400
        fileSkillStore.get(slug);                             // Python 第二步：md.is_file() 404（副作用读文件，管理页代价可忽略）
        String description = AdminPayloads.str(payload.get("description")).strip();
        String content = AdminPayloads.str(payload.get("content")).strip();
        if (description.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "description 必填");
        }
        fileSkillStore.update(slug, description, content);
        agentRuntime.dropAllAgents();
        return writeResult(slug, description, "updated");
    }

    /**
     * Python delete_skill：rmtree + drop_all_agents → {"name":slug,"deleted":True}（404 由 store 抛）
     */
    @DeleteMapping("/{name}")
    public Map<String, Object> delete(@PathVariable String name) {
        String slug = fileSkillStore.delete(name);
        agentRuntime.dropAllAgents();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", slug);
        body.put("deleted", true);
        return body;
    }

    /**
     * Python import_skills：body 为裸 zip 字节（非 multipart）；overwrite 查询参数缺省 false。
     * 空体/超 20MB（400 语义，Python 413）/坏 zip/zip-slip/条目超限 → SkillValidationException → 400；
     * 仅当 imported 非空才 drop_all_agents（Python if imported: 同款）。
     *
     * @param false false
     * @return result
     */
    @PostMapping("/import")
    public SkillImportResultDto importZip(@RequestBody(required = false) byte[] body,
                                          @RequestParam(defaultValue = "false") boolean overwrite) {
        // required=false：空请求体 → null → importZip 抛 "请求体为空（应为 zip 文件）" 400
        // （required=true 时 Spring 会在进入控制器前抛 HttpMessageNotReadableException → 500，语义不对）
        SkillZipService.ImportResult result = skillZipService.importZip(body, overwrite);
        if (!result.imported().isEmpty()) {
            agentRuntime.dropAllAgents();
        }
        return SkillImportResultDto.from(result);
    }

    /**
     * Python create/update 成功体：{"name":slug,"description":...,"created"|"updated":True}
     */
    private static Map<String, Object> writeResult(String slug, String description, String flagKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", slug);
        body.put("description", description);
        body.put(flagKey, true);
        return body;
    }

    /**
     * Python _zip_response：media_type=application/zip + Content-Disposition attachment
     *
     * @param filename filename
     * @param zip zip
     * @return result
     */
    private static ResponseEntity<byte[]> zipResponse(String filename, byte[] zip) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(APPLICATION_ZIP)
                .body(zip);
    }
}
