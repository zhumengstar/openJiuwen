/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.skill.FileSkillStore;
import com.wealthpilot.domain.skill.SkillZipService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SkillAdminController 契约测试：@TempDir 作 skills-dir，真实构造 FileSkillStore + SkillZipService
 * （文件系统真源，非 mock），AgentRuntime 用 mock 验证 dropAllAgents 触发。断言 JSON 键与包装形状、
 * slug 归一化、400/404/409、zip 导出（application/zip + Content-Disposition）、
 * import 裸 byte[]（application/zip，非 multipart）与 overwrite/skipped 语义、zip-slip 拒绝。
 */
class SkillAdminControllerContractTest {
    private static final ObjectMapper SNAKE_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    @TempDir
    Path skillsDir;

    private AgentRuntime runtime;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        WealthpilotProperties properties = new WealthpilotProperties();
        properties.getAgent().setSkillsDir(skillsDir.toString());
        FileSkillStore store = new FileSkillStore(properties);
        SkillZipService zipService = new SkillZipService(store);
        runtime = mock(AgentRuntime.class);
        SkillAdminController controller = new SkillAdminController(store, zipService, runtime);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(
                        new ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(SNAKE_MAPPER))
                .build();
    }

    // ---------- helpers ----------

    private void writeSkill(String slug, String name, String description, String body) throws Exception {
        Path dir = skillsDir.resolve(slug);
        Files.createDirectories(dir);
        String md = "---\nname: " + name + "\ndescription: " + description + "\n---\n\n" + body + "\n";
        Files.writeString(dir.resolve("SKILL.md"), md, StandardCharsets.UTF_8);
    }

    private Map<String, Object> body(MvcResult result) throws Exception {
        return SNAKE_MAPPER.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8), MAP_TYPE);
    }

    /**
     * List&lt;Map&gt; 下转型：先断言再 {@link Class#cast}（无裸强转表达式），逐项重建为键 String 的 Map
     *
     * @param value value
     * @return result
     */
    private static List<Map<String, Object>> listOfMaps(Object value) {
        assertThat(value).isInstanceOf(List.class);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : List.class.cast(value)) {
            Map<?, ?> raw = Map.class.cast(item);
            Map<String, Object> row = new LinkedHashMap<>();
            raw.forEach((k, v) -> row.put(String.valueOf(k), v));
            out.add(row);
        }
        return out;
    }

    /**
     * Number 下转型：先断言再 {@link Class#cast}（无裸强转表达式）
     *
     * @param value value
     * @return result
     */
    private static Number asNumber(Object value) {
        assertThat(value).isInstanceOf(Number.class);
        return Number.class.cast(value);
    }

    private String json(Object value) throws Exception {
        return SNAKE_MAPPER.writeValueAsString(value);
    }

    /**
     * 构造 zip 字节（entries: 条目名 → 内容），DEFLATE 压缩
     *
     * @param entries entries
     * @return result
     * @throws Exception when error
     */
    private static byte[] zip(Map<String, String> entries) throws Exception {
        ByteArrayOutputStream bytesOut = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytesOut)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return bytesOut.toByteArray();
    }

    // ---------- GET list ----------

    @Test
    void list_wrapsSkillsWithSummaryShape() throws Exception {
        writeSkill("alpha", "Alpha 技能", "第一个", "body-a");
        writeSkill("beta", "Beta 技能", "第二个", "body-b");

        MvcResult result = mockMvc.perform(get("/api/admin/skills")).andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("skills");
        List<Map<String, Object>> skills = listOfMaps(body.get("skills"));
        assertThat(skills).hasSize(2);
        Map<String, Object> first = skills.get(0);
        assertThat(first.keySet()).containsExactly("name", "description", "dir", "mtime");
        assertThat(first.get("name")).isEqualTo("Alpha 技能");
        assertThat(first.get("description")).isEqualTo("第一个");
        assertThat(first.get("dir")).isEqualTo("alpha"); // dir = 目录名字符串（getFileName）
        assertThat(asNumber(first.get("mtime")).longValue()).isGreaterThan(0L);
        assertThat(skills.get(1).get("dir")).isEqualTo("beta"); // 按目录名排序
    }

    // ---------- GET detail ----------

    @Test
    void get_returnsBareDetail() throws Exception {
        writeSkill("gamma", "Gamma", "描述文本", "正文内容行");

        MvcResult result = mockMvc.perform(get("/api/admin/skills/gamma"))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("name", "description", "content");
        assertThat(body.get("name")).isEqualTo("Gamma");
        assertThat(body.get("description")).isEqualTo("描述文本");

        // Python parts[2].lstrip("\n")：仅剥前导换行，正文尾部换行原样保留
        assertThat(body.get("content")).isEqualTo("正文内容行\n");
    }

    @Test
    void get_missing_returns404() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/admin/skills/nope"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("技能不存在");
    }

    @Test
    void get_invalidSlug_returns400() throws Exception {
        // "bad..name"：归一化后仍含 "."，不匹配 ^[a-z0-9][a-z0-9-]*$ → 400
        // （注意 "BAD NAME" 会被归一化成合法 slug "bad-name"，不能作为 400 向量）
        MvcResult result = mockMvc.perform(get("/api/admin/skills/bad..name"))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(String.valueOf(body(result).get("detail"))).startsWith("技能名不合法");
    }

    // ---------- POST create ----------

    @Test
    void create_success_writesFileAndDropsAgents() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "new-skill");
        payload.put("description", "  新技能描述  ");
        payload.put("content", "正文");

        MvcResult result = mockMvc.perform(post("/api/admin/skills")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("name", "description", "created");
        assertThat(body.get("name")).isEqualTo("new-skill");
        assertThat(body.get("description")).isEqualTo("新技能描述"); // strip
        assertThat(body.get("created")).isEqualTo(true);
        assertThat(Files.isRegularFile(skillsDir.resolve("new-skill").resolve("SKILL.md"))).isTrue();
        verify(runtime).dropAllAgents();
    }

    @Test
    void create_normalizesSlug() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "My Skill_1");
        payload.put("description", "d");
        payload.put("content", "c");

        MvcResult result = mockMvc.perform(post("/api/admin/skills")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk()).andReturn();

        // Python _validate_slug：strip → lower → _/空格 转 -
        assertThat(body(result).get("name")).isEqualTo("my-skill-1");
        assertThat(Files.isDirectory(skillsDir.resolve("my-skill-1"))).isTrue();
    }

    @Test
    void create_missingRequired_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/skills")
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("name", "x"))))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("name 和 description 必填");
        verify(runtime, never()).dropAllAgents();
    }

    @Test
    void create_invalidSlug_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/skills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "../evil", "description", "d"))))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(String.valueOf(body(result).get("detail"))).startsWith("技能名不合法");
        verify(runtime, never()).dropAllAgents();
    }

    @Test
    void create_existing_returns409() throws Exception {
        writeSkill("dup", "Dup", "d", "b");

        MvcResult result = mockMvc.perform(post("/api/admin/skills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "dup", "description", "d"))))
                .andExpect(status().isConflict()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("技能已存在：dup");
        verify(runtime, never()).dropAllAgents();
    }

    // ---------- PUT update ----------

    @Test
    void update_success_rewritesAndDropsAgents() throws Exception {
        writeSkill("delta", "Delta", "旧描述", "旧正文");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("description", "  新描述  ");
        payload.put("content", "新正文");

        MvcResult result = mockMvc.perform(put("/api/admin/skills/delta")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("name", "description", "updated");
        assertThat(body.get("name")).isEqualTo("delta");
        assertThat(body.get("description")).isEqualTo("新描述");
        assertThat(body.get("updated")).isEqualTo(true);
        String md = Files.readString(skillsDir.resolve("delta").resolve("SKILL.md"), StandardCharsets.UTF_8);
        assertThat(md).contains("新正文").doesNotContain("旧正文");
        verify(runtime).dropAllAgents();
    }

    @Test
    void update_missing_returns404() throws Exception {
        MvcResult result = mockMvc.perform(put("/api/admin/skills/ghost")
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("description", "d"))))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("技能不存在");
        verify(runtime, never()).dropAllAgents();
    }

    @Test
    void update_missingDescription_returns400() throws Exception {
        writeSkill("eps", "Eps", "d", "b");

        MvcResult result = mockMvc.perform(put("/api/admin/skills/eps")
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("content", "x"))))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("description 必填");
        verify(runtime, never()).dropAllAgents();
    }

    // ---------- DELETE ----------

    @Test
    void delete_success_removesDirAndDropsAgents() throws Exception {
        writeSkill("zeta", "Zeta", "d", "b");

        MvcResult result = mockMvc.perform(delete("/api/admin/skills/zeta"))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("name", "deleted");
        assertThat(body.get("name")).isEqualTo("zeta");
        assertThat(body.get("deleted")).isEqualTo(true);
        assertThat(Files.exists(skillsDir.resolve("zeta"))).isFalse();
        verify(runtime).dropAllAgents();
    }

    @Test
    void delete_missing_returns404() throws Exception {
        MvcResult result = mockMvc.perform(delete("/api/admin/skills/none"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("技能不存在");
        verify(runtime, never()).dropAllAgents();
    }

    // ---------- export ----------

    @Test
    void exportAll_returnsZipAttachment() throws Exception {
        writeSkill("s1", "S1", "d1", "b1");
        writeSkill("s2", "S2", "d2", "b2");

        MvcResult result = mockMvc.perform(get("/api/admin/skills/export"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"skills-export.zip\""))
                .andReturn();
        assertThat(result.getResponse().getContentType()).isEqualTo("application/zip");
        byte[] zipBytes = result.getResponse().getContentAsByteArray();

        // 断言导出的确是合法 zip 且条目为 <slug>/SKILL.md 结构（Python _zip_skill_dirs 同款条目名）
        List<String> entryNames = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryNames.add(entry.getName());
            }
        }
        assertThat(entryNames).contains("s1/SKILL.md", "s2/SKILL.md");
    }

    @Test
    void exportAll_empty_returns404() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/admin/skills/export"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("没有可导出的技能");
    }

    @Test
    void exportOne_returnsNamedZip() throws Exception {
        writeSkill("solo", "Solo", "d", "b");

        MvcResult result = mockMvc.perform(get("/api/admin/skills/solo/export"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"solo.zip\""))
                .andReturn();
        assertThat(result.getResponse().getContentType()).isEqualTo("application/zip");
    }

    @Test
    void exportOne_missing_returns404() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/admin/skills/none/export"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("技能不存在");
    }

    // ---------- import ----------

    @Test
    void import_newSkill_importsAndDropsAgents() throws Exception {
        byte[] zip = zip(Map.of("imp-skill/SKILL.md", "---\nname: Imp\ndescription: d\n---\n\nbody\n"));

        MvcResult result = mockMvc.perform(post("/api/admin/skills/import")
                        .contentType("application/zip").content(zip))
                .andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("imported", "skipped");
        assertThat(body.get("imported")).isEqualTo(List.of("imp-skill"));
        assertThat(body.get("skipped")).isEqualTo(List.of());
        assertThat(Files.isRegularFile(skillsDir.resolve("imp-skill").resolve("SKILL.md"))).isTrue();
        verify(runtime).dropAllAgents();
    }

    @Test
    void import_existingSkippedWithoutOverwrite() throws Exception {
        writeSkill("exist", "Exist", "old", "old-body");
        byte[] zip = zip(Map.of("exist/SKILL.md", "---\nname: New\ndescription: d\n---\n\nnew-body\n"));

        MvcResult result = mockMvc.perform(post("/api/admin/skills/import")
                        .contentType("application/zip").content(zip))
                .andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.get("imported")).isEqualTo(List.of());
        assertThat(body.get("skipped")).isEqualTo(List.of("exist"));

        // 未覆盖：原文件不动，且不触发 dropAllAgents（imported 为空）
        String md = Files.readString(skillsDir.resolve("exist").resolve("SKILL.md"), StandardCharsets.UTF_8);
        assertThat(md).contains("old-body");
        verify(runtime, never()).dropAllAgents();
    }

    @Test
    void import_overwriteReplaces() throws Exception {
        writeSkill("ow", "OW", "old", "old-body");
        byte[] zip = zip(Map.of("ow/SKILL.md", "---\nname: OW\ndescription: d\n---\n\nreplaced-body\n"));

        MvcResult result = mockMvc.perform(post("/api/admin/skills/import?overwrite=true")
                        .contentType("application/zip").content(zip))
                .andExpect(status().isOk()).andReturn();

        assertThat(body(result).get("imported")).isEqualTo(List.of("ow"));
        String md = Files.readString(skillsDir.resolve("ow").resolve("SKILL.md"), StandardCharsets.UTF_8);
        assertThat(md).contains("replaced-body").doesNotContain("old-body");
        verify(runtime).dropAllAgents();
    }

    @Test
    void import_emptyBody_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/skills/import")
                        .contentType("application/zip").content(new byte[0]))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("请求体为空（应为 zip 文件）");
        verify(runtime, never()).dropAllAgents();
    }

    @Test
    void import_notAZip_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/skills/import")
                        .contentType("application/zip")
                        .content("this is not a zip file at all".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("不是有效的 zip 文件");
    }

    @Test
    void import_zipSlip_returns400() throws Exception {
        byte[] zip = zip(Map.of("../evil/SKILL.md", "---\nname: x\ndescription: d\n---\n\nb\n"));

        MvcResult result = mockMvc.perform(post("/api/admin/skills/import")
                        .contentType("application/zip").content(zip))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(String.valueOf(body(result).get("detail"))).contains("不安全路径");
        verify(runtime, never()).dropAllAgents();
    }
}
