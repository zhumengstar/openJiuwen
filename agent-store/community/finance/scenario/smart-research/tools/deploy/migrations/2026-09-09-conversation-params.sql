-- 批2 会话级参数方案（doc/plans/模型网关参数与思考方言方案-2026-09-09.md §三/§七）
-- conversation：会话级采样/思考参数列（写作模型卡高级参数折叠区 → conversation.params）
--
-- 适用：存量库升级（新库由 schema.sql 直接建列）。
-- 幂等说明：ALTER 需按列存在性手工判断（MySQL 无 IF NOT EXISTS for ADD COLUMN）；
-- lead 启动兜底 ConversationSchemaMigrator + ddl-auto:update 会自动补列，本文件供
-- DBA 手工执行或核对用。

-- 1) 会话级采样/思考参数（LlmParams.toMap 结构，与 model_config.params 同构）
ALTER TABLE conversation ADD COLUMN params TEXT;

-- 2) 存量库若缺会话覆盖模型列（schema.sql 早期版本遗漏）一并补齐
ALTER TABLE conversation ADD COLUMN IF NOT EXISTS model_config_id VARCHAR(64);
