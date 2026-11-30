-- ============================================================
-- 量化因子挖掘子系统 — MySQL 表结构
-- 执行前请先: USE stock_dryrun_agent_db; （或你的业务库名）
-- 表名均以 factor_mining_ 开头
-- 应用侧因子挖掘仅读写上述表；预置池/样例以 factor_mining_bootstrap_*.json 为准，文末 INSERT 由 sql/json_to_factor_mining_inserts.py 自 JSON 生成（勿手改 INSERT）。
-- ============================================================

SET NAMES utf8mb4;

-- ------------------------------------------------------------
-- 标的池（内置 + 自定义）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `factor_mining_pools` (
  `id` varchar(64) NOT NULL COMMENT '池 ID，如 CSI_A50、CUSTOM_XXX',
  `name` varchar(128) NOT NULL COMMENT '展示名称',
  `index_code` varchar(32) NOT NULL COMMENT 'Tushare 指数代码，如 DEMO000.SH',
  `description` varchar(512) DEFAULT NULL COMMENT '说明',
  `source` varchar(16) NOT NULL DEFAULT 'custom' COMMENT 'builtin / custom',
  `enabled` tinyint(1) NOT NULL DEFAULT 1 COMMENT '是否启用',
  `deletable` tinyint(1) NOT NULL DEFAULT 1 COMMENT '是否允许删除',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_fm_pools_source` (`source`),
  KEY `idx_fm_pools_enabled` (`enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='因子挖掘-标的池';

-- ------------------------------------------------------------
-- 参考样例（内置 + 用户）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `factor_mining_prompt_examples` (
  `id` varchar(128) NOT NULL COMMENT '样例 ID：builtin_* 或 ex_<uuid>',
  `source` varchar(16) NOT NULL COMMENT 'builtin / user',
  `category_id` varchar(32) DEFAULT NULL,
  `category_label` varchar(64) DEFAULT NULL,
  `pool_id` varchar(64) DEFAULT NULL COMMENT '关联标的池 id',
  `title` varchar(256) DEFAULT NULL,
  `requirement` longtext NOT NULL COMMENT '因子需求描述',
  `deletable` tinyint(1) NOT NULL DEFAULT 1,
  `example_created_at` varchar(32) DEFAULT NULL COMMENT '业务创建时间展示串',
  `row_created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `row_updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_fm_examples_source` (`source`),
  KEY `idx_fm_examples_pool` (`pool_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='因子挖掘-参考样例';

-- ------------------------------------------------------------
-- 任务主体：摘要字段便于列表/筛选（与原先 list_tasks 一致）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `factor_mining_tasks` (
  `task_id` char(36) NOT NULL COMMENT 'UUID',
  `created_at` datetime NOT NULL,
  `prompt` text NOT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'ok' COMMENT 'ok / error',
  `message` text DEFAULT NULL,
  `pool_id` varchar(64) DEFAULT NULL COMMENT '成功任务 data.pool_id',
  `universe` varchar(512) DEFAULT NULL COMMENT '成功任务标的范围摘要',
  `start_date` varchar(16) DEFAULT NULL COMMENT 'YYYYMMDD',
  `end_date` varchar(16) DEFAULT NULL,
  `primary_backtest_mode` varchar(32) DEFAULT NULL COMMENT '兼容顶层 backtest_mode',
  `metric_total_return` double DEFAULT NULL,
  `metric_sharpe` double DEFAULT NULL,
  `metric_max_drawdown` double DEFAULT NULL,
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`task_id`),
  KEY `idx_fm_tasks_created` (`created_at`),
  KEY `idx_fm_tasks_status` (`status`),
  KEY `idx_fm_tasks_pool` (`pool_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='因子挖掘-任务摘要';

-- ------------------------------------------------------------
-- 任务完整结果：与原先单条任务记录中的 data 字段 JSON 一致（成功时；失败可无行）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `factor_mining_task_payload` (
  `task_id` char(36) NOT NULL,
  `payload_json` longtext NOT NULL COMMENT '完整 data 对象 JSON',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`task_id`),
  CONSTRAINT `fk_fm_payload_task` FOREIGN KEY (`task_id`) REFERENCES `factor_mining_tasks` (`task_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='因子挖掘-任务完整结果 JSON';

-- ------------------------------------------------------------
-- 可选：按回测模式拆行，便于按模式统计（与 payload_json 内容对应，应用可不写入）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `factor_mining_task_backtest_blocks` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `task_id` char(36) NOT NULL,
  `backtest_mode` varchar(32) NOT NULL COMMENT 'long_short / sim_trade / account_sim',
  `block_json` longtext NOT NULL COMMENT '该模式下单块 backtests[mode] 的 JSON',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_fm_bt_task_mode` (`task_id`, `backtest_mode`),
  KEY `idx_fm_bt_task` (`task_id`),
  CONSTRAINT `fk_fm_bt_task` FOREIGN KEY (`task_id`) REFERENCES `factor_mining_tasks` (`task_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='因子挖掘-任务回测分块（可选）';

-- ------------------------------------------------------------
-- 预置标的池与参考样例（由 factor_mining_bootstrap_*.json 生成，请勿手改下列 INSERT）
-- 修改数据：编辑上述 JSON 后执行  python sql/json_to_factor_mining_inserts.py --write-init
-- ------------------------------------------------------------

INSERT IGNORE INTO `factor_mining_pools` (`id`, `name`, `index_code`, `description`, `source`, `enabled`, `deletable`) VALUES
  ('CSI_A50', '中证A50', 'DEMO003.SH', '中证A50指数成分股', 'builtin', 1, 0),
  ('HS300', '沪深300', 'DEMO000.SH', '沪深300指数成分股', 'builtin', 1, 0),
  ('SSE50', '上证50', 'DEMO004.SH', '上证50指数成分股', 'builtin', 1, 0),
  ('CSI_A500', '中证A500', 'DEMO005.SH', '中证A500指数成分股', 'builtin', 1, 0),
  ('CSI_A1000', '中证A1000', 'DEMO006.SH', '中证A1000指数成分股', 'builtin', 1, 0),
  ('STAR50', '科创50', 'DEMO007.SH', '科创50指数成分股', 'builtin', 1, 0),
  ('GEM', '创业板指', 'DEMO002.SZ', '创业板指成分股', 'builtin', 1, 0);

INSERT IGNORE INTO `factor_mining_prompt_examples` (`id`, `source`, `category_id`, `category_label`, `pool_id`, `title`, `requirement`, `deletable`, `example_created_at`) VALUES
  ('builtin_style_gem_ma_trend', 'builtin', 'style', '风格/维度型', 'GEM', '创业板指｜双均线趋势', '基于 20 日与 60 日移动平均线（由 close 滚动均值实现）设计趋势跟随因子：如均线多空排列、金叉距离、价格相对均线的位置等；仅用 close 等基础列。', 0, '1970-01-01 00:00:00'),
  ('builtin_style_sse50_div_stability_proxy', 'builtin', 'style', '风格/维度型', 'SSE50', '上证50｜股息稳定（价量代理）', '构造偏「红利/稳定」风格的因子：在仅有 OHLCV 时，用长期低波动、价格回撤小、趋势平缓等近似高股息蓝筹特征；说明无法直接使用股息率数据。', 0, '1970-01-01 00:00:00'),
  ('builtin_style_csi1000_liq_reversal', 'builtin', 'style', '风格/维度型', 'CSI_A1000', '中证1000｜流动性+反转', '兼顾流动性与反转效应：如成交额偏低惩罚、短期超跌反弹信号、或低流动性下的反转强度；仅用日线 OHLCV。', 0, '1970-01-01 00:00:00'),
  ('builtin_style_csi500_value_growth_proxy', 'builtin', 'style', '风格/维度型', 'CSI_A500', '中证500｜价值与成长（价量代理）', '设计复合因子同时刻画「估值与成长」在行情上的代理：如无财报数据，可用长期动量 vs 短期反转、波动率分层、量价趋势一致性等组合描述；仅用 open、high、low、close、volume。', 0, '1970-01-01 00:00:00'),
  ('builtin_style_hs300_breakout', 'builtin', 'style', '风格/维度型', 'HS300', '沪深300｜突破类', '结合收盘价、最高价、最低价构建突破类因子：如收盘接近 N 日高、布林上轨突破、高低区间收窄后扩张等；仅用 OHLCV。', 0, '1970-01-01 00:00:00'),
  ('builtin_ind_gem_high_beta', 'builtin', 'industry', '行业特色型', 'GEM', '创业板指｜高弹性', '设计高弹性因子以捕捉价格快速拉升特征：如短期涨幅、连涨天数、相对高点的距离与成交量放大等；仅用日线 OHLCV。', 0, '1970-01-01 00:00:00'),
  ('builtin_ind_star50_growth', 'builtin', 'industry', '行业特色型', 'STAR50', '科创50｜成长潜力（价量刻画）', '挖掘能反映科技企业成长风格的量化因子（仅用行情）：如中期动量、波动调整后收益、放量突破等，避免使用财报数据，仅用 OHLCV。', 0, '1970-01-01 00:00:00'),
  ('builtin_basic_sse50_lowvol', 'builtin', 'basic', '基础通用型', 'SSE50', '上证50｜低波动蓝筹', '构建低波动率因子以筛选波动较低的蓝筹标的：如多日收益率标准差、ATR 类高低价区间、或长期波动分位；仅用 open、high、low、close、volume。', 0, '1970-01-01 00:00:00'),
  ('builtin_basic_csi1000_liquidity', 'builtin', 'basic', '基础通用型', 'CSI_A1000', '中证1000｜流动性特征', '寻找能反映小盘股流动性特征的量化因子：如成交额、换手率（由 volume×close 近似或相对均量）、振幅等，仅用日线行情列。', 0, '1970-01-01 00:00:00'),
  ('builtin_basic_csi500_pv_reversal', 'builtin', 'basic', '基础通用型', 'CSI_A500', '中证500｜量价反转', '基于收盘价与成交量构建量价反转类因子：如短期涨跌与放量/缩量配合、价量背离等；避免使用未提供的财务字段，仅用 OHLCV。', 0, '1970-01-01 00:00:00'),
  ('builtin_basic_sse50_drawdown_resist', 'builtin', 'basic', '基础通用型', 'SSE50', '上证50｜下跌抵抗', '设计衡量个股下跌抵抗能力的因子：例如近阶段最大回撤、相对低点的修复速度、或下跌日成交量萎缩等，仅用日线 OHLCV。', 0, '1970-01-01 00:00:00'),
  ('builtin_basic_hs300_momentum', 'builtin', 'basic', '基础通用型', 'HS300', '沪深300｜短期价格动量', '挖掘能刻画短期价格动量的量化因子：基于日线收盘价与高低价，可用近5～20日收益、突破或均线距离等；仅用 open、high、low、close、volume。', 0, '1970-01-01 00:00:00');
