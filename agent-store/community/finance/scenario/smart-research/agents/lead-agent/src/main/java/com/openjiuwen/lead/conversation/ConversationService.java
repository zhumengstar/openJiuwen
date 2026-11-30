/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.route.LlmParams;
import com.openjiuwen.gateway.route.SessionModelOverride;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 对话会话 Service — 5 个接口的业务逻辑 + chat 流的消息追加。
 * 
 * <p>输出视图（{@link #view}）字段名严格对齐原型 shared.js 的 thread 结构（snake_case）：
 * {@code id / agent_type / agent_name / title / pinned / created_at / messages}，
 * 前端迁移时无需字段映射。created_at 输出 epoch ms（原型用 Date.now()，new Date(ms) 直接可用）。
 * 
 * <p>messages 存 TEXT JSON 数组，解析为 {@code List<Map>} 输出（键 role/content/agent/ts 与原型一致）。
 * 列表接口不返回 messages（空数组，轻量），单个接口返回完整 messages。
 * 
 * <p>{@link #appendMessage} 供 OrchestratorController 在 chat/stream 后追加用户消息与 Agent 回复；
 * 会话不存在时静默返回 false（兼容无 conversation 的纯内存 session 调用，不报错不打扰日志）。
 *
 * @since v1.0.0
 */
@Service
public class ConversationService {
    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // ===================== 跨会话续写（缺陷② B-min 读侧桥接，2026-09-29） =====================

    /** 主题回落候选上限（防全量扫描；updatedAt 倒序=内容新鲜度优先，命中即返回）。 */
    private static final int TOPIC_FALLBACK_MAX_CANDIDATES = 15;

    private final ConversationRepository repo;
    private final com.openjiuwen.gateway.config.ModelConfigRepository modelConfigRepo;

    /** 「新用户轮次」回调（参数 sessionId）：用户消息落库时触发。思考流按轮次分气泡
     *  （2026-10-13 用户拍板「每轮的思考过程分开」），OrchestratorController 注册后据此复位
     *  本轮思考缓冲——与前端同口径（前端也是每次发言的 started 事件把旧气泡标 roundClosed）。
     *  放在这里而不是各调用点：用户消息落库有 8+ 处，逐处挂钩必漏。 */
    private volatile java.util.function.Consumer<String> userTurnSink;

    public ConversationService(ConversationRepository repo,
                               com.openjiuwen.gateway.config.ModelConfigRepository modelConfigRepo) {
        this.repo = repo;
        this.modelConfigRepo = modelConfigRepo;
    }

    /**
     * 注册「新用户轮次」回调（传 sessionId）。 
     *
     * @param sink 接收器。
     */
    public void setUserTurnSink(java.util.function.Consumer<String> sink) {
        this.userTurnSink = sink;
    }

    // ===================== 列表 =====================

    /**
     * 列表（不含 messages）。按 userId 过滤，可选 agentType 二次过滤。 
     *
     * @param userId 用户ID。
     * @param agentType 智能体类型。
     * @return 返回列表的结果。
     */
    public List<Map<String, Object>> list(String userId, String agentType) {
        List<ConversationEntity> all = (userId != null && !userId.isBlank())
                ? repo.findByUserIdAndDeletedFalseOrderByCreatedAtDesc(userId)
                : repo.findByDeletedFalseOrderByCreatedAtDesc();
        List<Map<String, Object>> result = new ArrayList<>();
        for (ConversationEntity e : all) {
            if (agentType != null && !agentType.isBlank()
                    && !agentType.equals(e.getAgentType())) {
                continue;
            }
            result.add(view(e, false));
        }
        return result;
    }

    // ===================== 单个 =====================

    /**
     * 单个（含 messages）。不存在返回 {@link Optional#empty()}（Controller 转 404）。 
     *
     * @param id ID。
     * @return 返回获取的结果。
     */
    public Optional<Map<String, Object>> get(String id) {
        return repo.findById(id).map(e -> view(e, true));
    }

    /**
     * 是否存在（供 OrchestratorController 判断 sessionId 是否为 conversation id）。 
     *
     * @param id ID。
     * @return 返回处理结果。
     */
    public boolean exists(String id) {
        return id != null && !id.isBlank() && repo.existsById(id);
    }

    /**
     * 会话属主（userId）——越权守卫（{@link com.openjiuwen.lead.security.SessionOwnershipGuard}）
     * 校验 sessionId 归属用；会话不存在返回 null（守卫据此放行「尚未落库的全新会话」）。
     * 薄封装 findById→getUserId，与 {@link #findModelConfigId} 同款范式。
     *
     * @param id ID。
     * @return 返回处理结果。
     */
    public Optional<String> ownerOf(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return repo.findById(id).map(ConversationEntity::getUserId);
    }

    // ===================== 创建 =====================

    /**
     * 创建。body: {userId, role, agentType, agentName, title, firstMessage}
     * <p>firstMessage 非空时作为首条 user 消息入库；title 为空时用 firstMessage 截断作标题
     * （对齐原型 threadTitle：优先 title，其次首条用户消息）。
     *
     * @param body 请求体。
     * @return 返回创建的结果。
     */
    public Map<String, Object> create(Map<String, Object> body) {
        ConversationEntity e = new ConversationEntity();
        // 接受客户端传入 id（前端 thread.id / chat 流 sessionId 复用），未传则后端生成
        String id = str(body.get("id")).orElse(null);
        e.setId((id != null && !id.isBlank()) ? id : genId());
        e.setUserId(str(body.get("userId")).orElse(null));
        e.setRole(str(body.get("role")).orElse(null));
        e.setAgentType(str(body.get("agentType")).orElse(null));
        e.setAgentName(str(body.get("agentName")).orElse(null));
        // 会话覆盖模型（M3 写作模型卡）：合法性按会话属主校验（自建 ∨ 平台开放选用）
        String overrideModelId = str(body.get("modelConfigId")).orElse(null);
        if (overrideModelId != null && !overrideModelId.isBlank()) {
            if (!isModelUsable(e.getUserId(), overrideModelId)) {
                throw new IllegalArgumentException("所选写作模型不可用（不存在/已停用/无权使用）");
            }
            e.setModelConfigId(overrideModelId);
        }
        String title = str(body.get("title")).orElse(null);
        e.setTitle(title);
        e.setPinned(false);
        e.setDeleted(false);
        // 会话绑定的知识库（统一知识库多选 2026-10-09）：值=绑定集 JSON 数组串。校验在调用方
        // （OrchestratorController.normalizeSelectedKb：私有库归属/平台库 active+挂连接，逐个），
        // 此处只落库——与 agentName 等展示字段同口径，服务信任入口校验过的值。
        e.setSelectedKb(str(body.get("selectedKb")).orElse(null));

        List<Map<String, Object>> msgs = new ArrayList<>();
        String firstMessage = str(body.get("firstMessage")).orElse(null);
        if (firstMessage != null && !firstMessage.isBlank()) {
            msgs.add(msg("user", firstMessage, null, null));
            if (title == null || title.isBlank()) {
                e.setTitle(truncate(firstMessage, 40).orElse(null));
            }
            // create-firstMessage 首轮路径同样识别业务场景键（与 appendMessage 同口径，
            // 双路径全覆盖——EDD 工单号等无论从哪条首轮路径进来都落库）
            extractSceneKey(firstMessage).ifPresent(e::setTicketNo);
        }
        e.setMessages(toJson(msgs));
        repo.save(e);
        // 重新拉取以获取 DB 生成的 createdAt（@CreationTimestamp 仅在 flush 时落库，save 返回的内存对象为 null）
        e = repo.findById(e.getId()).orElse(e);
        log.info("Conversation created: {} (user={}, agent={})", e.getId(), e.getUserId(), e.getAgentType());
        return view(e, false);
    }

    // ===================== 更新 =====================

    /**
     * 更新。body: {title, pinned, agentType, agentName, deleted}
     * <p>deleted 字段支持软删除恢复（PUT {deleted:false} 撤销删除）。
     * 仅更新 body 中包含的字段（部分更新）。
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    public Optional<Map<String, Object>> update(String id, Map<String, Object> body) {
        ConversationEntity e = repo.findById(id).orElse(null);
        if (e == null) {
            return Optional.empty();
        }
        if (body.containsKey("title")) {
            e.setTitle(str(body.get("title")).orElse(null));
        }
        if (body.containsKey("pinned")) {
            e.setPinned(bool(body.get("pinned")));
        }
        if (body.containsKey("agentType")) {
            e.setAgentType(str(body.get("agentType")).orElse(null));
        }
        if (body.containsKey("agentName")) {
            e.setAgentName(str(body.get("agentName")).orElse(null));
        }
        // 报告名（2026-10-10）：侧栏会话列表显示的是报告名（report_subject 优先），
        // 侧栏「重命名」= 改用户看到的那个名字 → 有报告名就改报告名（与 set_report_title 同语义：覆盖写）。
        // 判据同 shouldUpdateReportSubject：空/空白不落（不把已有干净值清掉）、同值不写（免时间戳抖动）。
        if (body.containsKey("reportSubject")) {
            String incoming = str(body.get("reportSubject")).orElse(null);
            if (shouldUpdateReportSubject(e.getReportSubject(), incoming)) {
                e.setReportSubject(incoming);
            }
        }
        if (body.containsKey("deleted")) {
            e.setDeleted(bool(body.get("deleted")));
        }
        // 会话覆盖模型：传 null/'' 清除覆盖（回到跟随平台），传 id 则校验后设置
        if (body.containsKey("modelConfigId")) {
            String overrideModelId = str(body.get("modelConfigId")).orElse(null);
            if (overrideModelId == null || overrideModelId.isBlank()) {
                e.setModelConfigId(null);
            } else if (isModelUsable(e.getUserId(), overrideModelId)) {
                e.setModelConfigId(overrideModelId);
            } else {
                throw new IllegalArgumentException("所选写作模型不可用（不存在/已停用/无权使用）");
            }
        }
        // 会话级采样/思考参数（批2 写作模型卡高级参数折叠区）：Map/String/null 都接，
        // 经 LlmParams 宽容归一化后存规范 JSON（脏数据→null，空对象=清空，与模型级 params 同构）
        if (body.containsKey("params")) {
            LlmParams p = LlmParams.fromJsonOrNull(body.get("params")).orElse(null);
            e.setParams(p != null ? p.toJsonOrNull().orElse(null) : null);
        }
        // selectedKb 不在 update 白名单——绑定只经 ensureConversation 单通道（create 随首条消息 /
        // bindSelectedKbIfAbsent 补绑），PUT 改不了（D2 禁换：换公司=新开对话）。
        repo.save(e);
        return Optional.of(view(e, false));
    }

    // ===================== 软删除 =====================

    /**
     * 软删除（deleted=true）。5s 撤销由前端 UX 触发 PUT {deleted:false} 恢复。 
     *
     * @param id ID。
     */
    public void softDelete(String id) {
        repo.findById(id).ifPresent(e -> {
            e.setDeleted(true);
            repo.save(e);
            log.info("Conversation soft-deleted: {}", id);
        });
    }

    /**
     * 会话覆盖模型查询（gateway 对话轮会话覆盖用，代理通道 LlmProxyController 仍调）：无覆盖返回 null。 
     *
     * @param sessionId 会话ID。
     * @return 返回查找模型配置ID的结果。
     */
    public Optional<String> findModelConfigId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return repo.findById(sessionId).map(ConversationEntity::getModelConfigId);
    }

    /**
     * 会话绑定知识库查询：返回 selected_kb 列存储原值（统一知识库多选 2026-10-09 起为
     * JSON 数组串，legacy 为单值路由名——多元素解析见 {@link #parseBoundKbNames}），
     * 未绑定/会话不存在返回 null。供 resolveKnowledgeBasesForAgent 决策 KB 检索名单。
     *
     * @param sessionId 会话ID。
     * @return 返回查找已选知识库的结果。
     */
    public Optional<String> findSelectedKb(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return repo.findById(sessionId).map(ConversationEntity::getSelectedKb)
                .filter(kb -> !kb.isBlank());
    }

    /**
     * 补绑知识库（fill-if-empty）：会话存在且尚未绑定时落 selectedKb，返回 true；
     * 已绑定返回 false 不换（D2 禁换——同篇报告前后章必须检索同一组库，换库=新开对话）；
     * 会话不存在返回 false（新建路径走 create 的 selectedKb 字段）。
     * <p>kbValue 为绑定集序列化值（JSON 数组串，由 {@link #boundKbsToJson} 产生）。
     * <p>语义=「未绑可绑、绑后即锁」：闲聊几轮后才选库发首条写作指令的会话也能绑上，
     * 而已绑会话再传选库请求一律忽略（前后端双保险）。
     *
     * @param sessionId 会话ID。
     * @param kbValue 知识库值。
     * @return 返回处理结果。
     */
    public boolean bindSelectedKbIfAbsent(String sessionId, String kbValue) {
        if (sessionId == null || sessionId.isBlank() || kbValue == null || kbValue.isBlank()) {
            return false;
        }
        return repo.findById(sessionId).map(e -> {
            if (e.getSelectedKb() != null && !e.getSelectedKb().isBlank()) {
                return false;
            }
            e.setSelectedKb(kbValue);
            repo.save(e);
            log.info("Conversation bound KBs: {} -> {}", sessionId, kbValue);
            return true;
        }).orElse(false);
    }

    // ===================== selected_kb 存储格式（统一知识库多选 2026-10-09）=====================

    /**
     * 绑定集 → selected_kb 列存储值：JSON 数组串（读侧 {@link #parseBoundKbNames} 兼容 legacy 单值）。
     *  空集 → null（未绑定语义，绝不落 "[]"）。 
     *
     * @param kbs 参数 kbs。
     * @return 返回处理结果。
     */
    public static Optional<String> boundKbsToJson(List<String> kbs) {
        if (kbs == null || kbs.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.writeValueAsString(kbs));
        } catch (JsonProcessingException e) {
            return Optional.empty();  // 纯 List<String> 序列化无现实失败路径；防御=不绑定（宁缺勿脏）
        }
    }

    /**
     * selected_kb 列读侧解析：`["a","b"]` JSON 数组 → 列表；legacy 单值（无 '[' 前缀，
     * 2026-10 单选时期落库形态）→ 单元素列表；null/空白/解析失败 → 空列表
     * （脏数据防御——不并入未知库）。
     *
     * @param raw 原始。
     * @return 返回解析已绑定知识库名称列表的结果。
     */
    public static List<String> parseBoundKbNames(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String s = raw.trim();
        if (s.startsWith("[")) {
            try {
                List<String> names = MAPPER.readValue(s, new TypeReference<List<String>>() {});
                return names == null ? List.of()
                        : names.stream().filter(n -> n != null && !n.isBlank()).toList();
            } catch (JsonProcessingException e) {
                return List.of();
            }
        }
        return List.of(s);
    }

    /**
     * 会话覆盖查询（gateway {@link SessionModelOverride} SPI 实现，批2 扩 params）：
     * 返回覆盖 model_config_id + 会话级 params（LlmParams 宽容解析，脏数据→null）。
     * 两者皆空返回 empty（写作链解析回落原链）。
     *
     * @param sessionId 会话ID。
     * @return 返回查找会话覆盖的结果。
     */
    public Optional<SessionModelOverride.SessionOverride> findSessionOverride(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return repo.findById(sessionId)
                .map(e -> new SessionModelOverride.SessionOverride(e.getModelConfigId(),
                        LlmParams.fromJsonOrNull(e.getParams()).orElse(null)))
                .filter(so -> (so.modelConfigId() != null && !so.modelConfigId().isBlank()) || so.params() != null);
    }

    /**
     * 覆盖模型合法性：active 且（属主本人自建 ∨ 平台开放选用）。 
     *
     * @param conversationUserId 会话用户ID。
     * @param modelConfigId 模型配置ID。
     * @return 返回布尔结果。
     */
    public boolean isModelUsable(String conversationUserId, String modelConfigId) {
        if (modelConfigId == null || modelConfigId.isBlank()) {
            return false;
        }
        return modelConfigRepo.findById(modelConfigId)
            .filter(m -> "active".equals(m.getStatus()))
            .filter(m -> m.isUserSelectable()
                || (conversationUserId != null && conversationUserId.equals(m.getUserId())))
            .isPresent();
    }

    // ===================== 消息追加（chat 流调用）=====================

    /**
     * 追加消息（无 phase，兼容旧调用）。role=user/assistant，agent 为 Agent 展示名（user 消息传 null）。
     * <p>会话不存在时静默返回 false（兼容纯内存 session 调用）。
     * <p>首条 user 消息且 title 为空时，自动用消息内容截断作标题。
     *
     * @param id 会话 ID。
     * @param role 岗位。
     * @param content 内容。
     * @param agent 智能体展示名（user 消息传 null）。
     * @return true=已追加；false=会话不存在
     */
    public boolean appendMessage(String id, String role, String content, String agent) {
        return appendMessage(id, role, content, agent, null);
    }

    /**
     * 追加消息（带 phase）。phase 非空时消息带 phase 字段，前端按 phase 分气泡 + 选渲染器。
     * <p>多 phase Agent（评分 progress/result、信贷 retrieval/report）按 phase 各存一条，
     * 不混合 fullText——结构化结果（如评分 JSON）保持完整独立，前端可 JSON.parse 渲染卡片。
     * <p>phase=null 退化为普通消息（旧行为，向前兼容）。
     *
     * @param id ID。
     * @param role 岗位。
     * @param content 内容。
     * @param agent 智能体。
     * @param phase 阶段。
     * @return 返回追加消息的结果。
     */
    public boolean appendMessage(String id, String role, String content, String agent, String phase) {
        ConversationEntity e = repo.findById(id).orElse(null);
        if (e == null) {
            return false;
        }
        List<Map<String, Object>> msgs = parseMessages(e.getMessages());
        msgs.add(msg(role, content, agent, phase));
        if ((e.getTitle() == null || e.getTitle().isBlank()) && "user".equals(role)) {
            e.setTitle(truncate(content, 40).orElse(null));
        }
        // 首条用户消息识别业务场景键（EDD 工单号等）并落库，供溯源/质检按场景键反查。
        // 仅 role=user 且尚未落库时提取（幂等，后续 user 消息不覆盖）。
        if ("user".equals(role) && (e.getTicketNo() == null || e.getTicketNo().isBlank())) {
            extractSceneKey(content).ifPresent(e::setTicketNo);
        }
        e.setMessages(toJson(msgs));
        repo.save(e);
        // 用户消息 = 新轮次开始（与前端 started 事件同口径）→ 通知思考流复位本轮缓冲。
        if ("user".equals(role)) {
            java.util.function.Consumer<String> sink = userTurnSink;
            if (sink != null) {
                sink.accept(id);
            }
        }
        return true;
    }

    /**
     * 按 phase 幂等落库消息：先移除同 phase 的既有消息，再追加新的。
     * <p>用于章节正文 chapter_chN 同步落库——write_chapter 每写完一章立即调（防 lead 重启丢章），
     * 同一章重写时替换旧内容而非追加（避免前端按 phase 拼接出重复正文）。phase=null 时退化为普通 appendMessage。
     *
     * @param id ID。
     * @param role 岗位。
     * @param content 内容。
     * @param agent 智能体。
     * @param phase 阶段。
     * @return 返回处理结果。
     */
    public boolean upsertMessage(String id, String role, String content, String agent, String phase) {
        if (phase == null || phase.isBlank()) {
            return appendMessage(id, role, content, agent, phase);
        }
        ConversationEntity e = repo.findById(id).orElse(null);
        if (e == null) {
            return false;
        }
        List<Map<String, Object>> msgs = parseMessages(e.getMessages());
        // 移除同 phase 既有消息（幂等：重写同一章替换，非追加）
        msgs.removeIf(m -> phase.equals(m.get("phase")));
        msgs.add(msg(role, content, agent, phase));
        if ((e.getTitle() == null || e.getTitle().isBlank()) && "user".equals(role)) {
            e.setTitle(truncate(content, 40).orElse(null));
        }
        e.setMessages(toJson(msgs));
        repo.save(e);
        return true;
    }

    /**
     * 读取会话全部消息（供 PDF 导出等场景）。会话不存在返回空列表。 
     *
     * @param id ID。
     * @return 返回消息。
     */
    public List<Map<String, Object>> getMessages(String id) {
        ConversationEntity e = repo.findById(id).orElse(null);
        return e == null ? Collections.emptyList() : parseMessages(e.getMessages());
    }

    /**
     * 按 phase 幂等落库，但**保持原位置**：同 phase 已存在则原地替换**最后一条**，不存在才追加到末尾。
     * 
     * <p>与 {@link #upsertMessage} 的区别：后者是「移除同 phase 再追加」，每写一次都把该条挪到末尾
     * ——章节重写场景正是期望（最新写完的章排最后），但**思考流（thinking）是每 500ms 重写一次的
     * 持续增长消息**，用它会每 500ms 把思考气泡挪到消息列表末尾，刷新后聊天顺序与写作中的实时
     * 顺序不一致。故思考流走本方法：位置钉在首次落库处（= 实时视图里的位置）。
     * 
     * <p>取**最后一条**同 phase：thinking 每轮一条（2026-10-13 用户拍板「每轮的思考过程分开」），
     * 本轮要更新的是刚追加的那条，即最后一条；取第一条会改到上一轮的思考气泡。
     *
     * @param id ID。
     * @param role 岗位。
     * @param content 内容。
     * @param agent 智能体。
     * @param phase 阶段。
     * @return 返回处理结果。
     */
    public boolean upsertLastMessageInPlace(String id, String role, String content, String agent, String phase) {
        if (phase == null || phase.isBlank()) {
            return appendMessage(id, role, content, agent, phase);
        }
        ConversationEntity e = repo.findById(id).orElse(null);
        if (e == null) {
            return false;
        }
        List<Map<String, Object>> msgs = parseMessages(e.getMessages());
        int idx = -1;
        for (int i = 0; i < msgs.size(); i++) {
            if (phase.equals(msgs.get(i).get("phase"))) {
                idx = i; // 不 break：要最后一条
            }
        }
        Map<String, Object> m = msg(role, content, agent, phase);
        if (idx >= 0) {
            msgs.set(idx, m);
        } else {
            msgs.add(m);
        }
        e.setMessages(toJson(msgs));
        repo.save(e);
        return true;
    }

    // ===================== 报告名（2026-10-10） =====================

    /**
     * 首次落库报告名（{@code start_report} 受理时模型自拟的 topic）——中栏报告名取它，
     * 会话标题 title 落的是用户原话（「写下示例科技公司的尽调报告」），不适合当报告名。
     * 
     * <p><b>仅当会话还没有报告名时写入</b>：报告名一旦确定就不再自动变动——续写/重写会带同一 topic
     * 再次受理，不得把已定的名字改掉。要改只能由用户明确要求（{@link #setReportSubject}）。
     * 
     * <p>幂等/容错：空主题不落；已有值不写（免无谓 @UpdateTimestamp 抖动，免得把「最近更新」
     * 时间无谓推后）；会话不存在静默返回（与 upsertMessage 同纪律）。
     *
     * @param id ID。
     * @param subject 主题。
     */
    public void setReportSubjectIfAbsent(String id, String subject) {
        if (id == null || id.isBlank()) {
            return;
        }
        ConversationEntity e = repo.findById(id).orElse(null);
        if (e == null || !shouldSetReportSubjectIfAbsent(e.getReportSubject(), subject)) {
            return;
        }
        e.setReportSubject(subject);
        repo.save(e);
    }

    /**
     * 首次落库判据（纯函数直测锚）：传入名非空 **且** 会话当前还没有报告名。 
     *
     * @param current 当前。
     * @param incoming 传入。
     * @return 返回处理结果。
     */
    static boolean shouldSetReportSubjectIfAbsent(String current, String incoming) {
        return incoming != null && !incoming.isBlank() && (current == null || current.isBlank());
    }

    /**
     * 覆盖写报告名 —— **用户明确要求改标题**时用（{@code set_report_title} 工具），
     * 这是唯一能改动「已确定」报告名的入口。
     * 
     * <p>幂等/容错：空主题不落（不覆盖已有干净值）；同值不写库（免无谓 @UpdateTimestamp 抖动）；
     * 会话不存在静默返回（与 upsertMessage 同纪律）。
     *
     * @param id ID。
     * @param subject 主题。
     */
    public void setReportSubject(String id, String subject) {
        if (id == null || id.isBlank() || !shouldUpdateReportSubject(null, subject)) {
            return;
        }
        ConversationEntity e = repo.findById(id).orElse(null);
        if (e == null) {
            return;
        }
        if (!shouldUpdateReportSubject(e.getReportSubject(), subject)) {
            return;
        }
        e.setReportSubject(subject);
        repo.save(e);
    }

    /**
     * 覆盖写判据（纯函数直测锚）：空/空白主题不落（不覆盖已有干净值）；
     *  与现值相同不写（免无谓 {@code @UpdateTimestamp} 抖动，把「最近更新」时间无谓推后）。 
     *
     * @param current 当前。
     * @param incoming 传入。
     * @return 返回是否应更新报告主题的结果。
     */
    static boolean shouldUpdateReportSubject(String current, String incoming) {
        return incoming != null && !incoming.isBlank() && !incoming.equals(current);
    }

    /**
     * 读报告名（无则 null → 调用方回落自由写作 L2 课题 / 会话标题）。 
     *
     * @param id ID。
     * @return 返回报告主题的结果。
     */
    public Optional<String> reportSubject(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return repo.findById(id).map(ConversationEntity::getReportSubject);
    }

    /**
     * 报告名（导出用，2026-10-10）：{@code report_subject} 优先（模型自拟 / 用户改名），
     * 空则回落会话标题（用户原话，老会话没落过 report_subject）；都没有返回 null
     * → 调用方再回落场景名。与侧栏会话列表（前端 {@code report_subject || title}）同口径。
     *
     * @param id ID。
     * @return 返回报告名称的结果。
     */
    public Optional<String> reportName(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return repo.findById(id).flatMap(e -> pickReportName(e.getReportSubject(), e.getTitle()));
    }

    /**
     * 报告名取值口径（纯函数直测锚）：report_subject 优先，空则会话标题，都空返回 null。 
     *
     * @param reportSubject 报告主题。
     * @param title 标题。
     * @return 返回挑选报告名称的结果。
     */
    static Optional<String> pickReportName(String reportSubject, String title) {
        if (reportSubject != null && !reportSubject.isBlank()) {
            return Optional.of(reportSubject.trim());
        }
        if (title != null && !title.isBlank()) {
            return Optional.of(title.trim());
        }
        return Optional.empty();
    }

    /**
     * 跨会话主题回落：同 userId（可选 agentType 二次过滤）的历史会话（updatedAt 倒序=内容
     * 新鲜度优先，P6-d 2026-10-08：章落库/revise 都刷 @UpdateTimestamp，「最近一次」按内容
     * 最近被更新算，而非会话创建序）里找最近一次「消息流含主题串且有已写章」的报告会话，
     * 返回其章节正文（chapter_chN → content）。
     * <p>供 WriteChapterTool 断点续写判定源跨会话桥接（lead 侧 ChapterContentLoader 装配）：
     * 本会话无任何已写章时调用，命中后调用方恢复到 ctx 并把恢复章 upsert 到<b>当前</b>会话——
     * 本方法只读不写，旧会话零写入。
     * <p>匹配口径 v1=精确串（JSON 快筛 raw contains + 纯函数复核 content contains，中文主题
     * 不受 JSON 转义影响）；无匹配返回空 Map（调用方走现状全量写，行为兼容）。
     *
     * @param userId        用户隔离域（跨用户绝不接续）
     * @param agentType     会话 agentType（null/空=不过滤；跨场景隔离）
     * @param excludeConvId 当前会话 id（排除自身）
     * @param topic         报告主题（空白=无接续语义，直接返回空）
     * @return 返回主题对应的结果。
     */
    public Map<String, String> findChaptersByTopic(String userId, String agentType,
                                                   String excludeConvId, String topic) {
        if (userId == null || userId.isBlank() || topic == null) {
            return Map.of();
        }
        String norm = topic.trim();
        if (norm.isEmpty()) {
            return Map.of();
        }
        try {
            int checked = 0;
            for (ConversationEntity e : repo.findByUserIdAndDeletedFalseOrderByUpdatedAtDesc(userId)) {
                if (checked >= TOPIC_FALLBACK_MAX_CANDIDATES) {
                    break;
                }
                if (e.getId() == null || e.getId().equals(excludeConvId)) {
                    continue;
                }
                if (agentType != null && !agentType.isBlank()
                        && !agentType.equals(e.getAgentType())) {
                    continue;
                }
                checked++;
                String raw = e.getMessages();
                if (raw == null || !raw.contains(norm)) {
                    continue; // JSON 快筛：不含主题串不解析
                }
                Map<String, String> chapters = extractTopicMatchedChapters(parseMessages(raw), norm);
                if (!chapters.isEmpty()) {
                    log.info("cross-session continuation hit: conv={} (topic='{}', {} chapters, exclude current "
                            + "session={})",
                        e.getId(), norm, chapters.size(), excludeConvId);
                    return chapters;
                }
            }
        } catch (DataAccessException ex) {
            log.warn("findChaptersByTopic failed (user={}, topic='{}'): {}", userId, norm, ex.getMessage());
        }
        return Map.of();
    }

    /**
     * 主题匹配 + 章提取（static 纯函数，可单测）：任一消息 content 含主题串（用户首条消息 /
     * 章正文「报告主题：xxx」均锚定主题）且存在 chapter_chN 消息 → 返回章 Map；否则空。
     * 章提取口径与 ChapterContentLoader.loadChapters 的 lead 实现一致（phase 前缀 chapter_ch）。
     *
     * @param messages 消息。
     * @param topic 主题。
     * @return 返回处理结果。
     */
    static Map<String, String> extractTopicMatchedChapters(List<Map<String, Object>> messages, String topic) {
        if (messages == null || messages.isEmpty() || topic == null || topic.isBlank()) {
            return Map.of();
        }
        Map<String, String> chapters = new LinkedHashMap<>();
        boolean isTopicHit = false;
        for (Map<String, Object> m : messages) {
            if (m == null) {
                continue;
            }
            String content = m.get("content") instanceof String s ? s : null;
            Object phase = m.get("phase");
            if (phase instanceof String p && p.startsWith("chapter_ch")
                    && content != null && !content.isBlank()) {
                chapters.put(p, content);
            }
            if (!isTopicHit && content != null && content.contains(topic)) {
                isTopicHit = true;
            }
        }
        return (isTopicHit && !chapters.isEmpty()) ? chapters : Map.of();
    }

    // ===================== 辅助 =====================

    /**
     * entity → 原型 thread 同构视图（snake_case）。includeMessages=false 时 messages 为空数组。 
     *
     * @param e 异常。
     * @param isIncludeMessages 包含消息。
     * @return 返回处理结果。
     */
    private Map<String, Object> view(ConversationEntity e, boolean isIncludeMessages) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", e.getId());
        v.put("agent_type", e.getAgentType());
        v.put("agent_name", e.getAgentName());
        v.put("model_config_id", e.getModelConfigId());  // 会话覆盖模型（M3 写作模型卡回显）
        v.put("params", e.getParams());                  // 会话级采样/思考参数（批2 写作模型卡回显）
        v.put("selected_kb", parseBoundKbNames(e.getSelectedKb(
                )));  // 绑定的知识库路由名数组（统一多选；前端绑定 Tag/thread 列表回显，legacy 单值兼容为单元素数组）
        v.put("ticket_no", e.getTicketNo());  // 业务场景键（EDD 工单号等），供溯源按场景键反查
        v.put("title", e.getTitle());
        v.put("report_subject", e.getReportSubject());  // 报告名（2026-10-10）：侧栏会话列表显示它（优先于 title=用户原话），
        // 也是侧栏「重命名」的写入目标（update 白名单含 reportSubject）
        v.put("pinned", e.getPinned());
        v.put("created_at", toEpochMs(e.getCreatedAt()));
        v.put("messages", isIncludeMessages ? parseMessages(e.getMessages()) : Collections.emptyList());
        return v;
    }

    private Map<String, Object> msg(String role, String content, String agent, String phase) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        // 落库收口运行时 scrub：剥写作层工具名注记（web_search_*/接口调用形态，含URL留裸链/无URL整删），
        // 章文 append/upsert 双路径与 PDF/导出同步干净；正常来源注记不动（2026-09-16 尽调会话实证回归，
        // 见 SourceAnnotationScrubber）。user 消息是原文，绝不改写。
        m.put("content", "assistant".equals(role)
                ? com.openjiuwen.mvp.runtime.tool.SourceAnnotationScrubber.scrub(content) : content);
        m.put("agent", agent);
        m.put("ts", System.currentTimeMillis());
        // phase 非空才写（保持消息结构紧凑，旧消息无 phase 字段）
        if (phase != null && !phase.isBlank()) {
            m.put("phase", phase);
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseMessages(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(MAPPER.readValue(json, new TypeReference<List<Map<String, Object>>>() {}));
        } catch (JsonProcessingException ex) {
            log.warn("parse messages failed: {}", ex.getMessage());
            return new ArrayList<>();
        }
    }

    private String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return "[]";
        }
    }

    private long toEpochMs(LocalDateTime t) {
        return t == null ? 0 : t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private String genId() {
        return "conv_" + Long.toString(System.currentTimeMillis(), 36)
                + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
    }

    private Optional<String> str(Object o) {
        return o == null ? Optional.empty() : Optional.of(o.toString());
    }

    private boolean bool(Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean isBool) {
            return isBool;
        }
        return Boolean.parseBoolean(o.toString());
    }

    private Optional<String> truncate(String s, int n) {
        return s == null ? Optional.empty()
                : Optional.of(s.length() <= n ? s : s.substring(0, n) + "…");
    }

    /**
     * 从用户消息文本提取业务场景键（EDD 工单号等）。
     * 
     * <p>口径与 {@code ReportAgentFactory.extractTicketNo} 一致（后端生成端同口径，避免漂移）：
     * <ol>
     *   <li>「工单号」关键词后的 token（字母数字+连字符），如「工单号000000...」→ 提取数字串</li>
     *   <li>兜底：字母前缀+数字（如 TICKET001）</li>
     *   <li>兜底：32 位纯数字工单号（TSK_ID，银行批次形态，可前导零开头——定界）；
     *       正则字面与 ReportAgentFactory.extractTicketNo 保持一致（两处注释互指防再漂移，
     *       后端两处同修）。缺失时裸 TSK_ID 首条 user 消息不落 conversation.ticket_no →
     *       前端权威口径 thread.ticket_no 为空、溯源整链断在第一步（V3-F1）</li>
     * </ol>
     * 提不到返回 null（非 EDD 场景/闲聊无工单号）。这是场景特有规则，留在本服务内联，
     * 不下沉为平台公共能力（非所有场景通用）。提取结果按字符串传递，防前导零丢位。
     *
     * @param text 文本。
     * @return 返回处理结果。
     */
    private Optional<String> extractSceneKey(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("工单号?[:：\\s]*([A-Za-z0-9\\-]+)").matcher(text);
        if (m.find()) {
            return Optional.of(m.group(1));
        }
        m = java.util.regex.Pattern.compile("\\b[A-Za-z]+[-_]?\\d{3,}\\b").matcher(text);
        if (m.find()) {
            return Optional.of(m.group());
        }
        m = java.util.regex.Pattern.compile("\\b\\d{32}\\b").matcher(text);
        if (m.find()) {
            return Optional.of(m.group());
        }
        return Optional.empty();
    }
}
