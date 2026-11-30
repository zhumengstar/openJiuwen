-- =============================================================================
-- 预置用户种子（统一登录，密码为预置值，BCrypt 哈希已预生成，明文不入库）
--
-- 为什么是独立文件、不放 schema.sql：
--   schema.sql 在 mysql 容器 init 阶段执行，且其「ADD COLUMN IF NOT EXISTS」是 MariaDB 专用语法、
--   MySQL 8.0 会在第 106 行直接报错中断；sys_user 表实为 lead 启动时 JPA(ddl-auto) 创建
--   （created_at/updated_at 为 datetime(6) NOT NULL 无默认值），故用户种子须在 lead 启动后再应用
--   （deploy-docker.sh 的 step_seed_users），并显式提供时间列。
--
-- 幂等/权威：id 主键，ON DUPLICATE KEY UPDATE 每次部署都把密码回归为下方预置哈希，
--   根治「首启动吃错 env 里的 JWT_DEFAULT_PASSWORD」导致的预置密码漂移。
-- =============================================================================
INSERT INTO sys_user (id, username, role_ids, status, password_hash, created_at, updated_at) VALUES
  ('u1', '演示信贷', '["credit_analyst"]', 'active', '$2a$10$G7GNmp6tBfcoXAxjq3oV.uxxM1.IvSeh5hXJ5X62ANBk7DtlHpSpm', NOW(), NOW()),
  ('u2', '演示投研', '["research_analyst","credit_analyst"]', 'active', '$2a$10$jAM86KP/IEqCZnDletsQveeKPLnErEqByYokheJ6ZIfw68puE4hTa', NOW(), NOW()),
  ('u4', 'admin', '["admin"]', 'active', '$2a$10$A/IAYqFFXTv3cy3kHGcE3ulgpJAob26uoVdrLZ6B2o2kcae7Id7B.', NOW(), NOW())
ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash), updated_at = NOW();
