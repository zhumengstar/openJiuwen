-- =====================================================
-- 智能信贷审核系统 - 数据库 Schema
-- 版本：V1.0
-- 创建日期：2026-01-26
-- =====================================================

-- 启用 UUID 扩展
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

-- =====================================================
-- 表 1: roles - 角色表
-- =====================================================
CREATE TABLE roles (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  role_name VARCHAR(50) NOT NULL UNIQUE,
  description TEXT,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE roles IS '系统角色定义表';
COMMENT ON COLUMN roles.role_name IS '角色名称：客户经理、录审专员、审批专家、业务专家';

-- =====================================================
-- 表 2: users - 用户表
-- =====================================================
CREATE TABLE users (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  role_id UUID NOT NULL REFERENCES roles(id),
  name VARCHAR(50) NOT NULL,
  username VARCHAR(50) NOT NULL UNIQUE,
  email VARCHAR(100),
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE users IS '系统用户表';
COMMENT ON COLUMN users.role_id IS '关联角色 ID';

CREATE INDEX idx_users_role_id ON users(role_id);

-- =====================================================
-- 表 3: stages - 审核阶段表
-- =====================================================
CREATE TABLE stages (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  stage_name VARCHAR(50) NOT NULL UNIQUE,
  sort_order INTEGER NOT NULL,
  description TEXT,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE stages IS '审核阶段定义表';
COMMENT ON COLUMN stages.stage_name IS '阶段名称：材料录入审核、业务审批、审批完成';
COMMENT ON COLUMN stages.sort_order IS '阶段排序顺序';

-- =====================================================
-- 表 4: statuses - 状态表
-- =====================================================
CREATE TABLE statuses (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  stage_id UUID NOT NULL REFERENCES stages(id),
  status_name VARCHAR(50) NOT NULL,
  status_type VARCHAR(20) NOT NULL CHECK (status_type IN ('进行中', '成功', '失败', '待处理')),
  sort_order INTEGER NOT NULL,
  description TEXT,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
  UNIQUE(stage_id, status_name)
);

COMMENT ON TABLE statuses IS '状态定义表';
COMMENT ON COLUMN statuses.stage_id IS '所属阶段 ID';
COMMENT ON COLUMN statuses.status_type IS '状态类型：进行中、成功、失败、待处理';

CREATE INDEX idx_statuses_stage_id ON statuses(stage_id);

-- =====================================================
-- 表 5: applications - 申请表
-- =====================================================
CREATE TABLE applications (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  application_number VARCHAR(50) NOT NULL UNIQUE,
  applicant_name VARCHAR(100) NOT NULL,
  id_number VARCHAR(50) NOT NULL,
  bank_account VARCHAR(50),
  application_amount DECIMAL(15, 2) NOT NULL,
  application_type VARCHAR(20) NOT NULL CHECK (application_type IN ('个人信贷', '企业信贷')),
  current_stage_id UUID NOT NULL REFERENCES stages(id),
  current_status_id UUID NOT NULL REFERENCES statuses(id),
  created_by UUID NOT NULL REFERENCES users(id),
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
  updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE applications IS '信贷申请主表';
COMMENT ON COLUMN applications.application_number IS '申请编号（格式：CR + YYMMDD + 序号）';
COMMENT ON COLUMN applications.application_type IS '申请类型：个人信贷、企业信贷';
COMMENT ON COLUMN applications.current_stage_id IS '当前所在阶段';
COMMENT ON COLUMN applications.current_status_id IS '当前状态';

CREATE INDEX idx_applications_number ON applications(application_number);
CREATE INDEX idx_applications_stage ON applications(current_stage_id);
CREATE INDEX idx_applications_status ON applications(current_status_id);
CREATE INDEX idx_applications_created_by ON applications(created_by);

-- =====================================================
-- 表 6: material_types - 材料类型表
-- =====================================================
CREATE TABLE material_types (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  type_name VARCHAR(50) NOT NULL,
  applicable_type VARCHAR(20) NOT NULL CHECK (applicable_type IN ('个人信贷', '企业信贷', '通用')),
  is_required BOOLEAN DEFAULT TRUE,
  sort_order INTEGER NOT NULL,
  description TEXT,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
  UNIQUE(type_name, applicable_type)
);

COMMENT ON TABLE material_types IS '材料类型定义表';
COMMENT ON COLUMN material_types.applicable_type IS '适用类型：个人信贷、企业信贷、通用';
COMMENT ON COLUMN material_types.is_required IS '是否必需材料';

-- =====================================================
-- 表 7: materials - 材料记录表
-- =====================================================
CREATE TABLE materials (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  application_id UUID NOT NULL REFERENCES applications(id) ON DELETE CASCADE,
  material_type_id UUID NOT NULL REFERENCES material_types(id),
  upload_status VARCHAR(20) NOT NULL DEFAULT '未上传' CHECK (upload_status IN ('未上传', '已上传', '待补充')),
  validation_status VARCHAR(20) DEFAULT '未校验' CHECK (validation_status IN ('未校验', '待审核', '审核中', '通过', '不通过', '待补件')),
  uploaded_by UUID REFERENCES users(id),
  validated_by UUID REFERENCES users(id),
  uploaded_at TIMESTAMP WITH TIME ZONE,
  validated_at TIMESTAMP WITH TIME ZONE,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
  updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE materials IS '材料记录表（每个申请的每种材料一条记录）';
COMMENT ON COLUMN materials.upload_status IS '上传状态：未上传、已上传、待补充';
COMMENT ON COLUMN materials.validation_status IS '校验状态：未校验、待审核、审核中、通过、不通过、待补件';

CREATE INDEX idx_materials_application ON materials(application_id);
CREATE INDEX idx_materials_type ON materials(material_type_id);
CREATE INDEX idx_materials_upload_status ON materials(upload_status);
CREATE INDEX idx_materials_validation_status ON materials(validation_status);

-- =====================================================
-- 表 8: material_files - 材料文件表
-- =====================================================
CREATE TABLE material_files (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  material_id UUID NOT NULL REFERENCES materials(id) ON DELETE CASCADE,
  file_name VARCHAR(255) NOT NULL,
  file_path VARCHAR(500) NOT NULL,
  file_size INTEGER,
  file_type VARCHAR(50),
  page_number INTEGER DEFAULT 1,
  uploaded_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE material_files IS '材料文件表（支持单个材料多文件/多页）';
COMMENT ON COLUMN material_files.page_number IS '文件页码（多页材料使用）';

CREATE INDEX idx_material_files_material ON material_files(material_id);

-- =====================================================
-- 表 9: ocr_results - OCR 解析结果表
-- =====================================================
CREATE TABLE ocr_results (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  file_id UUID NOT NULL REFERENCES material_files(id) ON DELETE CASCADE,
  parsed_data JSONB NOT NULL,
  confidence_score DECIMAL(5, 2),
  ocr_engine VARCHAR(50),
  parsed_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE ocr_results IS 'OCR 解析结果表';
COMMENT ON COLUMN ocr_results.parsed_data IS '结构化解析数据（JSON 格式）';
COMMENT ON COLUMN ocr_results.confidence_score IS 'OCR 置信度分数（0-100）';

CREATE INDEX idx_ocr_results_file ON ocr_results(file_id);

-- =====================================================
-- 表 10: validation_results - 校验结果表
-- =====================================================
CREATE TABLE validation_results (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  material_id UUID NOT NULL REFERENCES materials(id) ON DELETE CASCADE,
  rule_name VARCHAR(100) NOT NULL,
  rule_category VARCHAR(50),
  rule_result VARCHAR(20) NOT NULL CHECK (rule_result IN ('通过', '不通过', '警告')),
  error_message TEXT,
  error_details JSONB,
  validated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE validation_results IS '材料校验结果表（每条规则一条记录）';
COMMENT ON COLUMN validation_results.rule_name IS '规则名称';
COMMENT ON COLUMN validation_results.rule_category IS '规则分类：格式校验、内容校验、逻辑校验';
COMMENT ON COLUMN validation_results.rule_result IS '规则结果：通过、不通过、警告';
COMMENT ON COLUMN validation_results.error_details IS '错误详情（JSON 格式，包含坐标等）';

CREATE INDEX idx_validation_results_material ON validation_results(material_id);
CREATE INDEX idx_validation_results_result ON validation_results(rule_result);

-- =====================================================
-- 表 11: operation_logs - 操作日志表
-- =====================================================
CREATE TABLE operation_logs (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  application_id UUID NOT NULL REFERENCES applications(id) ON DELETE CASCADE,
  operator_id UUID NOT NULL REFERENCES users(id),
  operation_type VARCHAR(50) NOT NULL,
  operation_content TEXT NOT NULL,
  metadata JSONB,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE operation_logs IS '操作日志表（全流程操作追溯）';
COMMENT ON COLUMN operation_logs.operation_type IS '操作类型：创建申请、上传材料、审核材料、打回、补件、通过、拒绝';
COMMENT ON COLUMN operation_logs.operation_content IS '操作内容描述';
COMMENT ON COLUMN operation_logs.metadata IS '操作元数据（JSON 格式）';

CREATE INDEX idx_operation_logs_application ON operation_logs(application_id);
CREATE INDEX idx_operation_logs_operator ON operation_logs(operator_id);
CREATE INDEX idx_operation_logs_type ON operation_logs(operation_type);
CREATE INDEX idx_operation_logs_created ON operation_logs(created_at);

-- =====================================================
-- 表 12: rejection_reasons - 打回原因表
-- =====================================================
CREATE TABLE rejection_reasons (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  material_id UUID REFERENCES materials(id) ON DELETE CASCADE,
  material_type_id UUID REFERENCES material_types(id),
  reason_category VARCHAR(50) NOT NULL,
  reason_text TEXT NOT NULL,
  is_predefined BOOLEAN DEFAULT TRUE,
  created_by UUID REFERENCES users(id),
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE rejection_reasons IS '打回原因表（预定义 + 自定义）';
COMMENT ON COLUMN rejection_reasons.material_id IS '关联材料 ID（实际打回记录）';
COMMENT ON COLUMN rejection_reasons.material_type_id IS '关联材料类型 ID（预定义原因模板）';
COMMENT ON COLUMN rejection_reasons.reason_category IS '原因分类：图片质量、内容缺失、信息不符';
COMMENT ON COLUMN rejection_reasons.is_predefined IS '是否预定义原因';

CREATE INDEX idx_rejection_reasons_material ON rejection_reasons(material_id);
CREATE INDEX idx_rejection_reasons_type ON rejection_reasons(material_type_id);

-- =====================================================
-- 表 13: notifications - 通知表
-- =====================================================
CREATE TABLE notifications (
  id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
  recipient_id UUID NOT NULL REFERENCES users(id),
  application_id UUID REFERENCES applications(id) ON DELETE CASCADE,
  notification_type VARCHAR(50) NOT NULL,
  title VARCHAR(200) NOT NULL,
  content TEXT NOT NULL,
  is_read BOOLEAN DEFAULT FALSE,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

COMMENT ON TABLE notifications IS '系统通知表';
COMMENT ON COLUMN notifications.notification_type IS '通知类型：材料打回、审核通过、补件完成';
COMMENT ON COLUMN notifications.is_read IS '是否已读';

CREATE INDEX idx_notifications_recipient ON notifications(recipient_id);
CREATE INDEX idx_notifications_application ON notifications(application_id);
CREATE INDEX idx_notifications_read ON notifications(is_read);

-- =====================================================
-- 触发器：更新 updated_at 字段
-- =====================================================
CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
  NEW.updated_at = NOW();
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER update_applications_updated_at
  BEFORE UPDATE ON applications
  FOR EACH ROW
  EXECUTE FUNCTION update_updated_at_column();

CREATE TRIGGER update_materials_updated_at
  BEFORE UPDATE ON materials
  FOR EACH ROW
  EXECUTE FUNCTION update_updated_at_column();

-- =====================================================
-- 索引优化
-- =====================================================
-- 复合索引用于常见查询
CREATE INDEX idx_materials_app_type ON materials(application_id, material_type_id);
CREATE INDEX idx_materials_status_combo ON materials(validation_status, upload_status);
