-- 技能表种子（示例环境预置的示例技能，2026-09-09 重排列序+列名化修复：历史 dump 无列名且列序与 schema.sql 不同，
-- 按位置插入会三列错位——skill_name_cn←published / status←日期 / updated_at←中文名→零日期）
INSERT IGNORE INTO skill (name, agent_ids, created_at, description, file_path, file_size, skill_name_cn, status, updated_at) VALUES
  ('consulting-analysis', '["free_report_v1"]', '2026-10-08 12:00:00.000000', '自由写作通用技能包（consulting-analysis）。用于「自由写作」模式：给定任意研究课题，先产出咨询式分析框架与章节骨架，再按确认后的骨架逐章撰写咨询级研究报告（结构化论述、数据对比、GB/T 7714 引用与溯源角标）。当用户要求就某个课题/行业/公司写研究报告、行业分析、市场分析、竞争分析、投资研究，且未指定固定报告模板时，务必使用此 skill。', 'minio://skills/consulting-analysis.zip', 12567, '通用写作技能包', 'published', '2026-10-08 12:00:00.000000'),
  ('consulting-quality', '["free_report_v1"]', '2026-10-12 12:00:00.000000', '自由写作跨章质检技能包（consulting-quality）。声明跨章数字指标词典、语义对判主题组与来源别名组，供报告级质检的跨章数字对账、跨章语义对判、来源多样性、同主题来源一致性四块消费。当用户提及质检、质量、跨章对账、口径一致、数字矛盾时，务必使用此 skill。', 'minio://skills/consulting-quality.zip', 2991, '通用质检技能包', 'published', '2026-10-12 12:00:00.000000');
