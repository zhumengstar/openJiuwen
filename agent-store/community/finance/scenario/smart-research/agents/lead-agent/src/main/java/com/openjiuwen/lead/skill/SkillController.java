/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.skill;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.skill.SkillValidator;
import com.openjiuwen.lead.orchestrator.RegistryService;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.MinioException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Skill 管理 Controller（批次C + C17 热加载）。/api/skills CRUD + download + publish/unpublish。
 * 文件存 MinIO（bucket=skills），元数据入库。
 * publish/unpublish 后通知绑定的子 Agent 热加载（C17，经 RegistryService 拿 endpoint → POST /internal/skills/refresh）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/skills")
public class SkillController {
    private static final Logger log = LoggerFactory.getLogger(SkillController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SkillRepository repo;
    private final MinioClient minio;
    private final String bucket;
    private final RegistryService registry;

    /** 必带 skill.schema.yaml 的 skill 名前缀（账10 §11#4/R6 上传闸；逗号分隔，声明驱动可扩）。 */
    private final Set<String> schemaRequiredPrefixes;

    /** scene 前缀集（账10 §11#5/R8 撞词对账的跨场景判定基准；逗号分隔）。 */
    private final Set<String> scenePrefixes;

    /** 技能工作台服务地址（经环境变量 SKILL_WORKBENCH_BASE_URL 注入）。 */
    private final String workbenchBaseUrl;

    // 带超时：通知挂死/掉线的子 Agent 时快速失败，不拖垮 upload/publish 请求（裸 RestTemplate 连接与读超时均无限）
    private final RestTemplate rest = createRestTemplate();

    // 拉 workbench 生成产物用更宽的超时（zip 可能数 MB；生成服务偶发慢）
    private final RestTemplate wbRest = createWbRestTemplate();

    public SkillController(SkillRepository repo, MinioClient minio,
                           @Value("${minio.bucket:skills}") String bucket,
                           RegistryService registry,
                           @Value(
                                   "${agent.skill-schema-required-prefixes:due-diligence-,edd-}")
                                   String schemaRequiredPrefixes,
                           @Value(
                                   "${agent.skill-scene-prefixes:edd-,due-diligence-,tender-,ivr-}")
                                   String scenePrefixes,
                           @Value("${skill-workbench.base-url:}") String workbenchBaseUrl) {
        this.repo = repo;
        this.minio = minio;
        this.bucket = bucket;
        this.registry = registry;
        this.schemaRequiredPrefixes = splitPrefixes(schemaRequiredPrefixes,
                SkillValidator.DEFAULT_SCHEMA_REQUIRED_PREFIXES);
        this.scenePrefixes = splitPrefixes(scenePrefixes, SkillValidator.DEFAULT_SCENE_PREFIXES);
        this.workbenchBaseUrl = workbenchBaseUrl;
    }

    private static RestTemplate createRestTemplate() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(3_000);   // 子 agent 掉线快速失败
        f.setReadTimeout(5_000);      // 挂死进程不拖垮上传/发布请求
        return new RestTemplate(f);
    }

    private static RestTemplate createWbRestTemplate() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(10_000);
        f.setReadTimeout(60_000);     // 大 zip 拉取留余量
        return new RestTemplate(f);
    }

    /**
     * "a-,b-" → {a-, b-}（空白项剔除；整串空白=未配置 → 缺省集）。 
     *
     * @param csv CSV。
     * @param defaults 默认值。
     * @return 返回处理结果。
     */
    private static Set<String> splitPrefixes(String csv, Set<String> defaults) {
        if (csv == null || csv.isBlank()) {
            return defaults;
        }
        return Arrays.stream(csv.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    /**
     * 列表。 
     *
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list() {
        return repo.findAll().stream().map(this::toView).toList();
    }

    /**
     * skill-workbench 前端嵌入地址（SkillManage iframe src + ChapterBatchCard「去创建写作技能」外链）。
     * 值来自 skill-workbench.base-url（env SKILL_WORKBENCH_BASE_URL 可覆盖），前端运行时 fetch 本接口取，
     * 不再硬编码进前端 bundle——改地址改 env + force-recreate 即可，无需重建镜像。
     *
     * @return 返回处理结果。
     */
    @GetMapping("/workbench-config")
    public Map<String, String> workbenchConfig() {
        return Map.of("baseUrl", workbenchBaseUrl);
    }

    /**
     * 上传（压缩包 + 元数据）。multipart/form-data。publish=true 时上传即发布（缺省 false，行为不变）。 
     *
     * @param file 文件。
     * @param name 名称。
     * @param options 可选元数据（description / skillNameCn / agentIds / publish）。
     * @return 返回上传的结果。
     * @throws MinioException MinIO 服务端错误。
     * @throws IOException 读取上传流或 ZIP 结构失败。
     * @throws InvalidKeyException MinIO 签名密钥非法。
     * @throws NoSuchAlgorithmException MinIO 签名算法不可用。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam("name") String name,
            @ModelAttribute SkillUploadOptions options)
            throws MinioException, IOException, InvalidKeyException, NoSuchAlgorithmException {
        // 校验压缩包格式
        String filename = file.getOriginalFilename();
        if (filename == null || (!filename.endsWith(".zip") && !filename.endsWith(".tar.gz") && !filename.endsWith(
                ".tgz"))) {
            throw new IllegalArgumentException("请上传压缩包（.zip / .tar.gz）");
        }
        return doUpload(new SkillUploadRequest(file.getBytes(), name, options.getDescription(),
                options.getSkillNameCn(), options.getAgentIds(), options.isPublish()));
    }

    /**
     * 上传主干（multipart 上传 / workbench 导入 / 自由写作预置种子化三方共用）：
     * 校验 SKILL.md → 包结构闸 → 撞词闸 → MinIO → 入库 → 发布通知。
     * formName 为空时取 SKILL.md frontmatter 的 name（import-from-workbench 不传表单名）。
     * public 供 {@link com.openjiuwen.lead.admin.agentbuilder.FreeWritingPresetSeeder} 走同一管线
     * （种子文件与手工上传的落地方式一致，闸与热加载零分叉）。
     *
     * @param request 上传入参。
     * @return 返回处理结果。
     * @throws MinioException MinIO 服务端错误。
     * @throws IOException 读取 ZIP 结构失败。
     * @throws InvalidKeyException MinIO 签名密钥非法。
     * @throws NoSuchAlgorithmException MinIO 签名算法不可用。
     */
    public Map<String, Object> doUpload(SkillUploadRequest request)
            throws MinioException, IOException, InvalidKeyException, NoSuchAlgorithmException {
        byte[] zipBytes = request.zipBytes();
        String formName = request.formName();
        // 校验 SKILL.md 规范：解压找 SKILL.md + parse frontmatter（name/description/when_to_use）
        SkillManifestParsed manifest = validateSkillPackage(zipBytes, formName);
        String name = (formName == null || formName.isBlank()) ? manifest.name : formName;
        log.info("Skill validated: {} (SKILL.md found, name={}, desc={})", name, manifest.name, manifest.description);

        // 账10 上传闸（范式 §11#4/#5，R6/R8 机器闸；parse 预览端点不接，落 MinIO 前拒绝=零残留）
        applyUploadGates(name, manifest, zipBytes);

        // 存 MinIO
        String objectKey = storeZipToMinio(name, zipBytes);

        // 元数据入库（description 取 SKILL.md 优先，表单 fallback；when_to_use 不入库，
        // agent-core 加载 SKILL.md 时自取）
        SkillEntity entity = persistUploadedSkill(request, manifest, name, objectKey, zipBytes.length);
        log.info("Skill uploaded: {} ({} bytes) → MinIO {}/{} (status={})", name, zipBytes.length, bucket, objectKey,
                entity.getStatus());
        // 覆盖上传已发布技能 / 上传即发布：内容已变，通知绑定子 Agent 热加载（与 publish 端点同款；
        // lead 每请求从 MinIO 现下载无需通知；通知失败仅 warn 不阻断上传）
        if ("published".equals(entity.getStatus())) {
            notifyAgents(entity, "publish");
        }
        return toView(entity);
    }

    /**
     * 上传闸段（G.MET.01 自 doUpload 拆出，语句顺序/条件/副作用不变）：
     * 包结构闸（R6）+ frontmatter 触发词撞词闸（R8），不过闸抛 IllegalArgumentException。
     *
     * @param name 名称。
     * @param manifest frontmatter 解析结果。
     * @param zipBytes ZIP字节。
     * @throws IOException 读取 ZIP 条目失败。
     */
    private void applyUploadGates(String name, SkillManifestParsed manifest, byte[] zipBytes) throws IOException {
        List<String> entryNames = zipEntryNames(zipBytes);
        List<String> packageErrors = SkillValidator.validatePackageEntries(name, entryNames, schemaRequiredPrefixes);
        if (!packageErrors.isEmpty()) {
            log.warn("Skill upload rejected (package gate): {} - {}", name, packageErrors);
            throw new IllegalArgumentException("压缩包结构校验未过：" + String.join("；", packageErrors));
        }
        List<SkillValidator.SkillDescription> existing = repo.findAll().stream()
                .map(e -> new SkillValidator.SkillDescription(e.getName(), e.getDescription()))
                .toList();
        List<String> collisions = SkillValidator.checkTriggerCollision(name, manifest.description, existing,
                scenePrefixes);
        if (!collisions.isEmpty()) {
            log.warn("Skill upload rejected (trigger collision): {} - {}", name, collisions);
            throw new IllegalArgumentException("frontmatter 触发词撞词校验未过：" + String.join("；", collisions));
        }
    }

    /**
     * MinIO 存储段（G.MET.01 自 doUpload 拆出，语句顺序/条件/副作用不变）：
     * zip 字节流写入 bucket/{name}.zip。
     *
     * @param name 名称。
     * @param zipBytes ZIP字节。
     * @return 返回对象键。
     * @throws MinioException MinIO 服务端错误。
     * @throws IOException 写入对象流失败。
     * @throws InvalidKeyException MinIO 签名密钥非法。
     * @throws NoSuchAlgorithmException MinIO 签名算法不可用。
     */
    private String storeZipToMinio(String name, byte[] zipBytes)
            throws MinioException, IOException, InvalidKeyException, NoSuchAlgorithmException {
        String objectKey = name + ".zip";
        try (InputStream in = new ByteArrayInputStream(zipBytes)) {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(bucket).object(objectKey)
                    .stream(in, zipBytes.length, -1)
                    .contentType("application/zip")
                    .build());
        }
        return objectKey;
    }

    /**
     * 元数据入库段（G.MET.01/G.DCL.02 自 doUpload 拆出，语句顺序/条件/副作用不变）：
     * description 取 SKILL.md 优先、表单 fallback；勾选发布=上传即发布；
     * 未勾选且新技能=草稿；未勾选且已有状态=保持原状态。
     *
     * @param request 上传入参。
     * @param manifest frontmatter 解析结果。
     * @param name 名称。
     * @param objectKey MinIO 对象键。
     * @param fileSize 文件字节数。
     * @return 返回入库后的实体。
     */
    private SkillEntity persistUploadedSkill(SkillUploadRequest request, SkillManifestParsed manifest,
            String name, String objectKey, long fileSize) {
        SkillEntity entity = repo.findById(name).orElseGet(SkillEntity::new);
        entity.setName(name);
        String description = request.description();
        entity.setDescription(fitDescription(manifest.description != null ? manifest.description : description));
        String skillNameCn = request.skillNameCn();
        if (skillNameCn != null && !skillNameCn.isBlank()) {
            entity.setSkillNameCn(skillNameCn);
        }
        entity.setAgentIds(request.agentIds());
        entity.setFilePath("minio://" + bucket + "/" + objectKey);
        entity.setFileSize(fileSize);
        if (request.isPublish()) {
            entity.setStatus("published");          // 弹窗勾选"立即发布"：上传即发布
        } else if (entity.getStatus() == null) {
            entity.setStatus("draft");              // 缺省行为不变：新技能草稿
        } else {
            // 未勾选"立即发布"且已有状态（覆盖上传已发布技能）：保持原状态（G.CTL.02 补全 else，行为不变）
            log.debug("Skill {} re-uploaded without publish flag, keeping status {}", name, entity.getStatus());
        }
        repo.save(entity);
        return entity;
    }

    /**
     * DB {@code skill.description} 列（{@code @Column length=512}）边界收敛。
     * 
     * <p>frontmatter {@code description} 是给 agent-core 运行时技能匹配用的长文本（真实读的是
     * zip 里的 SKILL.md），入库列仅作管理面展示元数据——两者同名不同物。历史坑：预置种子
     * consulting-analysis 的 frontmatter 描述 636 字 > 512，INSERT 直接 Data truncation 炸掉
     * （该 zip 当年在灰度走直传 MinIO+SQL 落地，从未过本管线，超长一直潜伏）。超长截断到
     * 512，展示用途无损，运行时行为零影响。
     *
     * @param desc 描述。
     * @return 返回处理结果。
     */
    static String fitDescription(String desc) {
        if (desc == null) {
            return "";
        }
        return desc.length() <= 512 ? desc : desc.substring(0, 512);
    }

    /** import-from-workbench 请求体：skills=workbench 技能 id 列表（name 可省，取 SKILL.md frontmatter）。 */
    public static class ImportFromWorkbenchReq {
        /**
         * skills 字段。
         */
        private List<WorkItem> skills;

        /**
         * 技能名称中文。
         */
        private String skillNameCn;

        /**
         * 智能体ID列表。
         */
        private String agentIds;

        /**
         * 发布。
         */
        @JsonProperty("publish")
        private boolean isPublish;

        // --- getter/setter ---
        public List<WorkItem> getSkills() {
            return skills;
        }
        public void setSkills(List<WorkItem> skills) {
            this.skills = skills;
        }
        public String getSkillNameCn() {
            return skillNameCn;
        }
        public void setSkillNameCn(String skillNameCn) {
            this.skillNameCn = skillNameCn;
        }
        public String getAgentIds() {
            return agentIds;
        }
        public void setAgentIds(String agentIds) {
            this.agentIds = agentIds;
        }
        public boolean isPublish() {
            return isPublish;
        }
        public void setPublish(boolean isPublish) {
            this.isPublish = isPublish;
        }

        /**
         * WorkItem 定义。
         */
        public static class WorkItem {
            /**
             * ID。
             */
            private String id;

            /**
             * 名称。
             */
            private String name;

            // --- getter/setter ---
            public String getId() {
                return id;
            }
            public void setId(String id) {
                this.id = id;
            }
            public String getName() {
                return name;
            }
            public void setName(String name) {
                this.name = name;
            }
        }
    }

    /** 手工上传的可选元数据（multipart 表单绑定；publish 缺省 false，行为不变）。 */
    public static class SkillUploadOptions {
        /**
         * 描述。
         */
        private String description;

        /**
         * 技能名称中文。
         */
        private String skillNameCn;

        /**
         * 智能体ID列表。
         */
        private String agentIds;

        /**
         * 发布。
         */
        private boolean isPublish;

        // --- getter/setter ---
        public String getDescription() {
            return description;
        }
        public void setDescription(String description) {
            this.description = description;
        }
        public String getSkillNameCn() {
            return skillNameCn;
        }
        public void setSkillNameCn(String skillNameCn) {
            this.skillNameCn = skillNameCn;
        }
        public String getAgentIds() {
            return agentIds;
        }
        public void setAgentIds(String agentIds) {
            this.agentIds = agentIds;
        }
        public boolean isPublish() {
            return isPublish;
        }
        public void setPublish(boolean isPublish) {
            this.isPublish = isPublish;
        }
    }

    /**
     * 上传主干入参（multipart 上传 / workbench 导入 / 种子化共用）。
     *
     * @param zipBytes ZIP字节。
     * @param formName 表单名称。
     * @param description 描述。
     * @param skillNameCn 技能名称中文。
     * @param agentIds 智能体ID列表。
     * @param isPublish 发布。
     */
    public record SkillUploadRequest(byte[] zipBytes, String formName, String description,
            String skillNameCn, String agentIds, boolean isPublish) {
    }

    /**
     * 从 skill-workbench 导入生成产物（Skill 管理页「Skill 创建」iframe 回传）：
     * 内网拉 export zip → 剥顶级目录重打包为平铺结构（workbench zip 全部嵌套一层 {name}/...，
     * 而包结构闸要求 skill.schema.yaml 平铺 zip 根）→ 走 doUpload 同一管线（闸/覆盖/发布语义与手工上传一致）。
     * 逐项独立成败，不相互阻断。
     *
     * @param req 请求。
     * @return 返回处理结果。
     */
    @PostMapping("/import-from-workbench")
    public List<Map<String, Object>> importFromWorkbench(@RequestBody ImportFromWorkbenchReq req) {
        List<Map<String, Object>> results = new ArrayList<>();
        if (req == null || req.getSkills() == null || req.getSkills().isEmpty()) {
            throw new IllegalArgumentException("skills 不能为空");
        }
        // skillNameCn 仅单技能导入时有意义（批量逐章各自中文名在 workbench 侧）
        String cn = req.getSkills().size() == 1 ? req.getSkillNameCn() : null;
        for (ImportFromWorkbenchReq.WorkItem item : req.getSkills()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", item.getId());
            r.put("name", item.getName());
            try {
                byte[] body = wbRest.getForObject(
                        workbenchBaseUrl + "/api/bootstrap/skills/" + item.getId() + "/export?format=md", byte[].class);
                if (body == null || body.length == 0) {
                    throw new IllegalStateException("workbench 返回空包");
                }
                byte[] zipBytes = isZip(body) ? repackageFlat(body) : wrapMarkdownAsZip(body);
                Map<String, Object> view = doUpload(new SkillUploadRequest(zipBytes, item.getName(), null, cn,
                        req.getAgentIds(), req.isPublish()));
                r.put("ok", true);
                r.put("status", view.get("status"));
                r.put("name", view.get("name"));
            } catch (RestClientException | IllegalStateException | IllegalArgumentException | DataAccessException
                    | MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException e) {
                // 边界兜底：跨服务拉取 + 重打包 + 上传混合，异常族不唯一
                log.warn("import-from-workbench failed for {}: {}", item.id, e.getMessage());
                r.put("ok", false);
                r.put("message", e.getMessage());
            }
            results.add(r);
        }
        return results;
    }

    /**
     * zip 魔数判定（PK\x03\x04）。 
     *
     * @param b 参数 b。
     * @return 返回布尔结果。
     */
    private static boolean isZip(byte[] b) {
        return b.length > 3 && b[0] == 'P' && b[1] == 'K';
    }

    /**
     * 剥顶级目录重打包：workbench 导出 zip 全部 entry 嵌套同一 {name}/ 前缀，
     * 剥掉后 SKILL.md / skill.schema.yaml / references/* 平铺到根（恰好过包结构闸）。
     * entry 无共享单一顶级前缀（已是平铺或多顶级目录）时原样返回，交给结构闸报人话错误。
     *
     * @param zipBytes ZIP字节。
     * @return 返回处理结果。
     * @throws IOException ZIP 读取/重打包失败。
     */
    private static byte[] repackageFlat(byte[] zipBytes) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) {
                    continue;
                }
                entries.put(e.getName(), zis.readAllBytes());
            }
        }
        if (entries.isEmpty()) {
            return zipBytes;
        }
        String prefix = commonTopPrefix(entries.keySet()).orElse(null);
        if (prefix == null) {
            return zipBytes;
        }
        ByteArrayOutputStream zipBuf = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipBuf)) {
            for (Map.Entry<String, byte[]> en : entries.entrySet()) {
                String out = en.getKey().substring(prefix.length());
                if (out.isEmpty()) {
                    continue;
                }
                zos.putNextEntry(new ZipEntry(out));
                zos.write(en.getValue());
                zos.closeEntry();
            }
        }
        return zipBuf.toByteArray();
    }

    /**
     * 全部 entry 共享同一顶级目录时返回其前缀（含 "/"，如 "skill-name/"），否则 null。 
     *
     * @param names 名称列表。
     * @return 返回处理结果。
     */
    private static Optional<String> commonTopPrefix(Set<String> names) {
        String prefix = null;
        for (String n : names) {
            int i = n.indexOf('/');
            if (i <= 0) {
                return Optional.empty(); // 已有根级文件 → 视为平铺，不动
            }
            String top = n.substring(0, i + 1);
            if (prefix == null) {
                prefix = top;
            } else if (!prefix.equals(top)) {
                return Optional.empty(); // 多顶级目录 → 不动
            } else {
                // 顶级目录前缀相同：无需处理，继续遍历（G.CTL.02 补全 else，行为不变）
                log.debug("Zip entry {} shares top-level prefix {}, continue scanning", n, prefix);
            }
        }
        return Optional.ofNullable(prefix);
    }

    /**
     * workbench 降级返回纯 markdown（make_zip 失败）时包装为仅含根 SKILL.md 的 zip。 
     *
     * @param md 参数 md。
     * @return 返回处理结果。
     * @throws IOException ZIP 写入失败。
     */
    private static byte[] wrapMarkdownAsZip(byte[] md) throws IOException {
        ByteArrayOutputStream zipBuf = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipBuf)) {
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write(md);
            zos.closeEntry();
        }
        return zipBuf.toByteArray();
    }

    /**
     * 解析上传 Skill 压缩包的 SKILL.md frontmatter（name/description），不落库。上传弹窗选 ZIP 后自动回填用。 
     *
     * @param file 文件。
     * @return 返回解析的结果。
     * @throws IOException 读取上传内容或 ZIP 结构失败。
     */
    @PostMapping(value = "/parse", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> parse(@RequestParam("file") MultipartFile file) throws IOException {
        String filename = file.getOriginalFilename();
        if (filename == null || (!filename.endsWith(".zip") && !filename.endsWith(".tar.gz") && !filename.endsWith(
                ".tgz"))) {
            throw new IllegalArgumentException("请上传压缩包（.zip / .tar.gz）");
        }
        // formName 传空：name 直接取 SKILL.md frontmatter（不校验一致性）
        SkillManifestParsed manifest = validateSkillPackage(file.getBytes(), "");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", manifest.name);
        result.put("description", manifest.description);
        log.info("Skill parsed (no save): name={}, desc={}", manifest.name, manifest.description);
        return result;
    }

    /**
     * 更新元数据（不改文件）。 
     *
     * @param name 名称。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/{name}")
    public Map<String, Object> update(@PathVariable String name, @RequestBody Map<String, Object> body) {
        SkillEntity entity = repo.findById(name).orElseThrow();
        if (body.get("description") instanceof String description) {
            entity.setDescription(description);
        }
        if (body.get("skillNameCn") instanceof String skillNameCn) {
            entity.setSkillNameCn(skillNameCn);
        }
        if (body.get("agentIds") != null) {
            entity.setAgentIds(body.get("agentIds") instanceof String ? (String) body.get("agentIds") : toJson(body.get(
                    "agentIds")).orElse(null));
        }
        if (body.get("status") instanceof String status) {
            entity.setStatus(status);
        }
        repo.save(entity);
        return toView(entity);
    }

    /**
     * 删除（文件 + 库）。 
     *
     * @param name 名称。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{name}")
    public Map<String, Object> delete(@PathVariable String name) {
        try {
            minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(name + ".zip").build());
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException e) {
            // 边界兜底：MinIO 删除失败仅告警不影响入库
            log.warn("MinIO delete {}: {}", name, e.getMessage());
        }
        repo.deleteById(name);
        return Map.of("ok", true);
    }

    /**
     * 下载（G.PRM.07：改 StreamingResponseBody，MinIO 流在响应体 lambda 内 try-with-resources
     * 关闭，成功/异常均释放；对前端字节流等价）。
     *
     * @param name 名称。
     * @return 返回下载的结果。
     */
    @GetMapping("/{name}/download")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable String name) {
        StreamingResponseBody body = out -> {
            try (InputStream stream = minio.getObject(
                    GetObjectArgs.builder().bucket(bucket).object(name + ".zip").build())) {
                stream.transferTo(out);
            } catch (MinioException | InvalidKeyException | NoSuchAlgorithmException e) {
                throw new IOException("读取技能包失败: " + name + ": " + e.getMessage(), e);
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Disposition", "attachment; filename=\"" + name + ".zip\"")
                .body(body);
    }

    /**
     * 发布。 
     *
     * @param name 名称。
     * @return 返回发布的结果。
     */
    @PostMapping("/{name}/publish")
    public Map<String, Object> publish(@PathVariable String name) {
        SkillEntity entity = repo.findById(name).orElseThrow();
        entity.setStatus("published");
        repo.save(entity);
        log.info("Skill published: {}", name);
        // C17 热加载：通知绑定的子 Agent 增量加载该 skill（不影响在途请求）
        notifyAgents(entity, "publish");
        return toView(entity);
    }

    /**
     * 取消发布。 
     *
     * @param name 名称。
     * @return 返回处理结果。
     */
    @PostMapping("/{name}/unpublish")
    public Map<String, Object> unpublish(@PathVariable String name) {
        SkillEntity entity = repo.findById(name).orElseThrow();
        entity.setStatus("draft");
        repo.save(entity);
        log.info("Skill unpublished: {}", name);
        // C17 热加载：通知绑定的子 Agent 增量移除该 skill
        notifyAgents(entity, "unpublish");
        return toView(entity);
    }

    /**
     * C17 热加载通知：向绑定的子 Agent 发 POST /internal/skills/refresh。
     * agentIds 空=通知所有 online agent（共享 skill）；非空=只通知绑定的。
     * 通知失败不阻断 publish/unpublish（仅记 warn，skill 变更已入库，子 Agent 下次重启会拉到）。
     *
     * @param entity 实体。
     * @param action 动作。
     */
    private void notifyAgents(SkillEntity entity, String action) {
        List<String> agentIds = parseAgentIds(entity.getAgentIds());
        // 拿目标 agent 的 endpoint：agentIds 空 → 所有 online agent；非空 → 匹配的
        List<RegistryService.AgentEntry> targets = new ArrayList<>();
        for (RegistryService.AgentEntry e : registry.listAll()) {
            if (!"online".equals(e.getStatus())) {
                continue;
            }
            if (agentIds.isEmpty() || agentIds.contains(e.getAgentId())) {
                targets.add(e);
            }
        }
        if (targets.isEmpty()) {
            log.info("Skill {} notify: no online agent bound (agentIds={})", entity.getName(), agentIds);
            return;
        }
        for (RegistryService.AgentEntry t : targets) {
            String url = t.getEndpoint().replaceAll("/+$", "") + "/internal/skills/refresh";
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("action", action);
                body.put("skillName", entity.getName());
                body.put("downloadUrl", "/api/skills/" + entity.getName() + "/download");
                HttpHeaders h = new HttpHeaders();
                h.setContentType(MediaType.APPLICATION_JSON);
                rest.postForEntity(url, new HttpEntity<>(body, h), String.class);
                log.info("Skill {} {} → notified agent {} @ {}", entity.getName(), action, t.getAgentId(),
                        t.getEndpoint());
            } catch (RestClientException e) {
                // 边界兜底：跨进程通知子 Agent（RestTemplate HTTP，异常族为 RestClientException），失败不阻断发布
                log.warn("Skill {} {} → notify agent {} failed: {}", entity.getName(), action, t.getAgentId(),
                        e.getMessage());
            }
        }
    }

    /**
     * 解析 agentIds JSON 字符串 → List。空/[] 返回空列表（=共享）。 
     *
     * @param json JSON。
     * @return 返回解析智能体ID列表的结果。
     */
    @SuppressWarnings("unchecked")  // readValue(List.class) 返回原始 List，转 List<String> 属 unchecked
    private List<String> parseAgentIds(String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, List.class);
        } catch (JsonProcessingException e) {
            log.warn("parseAgentIds failed: {} - {}", json, e.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> toView(SkillEntity e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", e.getName());
        v.put("skillNameCn", e.getSkillNameCn());
        v.put("description", e.getDescription());
        v.put("agentIds", e.getAgentIds());
        v.put("fileSize", e.getFileSize());
        v.put("status", e.getStatus());
        v.put("updatedAt", e.getUpdatedAt() == null ? null : e.getUpdatedAt().toLocalDate().toString());
        return v;
    }

    private Optional<String> toJson(Object obj) {
        try {
            return Optional.of(MAPPER.writeValueAsString(obj));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /** 解析后的 SKILL.md frontmatter。 */
    private static class SkillManifestParsed {
        String name;
        String description;
        String whenToUse;
    }

    /**
     * 校验上传的 Skill 压缩包是否符合规范：
     * 1. 解压找 SKILL.md（根目录或一级子目录）
     * 2. SKILL.md 必须有 YAML frontmatter（--- ... ---）
     * 3. frontmatter 必须含 name（非空）
     * 4. name 应与表单填的 name 一致（不一致用 SKILL.md 的）
     * 校验失败抛 IllegalArgumentException（Spring 返回 400 + 错误信息）。
     *
     * @param zipBytes ZIP字节。
     * @param formName 表单名称。
     * @return 返回处理结果。
     * @throws IOException 读取 ZIP 条目失败。
     */
    private SkillManifestParsed validateSkillPackage(byte[] zipBytes, String formName) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            String skillMdContent = null;
            while ((entry = zis.getNextEntry()) != null) {
                String entryName = entry.getName();
                // 找 SKILL.md（根目录或一级子目录，忽略更深路径）
                String baseName = entryName.contains("/") ? entryName.substring(entryName.lastIndexOf('/') + 1)
                        : entryName;
                if ("SKILL.md".equals(baseName) && entryName.split("/").length <= 2) {
                    skillMdContent = readStream(zis);
                    break;
                }
            }
            if (skillMdContent == null) {
                throw new IllegalArgumentException("压缩包中未找到 SKILL.md（应在根目录或一级子目录）");
            }
            // 解析 YAML frontmatter（--- ... ---）
            SkillManifestParsed parsed = parseFrontmatter(skillMdContent);
            if (parsed.name == null || parsed.name.isBlank()) {
                throw new IllegalArgumentException("SKILL.md 的 frontmatter 缺少 name 字段");
            }
            // name 一致性校验（SKILL.md 的 name 和表单 name 应一致，不一致警告但不阻断，用表单 name）
            if (!parsed.name.equals(formName)) {
                log.warn("Skill name mismatch: form={}, SKILL.md={}. Using form name.", formName, parsed.name);
            }
            return parsed;
        }
    }

    /**
     * 读取 ZipInputStream 当前 entry 内容。 
     *
     * @param zis 参数 zis。
     * @return 返回读取流的结果。
     * @throws IOException 读取条目内容失败。
     */
    private String readStream(ZipInputStream zis) throws IOException {
        // G.PRM.07：reader 改 try-with-resources。close 会连带关底层 zis——唯一调用点
        // validateSkillPackage 读完 SKILL.md 条目后立即 break，外层 try-with-resources
        // 对 zis 的二次 close 幂等（ByteArrayInputStream.close 无操作），遍历与返回值均不受影响
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }
            return sb.toString();
        }
    }

    /**
     * 压缩包全部条目名（账10 包结构闸输入；目录条目保留尾 "/" 由闸内剔除）。 
     *
     * @param zipBytes ZIP字节。
     * @return 返回ZIP条目名称列表的结果。
     * @throws IOException 读取 ZIP 条目失败。
     */
    private List<String> zipEntryNames(byte[] zipBytes) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    /**
     * 解析 SKILL.md 的 YAML frontmatter（--- name: xxx \n description: xxx ---）。 
     *
     * @param content 内容。
     * @return 返回处理结果。
     */
    @SuppressWarnings("unchecked")
    private SkillManifestParsed parseFrontmatter(String content) {
        if (content == null) {
            throw new IllegalArgumentException("SKILL.md 内容为空");
        }
        String normalized = content;
        // 去掉 UTF-8 BOM（Windows 编辑器可能加 BOM，导致 startsWith("---") 失败）
        if (content.startsWith("﻿")) {
            normalized = content.substring(1);
        }
        if (!normalized.startsWith("---")) {
            throw new IllegalArgumentException("SKILL.md 缺少 YAML frontmatter（应以 --- 开头，当前首字符: " + (normalized.isEmpty()
                    ? "空" : "'" + normalized.charAt(0) + "'(code " + (int) normalized.charAt(0) + ")") + "）");
        }
        // 提取 --- 之间的内容
        int end = normalized.indexOf("---", 3);
        if (end < 0) {
            throw new IllegalArgumentException("SKILL.md frontmatter 未闭合（缺少结束的 ---）");
        }
        String yaml = normalized.substring(3, end);
        SkillManifestParsed parsed = new SkillManifestParsed();
        try {
            Map<String, Object> map = new Yaml().load(yaml);
            if (map != null) {
                parsed.name = map.get("name") != null ? String.valueOf(map.get("name")) : null;
                parsed.description = map.get("description") != null ? String.valueOf(map.get("description")) : null;
                parsed.whenToUse = map.get("when_to_use") != null ? String.valueOf(map.get("when_to_use"))
                        : (map.get("whenToUse") != null ? String.valueOf(map.get("whenToUse")) : null);
            }
        } catch (YAMLException e) {
            // 边界兜底：SKILL.md frontmatter SnakeYAML 解析失败抛 YAMLException
            throw new IllegalArgumentException("SKILL.md frontmatter 解析失败：" + e.getMessage());
        }
        return parsed;
    }
}
