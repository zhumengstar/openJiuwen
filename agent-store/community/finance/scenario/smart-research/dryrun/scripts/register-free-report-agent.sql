-- 自由写作 agent 注册到 DB（free_report_v1）
-- 用法：在服务器执行 register-free-report-agent.sh（自动提取 DB 配置 + 读 free-report-agent-def.json + INSERT）
--   bash dryrun/scripts/register-free-report-agent.sh
-- 或手动：替换下方 <FREE_REPORT_DEF_JSON> 后 mysql 执行
-- 表结构(agent_definitions)：id / agent_id / agent_name / report_type / definition_json / status / version / created_by / created_at / updated_at
--
-- ✅ 2026-10-12 起镜像已内置启动种子化（agents/lead-agent/seed/ + FreeWritingPresetSeeder，只补缺不覆盖）：
--    新装/镜像更新环境启动即自动注册 def+注册表+依赖技能 consulting-analysis，无需再跑本脚本。
--    本脚本保留给「手工重置 / 镜像未含种子」场景；种子 def 与本脚本数据源同源
--    （一致性由 FreeWritingPresetSeedSyncTest 锁死）。
--
-- ⚠ <FREE_REPORT_DEF_JSON> 数据源 = tools/deploy/delivery-lite/seed/free-report-agent-def.json
--   （与 agents/lead-agent/seed/free-report-agent-def.json 同步维护，一致性由 FreeWritingPresetSeedSyncTest 锁死；重建/重注册 def 时以它为准，
--   不要走编排页整存整还——toDefinition 不写 tools/commonSkills，且无 capabilities 时回落默认勾选）。
--
-- ⚠⚠ 本脚本只写 agent_definitions。**注册表（agents 表）不会因此有行**——路由与意图识别读的是
--   agents 表（RegistryService.doLoadFromDb → AgentRegistrationEntity）。要让 agent 真正可被路由，
--   还须再发布一次：POST /api/admin/agent-builder/{id}/publish（或管理面「业务智能体编排」页点发布，
--   AgentBuilderService.publish 是 RegistryService.register 的全仓唯一调用点）。
--   验法见文末第二条 SELECT：agents 表查不到就说明必须补发布。
--
-- ⚠ 装配硬门（缺一即坏，详见 doc/plans/自由报告写作模式-开工版-2026-10-08.md §F）：
--   ① workflow.phases 必须非空——LeadDeepAgentRunner:163-166 无豁免抛 IllegalArgumentException；
--      OrchestratorController:1247 据此判 useDeepAgent，为空则"直跑整图"，自由写作工具面根本不注册。
--      内容对自由写作是惰性的（写作 DAG 由 FreeReportStarter.buildPlan 现场建，只 setNodes 不 setPhases）。
--   ② capabilities.traceability 必须含 web_link——否则前端 mergeWritingCapabilities 把 cards.trace 摘掉：
--      溯源页签消失 + 正文角标渲染器失效（降级成纯 Markdown）。静默。
--   ③ def.skills 不能留空，且须与 commonSkills 同值——留空 → resolveSkillsForRuntime allowed=null
--      → 全量下载所有 published skill；同值 → allowed 收窄到 1 个，且因在 commonSkills 里落 common/，
--      不会被 SkillLoader 转成章节模板（SkillLoader:100 显式跳过 common/）。
--   ④ mcp 必须列出 server 名——mergeRuntimeMcpIntoDef 只按名回查注册中心（拿权威 URL/鉴权），
--      不会自动补没列的；留空 → ctx.mcpServers 为空 → ReportAgentFactory:927 拒写门拦截。
--      只写名字不写 URL，避免把环境地址写进仓库。
--
-- 核对（执行前）：
SELECT agent_id FROM agent_definitions WHERE agent_id='free_report_v1';

-- agent_definitions：自由写作 agent-def(json)
INSERT IGNORE INTO agent_definitions (id, agent_id, agent_name, report_type, definition_json, status, version, created_by, created_at, updated_at)
VALUES ('free-report-v1', 'free_report_v1', '自由写作', 'free-report', '<FREE_REPORT_DEF_JSON>', 'published', 1, 'admin', NOW(), NOW());

-- 核对（执行后）：第一条=def 落库；第二条=注册表（空则须补 publish）
SELECT agent_id, status, report_type, LENGTH(definition_json) AS json_len FROM agent_definitions WHERE agent_id='free_report_v1';
SELECT agent_id, endpoint, status FROM agents WHERE agent_id='free_report_v1';
