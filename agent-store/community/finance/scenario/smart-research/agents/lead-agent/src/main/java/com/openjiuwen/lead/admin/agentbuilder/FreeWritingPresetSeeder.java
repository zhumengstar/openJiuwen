/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.lead.orchestrator.RegistryService;
import com.openjiuwen.lead.skill.SkillController;
import com.openjiuwen.lead.skill.SkillRepository;
import com.openjiuwen.mvp.model.AgentDefinition;
import io.minio.errors.MinioException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;

/**
 * 自由写作预置种子化（2026-10-12 用户定：「自由写作是预置的，得打到镜像或者初始化脚本，
 * 安装完就得有，包括自由写作依赖的 skill」）。
 * 
 * <p><b>为什么需要它</b>：自由写作 = {@code free_report_v1} 智能体（agent_definitions 行 + agents
 * 注册表行）+ 依赖技能 {@code consulting-analysis}。此前全靠手工（执行注册 SQL + 补发布），
 * 新环境只同步镜像/配置不迁 DB，装完看不到入口（新装环境实测缺口）。预置化后任何安装/更新
 * 路径（首次部署、拉镜像更新、灰度重部署）启动即自动补齐。
 * 
 * <p><b>机制</b>（沿用「模板打进镜像」范式）：
 * <ul>
 *   <li>构建期：{@code agents/lead-agent/seed/} 提交 {@code free-report-agent-def.json} +
 *       {@code skills/consulting-analysis.zip}，Dockerfile 以 {@code COPY seed/ /app/seed/}
 *       打入镜像，种子文件随镜像走。</li>
 *   <li>运行期：启动完成（ApplicationReadyEvent）补缺三步——①技能缺失走
 *       {@link SkillController#doUpload} 同管线（包结构闸/撞词闸/MinIO/入库/热加载与手工上传
 *       完全一致）②def 缺失插入 agent_definitions ③未发布/未注册走
 *       {@link AgentBuilderService#publish}（注册表写入的唯一设计入口，含自由写作双向护栏）。</li>
 *   <li>种子文件一致性由装配校验测试锁死：seed def == 仓内 example、seed zip == 部署种子件同名件，
 *       并复核 §F 装配硬门①②③。</li>
 * </ul>
 * 
 * <p><b>口径</b>：
 * <ul>
 *   <li><b>只补缺不覆盖</b>：技能已存在（哪怕 draft/未发布）、def 已存在（哪怕改名/改内容）一律不动——
 *       环境数据优先，种子只负责「没有」。</li>
 *   <li><b>失败不阻断启动</b>：任何异常仅记日志，下次重启重试。技能预置失败则本次不发布入口
 *       （看得见但点进去缺依赖的入口，比没有入口更糟）。</li>
 *   <li>本地开发（无 /app/seed）静默跳过，与 {@link AgentTemplateService#seedTemplatesFromImage} 同款。</li>
 *   <li>MCP 候选走运行时动态解析（86a090893「系统有啥用啥」）；KB=def 配置语义（2026-10-13
 *       拍板「配了才查，没配不查任何库」，删除「kb 留空→回落注册表全量」分支）——种子 def
 *       不写死环境地址，kb 留空即默认不查库，要查库由管理员编辑 def 配置。</li>
 * </ul>
 *
 * @since v1.0.0
 */
@Service
public class FreeWritingPresetSeeder {
    /** 自由写作智能体 id（与前端 FREE_WRITING_AGENT_ID、register-free-report-agent.sql 三方同值）。 */
    static final String AGENT_ID = "free_report_v1";

    /** 自由写作依赖的唯一技能（def.skills 与 commonSkills 同值，§F 装配硬门③）。 */
    static final String SKILL_NAME = "consulting-analysis";
    static final String SKILL_NAME_CN = "通用写作技能包";

    /** def 行主键沿用手工注册脚本的固定 id（幂等、可追溯）。 */
    static final String DEF_ROW_ID = "free-report-v1";
    static final String REPORT_TYPE = "free-report";
    static final Path SEED_DEF = seedDir().resolve("free-report-agent-def.json");
    static final Path SEED_SKILL_ZIP = seedDir().resolve("skills/consulting-analysis.zip");
    private static final Logger log = LoggerFactory.getLogger(FreeWritingPresetSeeder.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SkillController skillController;
    private final SkillRepository skillRepo;
    private final AgentDefinitionRepository defRepo;
    private final AgentBuilderService builderService;
    private final RegistryService registryService;

    public FreeWritingPresetSeeder(SkillController skillController,
                                   SkillRepository skillRepo,
                                   AgentDefinitionRepository defRepo,
                                   AgentBuilderService builderService,
                                   RegistryService registryService) {
        this.skillController = skillController;
        this.skillRepo = skillRepo;
        this.defRepo = defRepo;
        this.builderService = builderService;
        this.registryService = registryService;
    }

    /**
     * 种子目录解析（循 {@code BankMappingLoader.mappingPath} 家法：env → system property → 缺省）：
     * {@code SR_SEED_DIR} env → {@code sr.seed.dir} property → {@code /app/seed}（镜像内路径，零变化）。
     * 裸机部署无容器路径 {@code /app/seed}（94 实测断链：seeder 恒 skip），由 deploy.sh 把种子
     * 拷到部署目录 + export {@code SR_SEED_DIR} 接上（start-lead.sh 手动启动另有兜底 export）。
     *
     * @return 返回预置目录的结果。
     */
    static Path seedDir() {
        String v = System.getenv("SR_SEED_DIR");
        return v != null && !v.isBlank() ? Path.of(v.trim())
            : Path.of(System.getProperty("sr.seed.dir", "/app/seed"));
    }

    /**
     * 执行 seedOnReady 相关逻辑。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void seedOnReady() {
        try {
            seed(SEED_DEF, SEED_SKILL_ZIP);
        } catch (IOException | MinioException | InvalidKeyException | NoSuchAlgorithmException
                | IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：启动种子化失败不阻断启动，下次重启重试
            log.error("free writing preset seeding exception (does not block startup, retry on next restart): {}",
                e.getMessage(), e);
        }
    }

    /**
     * 种子化主干（路径参数化便于直测）。
     *
     * @param defFile 定义文件。
     * @param skillZip 技能ZIP。
     * @throws IOException 读取种子文件失败。
     * @throws MinioException MinIO 服务端错误。
     * @throws InvalidKeyException MinIO 签名密钥非法。
     * @throws NoSuchAlgorithmException MinIO 签名算法不可用。
     */
    void seed(Path defFile, Path skillZip)
            throws IOException, MinioException, InvalidKeyException, NoSuchAlgorithmException {
        if (!Files.exists(defFile) || !Files.exists(skillZip)) {
            log.info("free writing seed file missing (local development or not built via image), skip preset: {} / {}",
                defFile, skillZip);
            return;
        }
        String defJson = Files.readString(defFile, StandardCharsets.UTF_8);
        AgentDefinition def = AgentDefinition.fromJson(defJson);
        // 防御：种子被改坏（agentId 漂移/丢失 freeWriting 标志）时宁可跳过也不种出错误数据——
        // freeWriting 缺失的 def 发布后会被 publish 护栏当「普通智能体改造」拦截，行为不可预期。
        if (!AGENT_ID.equals(def.getAgentId()) || !def.isFreeWriting()) {
            log.error("free writing seed def validation failed (agentId={}, freeWriting={}), skip preset",
                def.getAgentId(), def.isFreeWriting());
            return;
        }

        if (!presetSkillIfMissing(skillZip)) {
            return;
        }
        Optional<AgentDefinitionEntity> presetDef = presetDefIfMissing(defJson);
        if (presetDef.isEmpty()) {
            return;
        }
        publishIfNotReady(presetDef.get());
    }

    /**
     * ① 技能补缺：走 doUpload 同管线（闸/MinIO/入库/热加载与手工上传一致，publish=true 新技能即发布）。
     *
     * @param skillZip 技能ZIP。
     * @return 技能已存在或预置成功（可继续发布流程）返回 true；技能预置失败（本次不发布入口）返回 false。
     * @throws IOException 读取种子文件失败。
     * @throws MinioException MinIO 服务端错误。
     * @throws InvalidKeyException MinIO 签名密钥非法。
     * @throws NoSuchAlgorithmException MinIO 签名算法不可用。
     */
    private boolean presetSkillIfMissing(Path skillZip)
            throws IOException, MinioException, InvalidKeyException, NoSuchAlgorithmException {
        if (skillRepo.findById(SKILL_NAME).isEmpty()) {
            byte[] zipBytes = Files.readAllBytes(skillZip);
            try {
                skillController.doUpload(new SkillController.SkillUploadRequest(zipBytes, SKILL_NAME, null,
                        SKILL_NAME_CN, null, true));
                log.info("free writing dependent skill already preset: {} ({} bytes, published)",
                    SKILL_NAME, zipBytes.length);
            } catch (IOException | MinioException | InvalidKeyException | NoSuchAlgorithmException
                    | IllegalStateException | IllegalArgumentException | DataAccessException e) {
                // 边界兜底：跨域技能上传管线（闸/MinIO/入库/热加载）异常族不唯一
                log.error("free writing dependent skill {} preset failed, entry not published this time (retry on next "
                        + "startup): {}",
                    SKILL_NAME, e.getMessage());
                return false;
            }
        }
        return true;
    }

    /**
     * ② def 补缺：缺失插入 draft 行；agentId 已被占用且非自由写作 → 让位环境数据（只补缺不覆盖）。
     *
     * @param defJson 定义JSON。
     * @return 可继续发布流程的 def 实体；被非自由写作定义占用（跳过预置）时为空。
     */
    private Optional<AgentDefinitionEntity> presetDefIfMissing(String defJson) {
        AgentDefinitionEntity entity = defRepo.findByAgentId(AGENT_ID).orElse(null);
        if (entity == null) {
            entity = new AgentDefinitionEntity();
            entity.setId(DEF_ROW_ID);
            entity.setAgentId(AGENT_ID);
            entity.setAgentName(seedAgentName(defJson));
            entity.setReportType(REPORT_TYPE);
            entity.setDefinitionJson(defJson);
            entity.setStatus("draft");
            entity.setVersion(1);
            entity.setCreatedBy("seed");
            entity = defRepo.save(entity);
            log.info("free writing def already preset: {} (row id={})", AGENT_ID, DEF_ROW_ID);
            return Optional.of(entity);
        } else if (!AgentBuilderService.isFreeWritingJson(entity.getDefinitionJson())) {
            log.warn("agentId={} already occupied by a non-free-writing definition (row id={}), skip preset",
                AGENT_ID, entity.getId());
            return Optional.empty();
        } else {
            // 已存在自由写作 def：不覆盖内容，继续走 ③ 发布补缺（G.CTL.02 补全 else，行为不变）
            log.debug("free writing def already present (row id={}), keep content and continue to publish check",
                entity.getId());
            return Optional.of(entity);
        }
    }

    /**
     * ③ 发布补缺：已 published 且注册表有行（内存 L1 启动时已从 DB 装载）→ 已就绪，不动。
     *
     * @param entity def 实体。
     */
    private void publishIfNotReady(AgentDefinitionEntity entity) {
        boolean isRegistered = !registryService.getAllReplicas(AGENT_ID).isEmpty();
        if ("published".equals(entity.getStatus()) && isRegistered) {
            log.info("free writing already ready (def=published, registry online), no preset needed");
            return;
        }
        // publish(id, null, null)：不覆盖环境内已有 def 内容，只补注册 + 状态；新插入行走设计内
        // 唯一注册链路（双向护栏 wasFree=willBeFree=true 放行）。
        builderService.publish(entity.getId(), null, null);
        log.info("free writing published and registered: {}", AGENT_ID);
    }

    /**
     * agentName 从种子 def JSON 原文取（AgentDefinition 模型无此字段），缺失回落常量。 
     *
     * @param defJson 定义JSON。
     * @return 返回预置智能体名称的结果。
     */
    private String seedAgentName(String defJson) {
        try {
            JsonNode n = MAPPER.readTree(defJson).get("agentName");
            if (n != null && !n.isNull() && !n.asText().isBlank()) {
                return n.asText();
            }
        } catch (JsonProcessingException ignored) {
            // 种子 def JSON 解析失败只影响取 agentName，下方回落常量「自由写作」即可，无副作用需处理，可安全忽略（G.ERR.01）
        }
        return "自由写作";
    }
}
