import type { WizardState, AgentDefinition, WorkflowPhase, TemplateSection, WorkflowNode, ChapterDraft, BatchDraft, RetrievalChannel, CapabilityState } from './types';
import type { McpService, ModelConfig, SkillItem } from '../../types';
import { ARBITRATION_STRATEGIES, PLATFORM_DB_KEY, TRACE_MAP, TRUSTED_SITE_OPTIONS, defaultCapabilities, qualitySkillCandidates } from './capabilities';
import type { TrustedSite } from './capabilities';

/**
 * WizardState ⇄ AgentDefinition 映射。
 *
 * 运行时消费语义（已核实，勿破坏）：
 *  - workflow.phases 按列表顺序消费；phase 内多节点同 super-step 并行、phase 间 barrier；
 *    并行批次 = 多个 chapter_writing phase（par:true → parallel:true）。
 *  - 运行时按 workflowNodeId == "draft_" + skillName 反查章号/章名，node.skill 是执行权威；
 *    同技能多章 → draft_<skill>_2/_3（章号解析可能错位，故 UI 对重复绑定做软告警）。
 *  - 绝不写 def.tools：非空会整体替换内置工具集（search_kb 等）。
 *  - retrieve 固定首 phase、assemble 固定末 phase（ReportAgentFactory 按 type 分发执行器）。
 */

/** 迁移自旧 AgentBuilder：def 无 phases 时按 sections 顺序兜底生成「每章一 phase 全串行」。 */
export function normalizePhases(def: AgentDefinition): WorkflowPhase[] {
  const existing: WorkflowPhase[] | undefined = def.workflow?.phases;
  if (existing && existing.length > 0) return existing;
  const sections: TemplateSection[] = def.template?.sections || [];
  const phases: WorkflowPhase[] = [
    { phase: 0, type: 'pre_retrieval', parallel: false, chapters: ['retrieve'] },
  ];
  let idx = 1;
  for (const s of sections) {
    const nodeId = s.workflowNodeId || `draft_${idx}`;
    phases.push({ phase: idx, type: 'chapter_writing', parallel: false, chapters: [nodeId] });
    idx++;
  }
  phases.push({ phase: idx, type: 'post_processing', parallel: false, chapters: ['assemble'] });
  return phases;
}

/** 发布/预热用的 SOP 占位文本：手动编排的摘要（build 接口必填 sopDescription）。 */
export function buildSopText(state: WizardState): string {
  const parts: string[] = [];
  if (state.name) parts.push(state.name);
  if (state.desc) parts.push(state.desc);
  const chapters = state.batches.flatMap((b) => b.chapters);
  if (chapters.length > 0) {
    const list = chapters
      .map((c, i) => `第${c.no ?? i + 1}章 ${c.name}${c.skill ? `（技能：${c.skill}）` : ''}`)
      .join('；');
    parts.push(`章节：${list}`);
  }
  const text = `手动编排报告智能体。${parts.join('。')}`;
  return text.length > 500 ? text.slice(0, 500) : text;
}

/** 校验：至少 1 章节，且每章已绑技能（比原型严一条：空 skill 会落入后端旧版全稿起草路径）；
 *  检索渠道至少勾选一项（声明层必选，保障发布后有可用的检索来源）。
 *  知识库/MCP 不做必填强校验。
 *
 *  **自由写作例外**（`state.freeWriting`，判据是 def 自己的标志，不是 agentId 白名单）：它的章节与小节
 *  由对话在运行时生成，创建页**不显示章节编排**——故三条章节类校验整组跳过，「数据源与检索」照旧。
 *
 *  ⚠ 历史：!855 曾在这里直接返 `blockedReason` 把自由写作**整个拦死**（当时是对的——保存会用
 *  `toDefinition` 重建 def 并丢掉 `freeWriting`，护栏是唯一防线）。本次把 `toDefinition` 改成
 *  往返保真之后，拦死就没必要了，改成放行。 */
export function validateState(state: WizardState): { ok: boolean; missing: string[] } {
  const missing: string[] = [];
  if (!state.freeWriting) {
    const chapters = state.batches.flatMap((b) => b.chapters);
    if (chapters.length === 0) missing.push('章节');
    // 章名=报告成稿标题：空名起步后必须挡空名发布，避免空白章节标题进生产报告
    if (chapters.some((c) => !c.name.trim())) missing.push('章节名称');
    if (chapters.some((c) => !c.skill)) missing.push('章节技能绑定');
  }
  if (state.cap.retrieval.length === 0) missing.push('数据源与检索（至少勾选一项）');
  return { ok: missing.length === 0, missing };
}

/**
 * WizardState → AgentDefinition。
 * @param agentId 复用预热 build 返回 def 里的 agentId——保证 entity.agent_id 列与注册 agentId 一致。
 */
export function toDefinition(state: WizardState, agentId: string, mcps: McpService[], models: ModelConfig[]): AgentDefinition {
  const sections: TemplateSection[] = [];
  const nodes: WorkflowNode[] = [{ id: 'retrieve', type: 'retrieve' }];
  const phases: WorkflowPhase[] = [
    { phase: 0, type: 'pre_retrieval', parallel: false, chapters: ['retrieve'] },
  ];
  const skillCount = new Map<string, number>();
  const skills: string[] = [];

  const emitted: { c: ChapterDraft; nodeId: string }[] = [];
  const emitChapter = (c: ChapterDraft): string => {
    const skill = c.skill || '';
    const n = (skillCount.get(skill) || 0) + 1;
    skillCount.set(skill, n);
    const nodeId = n > 1 ? `draft_${skill}_${n}` : `draft_${skill}`;
    nodes.push({ id: nodeId, type: 'draft', skill, dependsOn: ['retrieve'] });
    if (skill && !skills.includes(skill)) skills.push(skill);
    emitted.push({ c, nodeId });
    return nodeId;
  };

  // 非空批次 → 各自一个 chapter_writing phase（空批次剔除，不进 def）——批次顺序 = 写作顺序
  for (const b of state.batches) {
    if (b.chapters.length === 0) continue;
    const chapterIds = b.chapters.map(emitChapter);
    phases.push({
      phase: phases.length,
      type: 'chapter_writing',
      parallel: b.par,
      chapters: chapterIds,
    });
  }
  phases.push({ phase: phases.length, type: 'post_processing', parallel: false, chapters: ['assemble'] });
  nodes.push({ id: 'assemble', type: 'assemble' });

  // sections（报告成稿章节，章号 = 本数组顺序）与 phases（写作顺序）解耦输出：
  // 运行时按 template.sections 顺序定章号（ReportAgentFactory：第 N 章 ↔ sections.get(N-1)），
  // 拖拽排序只改 phases（写作顺序），不改章节编号——章号跟随章节创建时的序（ChapterDraft.no），
  // 无 no 的旧状态回退按写作顺序（与旧行为一致）。nodeId 绑定不受排序影响（按章节 id 关联）。
  const ordered = [...emitted].sort(
    (a, b) => (a.c.no ?? Number.MAX_SAFE_INTEGER) - (b.c.no ?? Number.MAX_SAFE_INTEGER)
  );
  for (const { c, nodeId } of ordered) {
    sections.push({
      name: c.name,
      layout: 'paragraph',
      fields: [{ key: 'content', label: '内容', type: 'richtext' }],
      citations: true,
      workflowNodeId: nodeId,
      desc: c.desc,
    });
  }

  const model = models.find((m) => m.id === state.modelId);
  // 非标字段 slug（desc 同款先例）：隐藏透传字段（无 UI），历史 def 回灌后原样回写，
  // 保证老 agent 重发后碎片目录不变名；新建 agent 无此字段，由生成器按 sanitize(agentId) 派生目录名
  const slugRaw = state.slug?.trim().toLowerCase();
  const slug = slugRaw && /^[a-z][a-z0-9-]{1,38}$/.test(slugRaw) ? slugRaw : undefined;
  // 公共技能（质检技能绑定 → 运行时下载到 common/ 子目录，SkillUseRail 注入协调层）：
  // 勾质检且已绑技能 → qualitySkill 首位 + 透传项去重回写；未勾质检 → 只回写透传项
  // （透传项与质检开关解耦，重发不丢非质检类历史条目；质检类条目由 qualitySkill 控件权威管理）
  const passthrough = (state.commonSkillsPassthrough || []).filter((n) => n !== state.qualitySkill);
  const commonSkills = state.cap.qualityCheck && state.qualitySkill
    ? [state.qualitySkill, ...passthrough]
    : passthrough;
  return {
    agentId,
    agentName: state.name || '未命名报告',
    description: state.desc || undefined,
    ...(slug ? { slug } : {}),
    // 自由写作标志：**必须回写**，丢了智能体当场退化成普通模板智能体（工具面换回 start_report、
    // MCP/KB/章名/大纲的动态解析全失效），且没有任何报错。只在本来就有该标志时才写——
    // 新建的 agent 拿不到它，等于「全局唯一、不允许新建自由写作」由数据结构保证。
    ...(state.freeWriting ? { freeWriting: true } : {}),
    // sopDescription：publish 里 description 为空时的兜底（AgentBuilderService:654-655）；
    // description 在向导里可被清空，两个都丢 → 该 agent 被 IntentRouterAgent 的非空判据滤掉 →
    // 永远路由不到。仅自由写作回写（存量场景 status quo 不变）。
    ...(state.freeWriting && state.sopDescription ? { sopDescription: state.sopDescription } : {}),
    model: model ? {
      provider: model.provider,
      model: model.model,
      // 批2：智能体级参数覆盖（undefined 不写，def 保持干净；后端 JsonInclude.NON_NULL 同理）
      ...(state.modelTemperature != null ? { temperature: state.modelTemperature } : {}),
      ...(state.modelMaxTokens != null ? { maxTokens: state.modelMaxTokens } : {}),
      ...(state.modelTimeout != null ? { timeout: state.modelTimeout } : {}),
      ...(state.modelTopP != null ? { topP: state.modelTopP } : {}),
      ...(state.modelThinkingMode ? { thinkingMode: state.modelThinkingMode } : {}),
      ...(state.modelThinkingEffort ? { thinkingEffort: state.modelThinkingEffort } : {}),
      ...(state.modelThinkingBudget != null ? { thinkingBudget: state.modelThinkingBudget } : {}),
    } : undefined,
    template: { sections },
    workflow: { nodes, phases },
    // skills：存量按章节派生（`emitChapter` 里 push；删章即丢该技能，是期望行为）。
    // 自由写作**没有章节**（创建页也不显示章节编排）→ 派生必为 `[]` → `resolveSkillsForRuntime`
    // 的 allowed=null → 全量下载所有 published 技能（AgentBuilderService:777-789）。只能用透传的
    // def.skills 原样回写。详见 types.ts `skillsPassthrough`。
    skills: state.freeWriting ? (state.skillsPassthrough ?? []) : skills,
    mcp: state.mcpNames.filter((n) => n !== PLATFORM_DB_KEY).map((n) => {
      const m = mcps.find((x) => x.name === n);
      return { id: m?.name || n, name: n, url: m?.url };
    }),
    kb: state.kbNames.map((n) => ({ name: n })),
    ...(commonSkills.length > 0 ? { commonSkills } : {}),
    capabilities: {
      retrieval: state.cap.retrieval,
      arbitration: state.cap.arbitration,
      trusted_sites: state.cap.trustedSites,
      // 域名可信度分级（spec v2 D1）：无编辑 UI，回灌透传防「继续编排→重发布」剥值
      source_credibility: state.cap.sourceCredibility,
      // 溯源：开关控制，开 = 与检索渠道一一对应自动派生（TRACE_MAP）
      traceability: state.cap.traceability ? state.cap.retrieval.map((c) => TRACE_MAP[c].key) : [],
      quality_gate: state.cap.qualityCheck,
      thought_chain: state.cap.thoughtChain,
      // ⚠ 能力键白名单：漏加 rating 会在「继续编排→重发布」时把直插/手改的 capabilities.rating 静默剥掉（source_credibility 同理，已加）
      rating: state.cap.rating,
      // 检索源定向（编排页选源）：未选时省键（存量 def 零变化）；漏加会在重发布时静默剥掉（同上白名单纪律）
      ...(state.cap.searchProvider ? { search_provider: state.cap.searchProvider } : {}),
    },
    // 有意不写：tools（运行时白名单陷阱）
  };
}

/** AgentDefinition → WizardState（历史编排「继续编排」反向灌入）。旧 AI def（无 desc/无 phases）不崩、降级为空。 */
export function fromDefinition(
  defJson: string,
  resources: { mcps: McpService[]; models: ModelConfig[]; skills: SkillItem[] }
): { state: WizardState; agentId: string } | null {
  let def: AgentDefinition;
  try {
    def = JSON.parse(defJson);
  } catch {
    return null;
  }
  const sections: TemplateSection[] = def.template?.sections || [];
  const nodes: WorkflowNode[] = def.workflow?.nodes || [];
  const phases: WorkflowPhase[] = normalizePhases(def);
  const sectionByNode = new Map(sections.map((s) => [s.workflowNodeId || '', s]));
  // 章号 = def.template.sections 顺序（运行时同源：第 N 章 ↔ sections.get(N-1)）；
  // 反向灌入恢复到 ChapterDraft.no，继续编排时拖拽调写作顺序不会扰动编号
  const sectionNoByNode = new Map(sections.map((s, i) => [s.workflowNodeId || '', i + 1]));
  const nodeById = new Map(nodes.map((n) => [n.id, n]));

  const batches: BatchDraft[] = [];
  for (const p of phases) {
    if (p.type !== 'chapter_writing') continue;
    const chapters: ChapterDraft[] = (p.chapters || []).map((nodeId): ChapterDraft => {
      const s = sectionByNode.get(nodeId);
      const node = nodeById.get(nodeId);
      return {
        id: nodeId || `c_${Math.random().toString(36).slice(2)}`,
        no: sectionNoByNode.get(nodeId),
        name: s?.name || node?.skill || nodeId,
        desc: s?.desc || '',
        skill: node?.skill || undefined,
      };
    });
    batches.push({ id: `b_${batches.length}_${Math.random().toString(36).slice(2)}`, par: !!p.parallel, chapters });
  }
  if (batches.length === 0) {
    // 无 chapter_writing phase 的异常 def：按 sections 每章一批次兜底
    for (const [si, s] of sections.entries()) {
      const node = nodes.find((n) => n.id === s.workflowNodeId);
      batches.push({
        id: `b_${batches.length}_${Math.random().toString(36).slice(2)}`,
        par: false,
        chapters: [{ id: s.workflowNodeId || `c_${batches.length}`, no: si + 1, name: s.name, desc: s.desc || '', skill: node?.skill || undefined }],
      });
    }
  }

  const modelId = def.model?.provider
    ? resources.models.find((m) => m.provider === def.model?.provider && m.model === def.model?.model)?.id
    : undefined;
  // 扩展能力回读：旧 def 无 capabilities 字段 → 整体回落默认值；有则逐字段白名单过滤（防脏数据）
  const dcap = def.capabilities;
  const knownChannels: RetrievalChannel[] = ['rag', 'mcp-database', 'mcp-websearch', 'mcp-api'];
  // 仲裁 token 白名单（与后端 ArbitrationRules.from 值域同 PR 锁定）：策略 3 + 排序 2
  const knownArbTokens = [...ARBITRATION_STRATEGIES.map((s) => s.key), 'timestamp', 'credibility'];
  const arbitration = (dcap?.arbitration || []).filter((a) => knownArbTokens.includes(a));
  // 存量归一化：启用但无策略 token（如旧 def ["timestamp"]）补缺省策略——与后端 from() 缺省 MARK_CONFLICT 同口径
  if (arbitration.length > 0 && !ARBITRATION_STRATEGIES.some((s) => arbitration.includes(s.key))) {
    arbitration.unshift('mark_conflict');
  }
  const cap: CapabilityState = dcap
    ? {
        retrieval: (dcap.retrieval || []).filter((c): c is RetrievalChannel => knownChannels.includes(c as RetrievalChannel)),
        arbitration,
        trustedSites: dcap.trusted_sites || [],
        sourceCredibility: dcap.source_credibility || [],
        traceability: (dcap.traceability?.length ?? 0) > 0,
        // MAJOR1（质检四问题后续 spec §7）：读回缺键对齐 runner 口径——LeadDeepAgentRunner
        // .qualityGateEnabled 是「显式 false 才关」（缺省开），读回 ??false 会让老 def（缺键）
        // UI 假显示「关」而运行时真开，用户保存一次即恒写 false → 静默关掉质检。三处口径：
        // runner 缺省开（Java 测试 LeadDeepAgentRunnerQualityGateTest 锁）/ 此处读回缺键=开 /
        // defaultCapabilities 新建 UI 起点=关（保存恒写显式值，无歧义）。
        qualityCheck: dcap.quality_gate ?? true,
        thoughtChain: dcap.thought_chain ?? false,
        rating: dcap.rating ?? false,
        searchProvider: dcap.search_provider || undefined,
      }
    : defaultCapabilities();
  // 可信网站候选：默认 5 个 ∪ def 已配置的自定义域名（name=domain）；勾选集过滤为仍存在于候选中的域名
  const trustedSiteOptions: TrustedSite[] = [
    ...TRUSTED_SITE_OPTIONS,
    ...(dcap?.trusted_sites || [])
      .filter((d) => !TRUSTED_SITE_OPTIONS.some((s) => s.domain === d))
      .map((d) => ({ name: d, domain: d })),
  ];
  const filteredCap: CapabilityState = { ...cap, trustedSites: cap.trustedSites.filter((d) => trustedSiteOptions.some((s) => s.domain === d)) };
  // 公共技能拆分：质检类候选（关键词口径，与质检区下拉同源）命中首个 → qualitySkill 由控件权威管理；
  // 其余条目（非质检类/关键词漏检/第二个质检类）进隐藏透传字段，重发布原样回写不丢
  const qcCandidateNames = new Set(qualitySkillCandidates(resources.skills).map((s) => s.name));
  let qualitySkill: string | undefined;
  const commonSkillsPassthrough: string[] = [];
  for (const name of def.commonSkills || []) {
    if (!qualitySkill && qcCandidateNames.has(name)) qualitySkill = name;
    else commonSkillsPassthrough.push(name);
  }
  return {
    agentId: def.agentId || '',
    state: {
      startMode: 'blank',
      name: def.agentName || '',
      desc: def.description || '',
      slug: def.slug || undefined,
      batches,
      // A4 门同口径归一:声明了 retrieval 勾选且未勾 rag 时,def.kb 视为 stale 不回灌
      // (未勾 rag 时 KB 选择子菜单本就隐藏;残留会在再次发布时照发,与后端下发门矛盾)
      kbNames: filteredCap.retrieval.length > 0 && !filteredCap.retrieval.includes('rag')
        ? []
        : (def.kb || []).map((k) => k.name).filter((n): n is string => !!n),
      mcpNames: (def.mcp || []).map((m) => m.name).filter((n): n is string => !!n),
      modelId,
      // 批2：智能体级参数覆盖回读（历史 def 无参数 → undefined，不覆盖默认）
      modelTemperature: def.model?.temperature,
      modelMaxTokens: def.model?.maxTokens,
      modelTimeout: def.model?.timeout,
      modelTopP: def.model?.topP,
      modelThinkingMode: def.model?.thinkingMode,
      modelThinkingEffort: def.model?.thinkingEffort,
      modelThinkingBudget: def.model?.thinkingBudget,
      cap: filteredCap,
      qualitySkill,
      ...(commonSkillsPassthrough.length > 0 ? { commonSkillsPassthrough } : {}),
      trustedSiteOptions,
      // 自由写作标志透传：validateState 据此跳过章节类校验（创建页不显示章节编排）、
      // toDefinition 据此回写 freeWriting 并改用 skillsPassthrough。
      ...(def.freeWriting ? { freeWriting: true } : {}),
      // skills 透传：见 types.ts —— 自由写作的 skills 无法从章节派生，只能原样带回。
      ...(def.freeWriting && def.skills && def.skills.length > 0 ? { skillsPassthrough: def.skills } : {}),
      ...(def.freeWriting && def.sopDescription ? { sopDescription: def.sopDescription } : {}),
    },
  };
}
