-- 批1 网关参数方案（doc/plans/模型网关参数与思考方言方案-2026-09-09.md §七）
-- model_config：采样/思考参数 JSON 列 + provider 语义收口为接口格式枚举
--
-- 适用：存量库升级（新库由 schema.sql 直接建列）。
-- 幂等说明：ALTER 需按列存在性手工判断（MySQL 无 IF NOT EXISTS for ADD COLUMN）；
-- lead 启动兜底 ModelConfigSchemaMigrator 会自动补列 + provider 探测回填，本文件供
-- DBA 手工执行或核对用。

-- 1) 采样/思考参数列（LlmParams.toMap 结构）
ALTER TABLE model_config ADD COLUMN params TEXT;

-- 2) provider 存量失真值回填（apiBase 域名为主、模型名为辅，与 ApiFormatDetector 同规则；
--    lead 启动兜底也会自动跑一遍，此段可省）。已是其他值的行不动。
UPDATE model_config SET provider = 'glm'
  WHERE provider IN ('openai', 'azure') AND api_base LIKE '%bigmodel.cn%';
UPDATE model_config SET provider = 'glm'
  WHERE provider IN ('openai', 'azure') AND (api_base LIKE '%zhipuai%' OR api_base LIKE '%zhipu%');
UPDATE model_config SET provider = 'deepseek'
  WHERE provider IN ('openai', 'azure') AND api_base LIKE '%deepseek%';
UPDATE model_config SET provider = 'qwen'
  WHERE provider IN ('openai', 'azure') AND (api_base LIKE '%dashscope%' OR api_base LIKE '%aliyuncs%');
UPDATE model_config SET provider = 'doubao'
  WHERE provider IN ('openai', 'azure') AND (api_base LIKE '%volces.com%' OR api_base LIKE '%volcengine%');
