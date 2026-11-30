-- ============================================================
-- GenRec Demo - Database Schema & Initialization
-- 生成式推荐系统演示项目 数据库初始化脚本
-- ============================================================

CREATE DATABASE IF NOT EXISTS genrec_demo DEFAULT CHARACTER SET utf8mb4;
USE genrec_demo;

-- 1. customer - 客户主数据表
CREATE TABLE IF NOT EXISTS customer (
    customer_id     VARCHAR(20) PRIMARY KEY COMMENT '客户ID，如CUST-00001',
    name            VARCHAR(50) NOT NULL COMMENT '客户姓名',
    age             INT NOT NULL COMMENT '客户年龄',
    gender          VARCHAR(10) DEFAULT '未填写' COMMENT '性别',
    asset_tier      VARCHAR(50) NOT NULL COMMENT '资产分层',
    risk_level      VARCHAR(4) NOT NULL COMMENT '风险承受能力等级 C1-C5',
    lifecycle_stage VARCHAR(30) NOT NULL COMMENT '生命周期阶段',
    annual_income   DECIMAL(12,2) DEFAULT 0 COMMENT '年收入',
    occupation      VARCHAR(50) DEFAULT '' COMMENT '职业',
    service_grid_id VARCHAR(20) DEFAULT NULL COMMENT '所属服务网格ID',
    created_at      DATETIME DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    INDEX idx_risk_level (risk_level),
    INDEX idx_service_grid (service_grid_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='客户主数据表';

-- 2. risk_profile - 风险测评记录表
CREATE TABLE IF NOT EXISTS risk_profile (
    id                   INT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    customer_id          VARCHAR(20) NOT NULL COMMENT '客户ID',
    risk_level           VARCHAR(4) NOT NULL COMMENT '风险等级',
    risk_label           VARCHAR(20) NOT NULL COMMENT '风险标签',
    age_group            VARCHAR(10) DEFAULT '' COMMENT '年龄段',
    total_assets         DECIMAL(14,2) DEFAULT 0 COMMENT '总资产',
    experience_level     VARCHAR(10) DEFAULT '' COMMENT '投资经验等级',
    assess_date          DATE DEFAULT NULL COMMENT '测评日期',
    expire_date          DATE DEFAULT NULL COMMENT '过期日期',
    questionnaire_snapshot JSON NULL COMMENT '测评问卷快照',
    INDEX idx_customer_id (customer_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风险测评记录表';

-- 3. service_grid - 112网格服务关系表
CREATE TABLE IF NOT EXISTS service_grid (
    grid_id      VARCHAR(20) PRIMARY KEY COMMENT '网格ID',
    rm_id        VARCHAR(20) NOT NULL COMMENT '客户经理ID',
    ia_ids       JSON NOT NULL COMMENT '投顾IDs (JSON数组)',
    customer_ids JSON NOT NULL COMMENT '客户IDs (JSON数组)'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='112网格服务关系表';

-- 4. product - 产品目录表（列须与 backend/app/db/models.py 的 Product 保持一致）
CREATE TABLE IF NOT EXISTS product (
    product_id      VARCHAR(20) PRIMARY KEY COMMENT '产品ID，如PROD-00001',
    name            VARCHAR(100) NOT NULL COMMENT '产品名称',
    category        VARCHAR(30) NOT NULL COMMENT '产品类别：存款/固收理财/固收+/混合基金/权益基金/保险/信托私募/结构化产品',
    risk_level      VARCHAR(4) NOT NULL COMMENT '风险等级 R1-R5',
    risk_level_num  TINYINT NOT NULL COMMENT '风险等级数值 1-5',
    maturity        VARCHAR(20) DEFAULT '' COMMENT '期限',
    expected_return VARCHAR(30) DEFAULT '' COMMENT '预期收益',
    min_amount      DECIMAL(12,2) DEFAULT 0 COMMENT '起投金额',
    features        VARCHAR(500) DEFAULT '' COMMENT '产品特点',
    life_stage_tags VARCHAR(100) DEFAULT '' COMMENT '生命周期标签',
    attributes_text TEXT COMMENT '属性文本',
    image_url       VARCHAR(255) DEFAULT '' COMMENT '产品图片URL',
    -- 基本信息
    currency        VARCHAR(10) DEFAULT 'CNY' COMMENT '产品币种',
    asset_class     VARCHAR(20) DEFAULT '' COMMENT '资产类别',
    strategy        VARCHAR(50) DEFAULT '' COMMENT '投资策略',
    geography       VARCHAR(30) DEFAULT '' COMMENT '投资区域',
    -- 发行机构
    issuer_name     VARCHAR(60) DEFAULT '' COMMENT '发行机构名称',
    issuer_type     VARCHAR(20) DEFAULT '' COMMENT '机构类型：银行/理财子/公募基金/保险/信托/券商',
    -- 风险与收益
    capital_protection VARCHAR(4) DEFAULT '否' COMMENT '是否保本（是/否）',
    complexity      VARCHAR(10) DEFAULT '中' COMMENT '产品复杂度（低/中/高）',
    liquidity       VARCHAR(10) DEFAULT '中' COMMENT '流动性（高/中/低）',
    -- 费用
    subscription_fee VARCHAR(10) DEFAULT '0' COMMENT '认购费',
    management_fee  VARCHAR(10) DEFAULT '0' COMMENT '管理费(年化)',
    redemption_fee  VARCHAR(10) DEFAULT '0' COMMENT '赎回费',
    -- 适当性（连接客户风险承受能力 C1-C5）
    target_client_type VARCHAR(30) DEFAULT '私银客户' COMMENT '目标客户类型',
    min_risk_level  VARCHAR(4) DEFAULT 'C1' COMMENT '适配客户风险等级下限',
    min_investment_horizon VARCHAR(20) DEFAULT '' COMMENT '最短持有期',
    INDEX idx_category (category),
    INDEX idx_risk_level_num (risk_level_num)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='产品目录表';

-- 5. product_sid - 产品SID映射表
CREATE TABLE IF NOT EXISTS product_sid (
    id          INT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    product_id  VARCHAR(20) NOT NULL COMMENT '产品ID',
    sid_str     VARCHAR(64) NOT NULL COMMENT 'SID完整字符串',
    sid_seg1    VARCHAR(8) NOT NULL COMMENT 'SID段1',
    sid_seg2    VARCHAR(8) NOT NULL COMMENT 'SID段2',
    sid_seg3    VARCHAR(8) NOT NULL COMMENT 'SID段3',
    token_count TINYINT DEFAULT 3 COMMENT 'token数量',
    created_at  DATETIME DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    INDEX idx_product_id (product_id),
    INDEX idx_sid_str (sid_str)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='产品SID映射表';

-- 6. holding - 客户持仓表
CREATE TABLE IF NOT EXISTS holding (
    id          INT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    customer_id VARCHAR(20) NOT NULL COMMENT '客户ID',
    product_id  VARCHAR(20) NOT NULL COMMENT '产品ID',
    amount      DECIMAL(14,2) DEFAULT 0 COMMENT '持仓金额',
    open_date   DATE DEFAULT NULL COMMENT '开户日期',
    status      VARCHAR(20) DEFAULT 'active' COMMENT '持仓状态',
    INDEX idx_customer_id (customer_id),
    INDEX idx_product_id (product_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='客户持仓表';

-- 7. behavior_log - 行为日志表
CREATE TABLE IF NOT EXISTS behavior_log (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    customer_id      VARCHAR(20) NOT NULL COMMENT '客户ID',
    product_id       VARCHAR(20) NOT NULL COMMENT '产品ID',
    action_type      VARCHAR(20) NOT NULL COMMENT '行为类型：view/click/adopt',
    timestamp        DATETIME NOT NULL COMMENT '行为时间',
    duration_seconds INT DEFAULT 0 COMMENT '停留时长(秒)',
    source           VARCHAR(20) DEFAULT 'browse' COMMENT '来源',
    INDEX idx_customer_ts (customer_id, timestamp),
    INDEX idx_action_type (action_type),
    INDEX idx_product_id (product_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='行为日志表';

-- 8. recommend_log - 推荐留痕表
CREATE TABLE IF NOT EXISTS recommend_log (
    req_id      VARCHAR(64) PRIMARY KEY COMMENT '请求ID',
    customer_id VARCHAR(20) NOT NULL COMMENT '客户ID',
    prompt_hash VARCHAR(64) DEFAULT '' COMMENT 'prompt哈希',
    candidates  JSON COMMENT '推荐候选集',
    result      JSON COMMENT '推荐结果',
    auditor     VARCHAR(50) DEFAULT '' COMMENT '审核人',
    status      VARCHAR(20) DEFAULT 'ok' COMMENT '状态',
    latency_ms  INT DEFAULT 0 COMMENT '延迟(毫秒)',
    created_at  DATETIME DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    INDEX idx_customer_id (customer_id),
    INDEX idx_created_at (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='推荐留痕表';

-- ============================================================
-- 预置数据：服务网格种子数据
-- ============================================================
INSERT INTO service_grid (grid_id, rm_id, ia_ids, customer_ids) VALUES
('GRID-001', 'RM-001', JSON_ARRAY('IA-001','IA-002'), JSON_ARRAY('CUST-00001','CUST-00002')),
('GRID-002', 'RM-002', JSON_ARRAY('IA-003','IA-004'), JSON_ARRAY('CUST-00003','CUST-00004')),
('GRID-003', 'RM-003', JSON_ARRAY('IA-005','IA-006'), JSON_ARRAY('CUST-00005'));