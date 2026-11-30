# 数据库设计文档

## 概述

智能信贷审核系统数据库设计，包含 13 张表，支持完整的信贷申请流程：从材料上传、OCR 解析、规则校验到审批决策的全流程管理。

## 数据库结构

### 核心实体（5 张表）

#### 1. roles（角色表）
定义系统 4 个角色：客户经理、录审专员、审批专家、业务专家。

**字段：**
- `id` UUID PK
- `role_name` VARCHAR(50) UNIQUE（角色名称）
- `description` TEXT（描述）
- `created_at` TIMESTAMP

#### 2. users（用户表）
系统用户信息，关联角色。

**字段：**
- `id` UUID PK
- `role_id` UUID FK → roles（关联角色）
- `name` VARCHAR(50)（姓名）
- `username` VARCHAR(50) UNIQUE（用户名）
- `email` VARCHAR(100)（邮箱）
- `created_at` TIMESTAMP

#### 3. stages（审核阶段表）
定义 3 个审核阶段：材料录入审核、业务审批、审批完成。

**字段：**
- `id` UUID PK
- `stage_name` VARCHAR(50) UNIQUE（阶段名称）
- `sort_order` INTEGER（排序顺序）
- `description` TEXT
- `created_at` TIMESTAMP

#### 4. statuses（状态表）
每个阶段的具体状态（9 个状态）。

**字段：**
- `id` UUID PK
- `stage_id` UUID FK → stages（所属阶段）
- `status_name` VARCHAR(50)（状态名称）
- `status_type` ENUM（进行中/成功/失败/待处理）
- `sort_order` INTEGER
- `description` TEXT
- `created_at` TIMESTAMP

**状态列表：**
- 材料录入审核阶段：待审核、审核中、待补件、审核通过、已打回
- 业务审批阶段：待审批、审批中
- 审批完成阶段：审批通过、审批拒绝

#### 5. applications（申请表）
信贷申请主表。

**字段：**
- `id` UUID PK
- `application_number` VARCHAR(50) UNIQUE（申请编号：CR + YYMMDD + 序号）
- `applicant_name` VARCHAR(100)（申请人姓名）
- `id_number` VARCHAR(50)（身份证号）
- `bank_account` VARCHAR(50)（银行账号）
- `application_amount` DECIMAL(15,2)（申请金额）
- `application_type` ENUM（个人信贷/企业信贷）
- `current_stage_id` UUID FK → stages（当前阶段）
- `current_status_id` UUID FK → statuses（当前状态）
- `created_by` UUID FK → users（创建人）
- `created_at` TIMESTAMP
- `updated_at` TIMESTAMP（自动更新）

### 材料管理（4 张表）

#### 6. material_types（材料类型表）
定义 8 种材料类型（个人信贷 5 种 + 企业信贷 3 种）。

**字段：**
- `id` UUID PK
- `type_name` VARCHAR(50)（材料类型名称）
- `applicable_type` ENUM（个人信贷/企业信贷/通用）
- `is_required` BOOLEAN（是否必需）
- `sort_order` INTEGER
- `description` TEXT
- `created_at` TIMESTAMP

**材料类型列表：**
- 个人信贷：身份证、银行流水、收入证明、房产证明、征信报告
- 企业信贷：营业执照、财务报表、法人身份证

#### 7. materials（材料记录表）
每个申请的每种材料一条记录。

**字段：**
- `id` UUID PK
- `application_id` UUID FK → applications（关联申请）
- `material_type_id` UUID FK → material_types（材料类型）
- `upload_status` ENUM（未上传/已上传/待补充）
- `validation_status` ENUM（未校验/待审核/审核中/通过/不通过/待补件）
- `uploaded_by` UUID FK → users（上传人）
- `validated_by` UUID FK → users（审核人）
- `uploaded_at` TIMESTAMP
- `validated_at` TIMESTAMP
- `created_at` TIMESTAMP
- `updated_at` TIMESTAMP（自动更新）

#### 8. material_files（材料文件表）
支持单个材料多文件/多页（如银行流水 3 页）。

**字段：**
- `id` UUID PK
- `material_id` UUID FK → materials（关联材料）
- `file_name` VARCHAR(255)（文件名）
- `file_path` VARCHAR(500)（文件路径）
- `file_size` INTEGER（文件大小）
- `file_type` VARCHAR(50)（文件类型）
- `page_number` INTEGER（页码）
- `uploaded_at` TIMESTAMP

### OCR 与校验（2 张表）

#### 9. ocr_results（OCR 解析结果表）
每个文件的 OCR 解析结果。

**字段：**
- `id` UUID PK
- `file_id` UUID FK → material_files（关联文件）
- `parsed_data` JSONB（结构化解析数据）
- `confidence_score` DECIMAL(5,2)（置信度分数 0-100）
- `ocr_engine` VARCHAR(50)（OCR 引擎名称）
- `parsed_at` TIMESTAMP

**parsed_data 结构示例（银行流水）：**
```json
{
  "account_holder": "客户甲",
  "account_number": "00000000****0000000",
  "bank_name": "示例银行A",
  "period": "2025-07至2025-12",
  "transactions": [
    {
      "date": "2025-07-05",
      "description": "工资收入",
      "amount": 12000.00,
      "balance": 45678.90
    }
  ]
}
```

#### 10. validation_results（校验结果表）
每条规则一条记录。

**字段：**
- `id` UUID PK
- `material_id` UUID FK → materials（关联材料）
- `rule_name` VARCHAR(100)（规则名称）
- `rule_category` VARCHAR(50)（规则分类：格式校验/内容校验/逻辑校验）
- `rule_result` ENUM（通过/不通过/警告）
- `error_message` TEXT（错误消息）
- `error_details` JSONB（错误详情，包含坐标等）
- `validated_at` TIMESTAMP

**error_details 结构示例：**
```json
{
  "affected_regions": [
    {
      "page": 2,
      "coordinates": {"x": 120, "y": 450, "width": 200, "height": 80},
      "severity": "高"
    }
  ],
  "confidence_impact": -6.8
}
```

### 辅助功能（3 张表）

#### 11. operation_logs（操作日志表）
全流程操作追溯。

**字段：**
- `id` UUID PK
- `application_id` UUID FK → applications（关联申请）
- `operator_id` UUID FK → users（操作人）
- `operation_type` VARCHAR(50)（操作类型：创建申请/上传材料/审核材料/打回/补件/通过/拒绝）
- `operation_content` TEXT（操作内容描述）
- `metadata` JSONB（操作元数据）
- `created_at` TIMESTAMP

#### 12. rejection_reasons（打回原因表）
预定义打回原因 + 实际打回记录。

**字段：**
- `id` UUID PK
- `material_id` UUID FK → materials（关联材料，实际打回记录）
- `material_type_id` UUID FK → material_types（关联材料类型，预定义原因模板）
- `reason_category` VARCHAR(50)（原因分类：图片质量/内容缺失/信息不符）
- `reason_text` TEXT（原因文本）
- `is_predefined` BOOLEAN（是否预定义）
- `created_by` UUID FK → users（创建人）
- `created_at` TIMESTAMP

**预定义原因示例：**
- 图片质量：图片存在反光、图片模糊
- 内容缺失：缺少银行公章、缺少账号信息
- 信息不符：账号与申请信息不一致、户名与申请人姓名不符

#### 13. notifications（通知表）
系统通知。

**字段：**
- `id` UUID PK
- `recipient_id` UUID FK → users（接收人）
- `application_id` UUID FK → applications（关联申请）
- `notification_type` VARCHAR(50)（通知类型：材料打回/审核通过/补件完成）
- `title` VARCHAR(200)（标题）
- `content` TEXT（内容）
- `is_read` BOOLEAN（是否已读）
- `created_at` TIMESTAMP

## 索引设计

### 单列索引
- `idx_users_role_id` (users.role_id)
- `idx_statuses_stage_id` (statuses.stage_id)
- `idx_applications_number` (applications.application_number)
- `idx_applications_stage` (applications.current_stage_id)
- `idx_applications_status` (applications.current_status_id)
- `idx_applications_created_by` (applications.created_by)
- `idx_materials_application` (materials.application_id)
- `idx_materials_type` (materials.material_type_id)
- `idx_materials_upload_status` (materials.upload_status)
- `idx_materials_validation_status` (materials.validation_status)
- `idx_material_files_material` (material_files.material_id)
- `idx_ocr_results_file` (ocr_results.file_id)
- `idx_validation_results_material` (validation_results.material_id)
- `idx_validation_results_result` (validation_results.rule_result)
- `idx_operation_logs_application` (operation_logs.application_id)
- `idx_operation_logs_operator` (operation_logs.operator_id)
- `idx_operation_logs_type` (operation_logs.operation_type)
- `idx_operation_logs_created` (operation_logs.created_at)
- `idx_rejection_reasons_material` (rejection_reasons.material_id)
- `idx_rejection_reasons_type` (rejection_reasons.material_type_id)
- `idx_notifications_recipient` (notifications.recipient_id)
- `idx_notifications_application` (notifications.application_id)
- `idx_notifications_read` (notifications.is_read)

### 复合索引
- `idx_materials_app_type` (materials.application_id, materials.material_type_id)
- `idx_materials_status_combo` (materials.validation_status, materials.upload_status)

## 触发器

### update_updated_at_column()
自动更新 `updated_at` 字段。

**应用表：**
- applications
- materials

## 种子数据

### 基础数据
- 4 个角色（客户经理、录审专员、审批专家、业务专家）
- 4 个用户（MJU、RFV、YHN、员工甲）
- 3 个阶段（材料录入审核、业务审批、审批完成）
- 9 个状态
- 8 种材料类型

### 演示数据
- 10 条申请记录（CR0000000002 - CR0000000011）
- **主演示数据（客户甲 - CR0000000002）：**
  - 申请人：客户甲
  - 证件号码：000000********0000
  - 银行账号：00000000****0000000（示例银行A）
  - 申请金额：50,000 元
  - 7 项已通过材料
  - 1 项待审核银行流水（3 页文件）
  - 银行流水的 OCR 解析结果（3 页）
  - 银行流水的校验结果（3 条通过 + 1 条不通过）

### 操作日志
- 客户甲申请的 6 条操作记录（创建申请、上传材料、审核材料）

### 打回原因
- 银行流水的 6 条预定义打回原因

### 通知
- 2 条演示通知（材料打回、审核通过）

## TypeScript 类型定义

### 核心类型
- `Database` - Supabase 数据库类型定义
- `Role`, `User`, `Stage`, `Status` - 基础实体类型
- `Application`, `Material`, `MaterialFile` - 业务实体类型
- `OcrResult`, `ValidationResult` - OCR 与校验类型
- `OperationLog`, `RejectionReason`, `Notification` - 辅助功能类型

### 关联查询类型
- `ApplicationWithRelations` - 申请 + 阶段 + 状态 + 用户
- `MaterialWithRelations` - 材料 + 申请 + 材料类型 + 用户
- `UserWithRole` - 用户 + 角色

## 数据关系图

```
roles ←─┐
        │
        ├─→ users ←─┐
                    │
stages ←─┐          │
         │          │
         ├─→ statuses    │
         │          │
         └─→ applications ←─┘
                    │
material_types ←─┐  │
                 │  │
                 └─→ materials ←─┐
                         │       │
                         └─→ material_files ←─┐
                                 │            │
                                 └─→ ocr_results
                         │
                         └─→ validation_results

applications ─→ operation_logs ←─ users
materials ─→ rejection_reasons
applications ─→ notifications ─→ users
```

## 文件清单

- `supabase/schema.sql` - 完整 Schema 定义（13 张表 + 索引 + 触发器）
- `supabase/seed.sql` - 种子数据（演示数据）
- `types/database.ts` - TypeScript 类型定义
- `tests/integration/database.test.ts` - 数据库集成测试（需要 Supabase 连接）
- `tests/integration/database-schema.test.ts` - Schema 验证测试（无需数据库）
- `scripts/verify-database.js` - 快速验证脚本

## 使用说明

### 初始化数据库

```bash
# 1. 启动本地 Supabase
supabase start

# 2. 执行 Schema
psql -h localhost -p 54322 -U postgres -d postgres -f supabase/schema.sql

# 3. 执行种子数据
psql -h localhost -p 54322 -U postgres -d postgres -f supabase/seed.sql
```

### 验证数据库

```bash
# 方式 1：运行验证脚本（推荐）
node scripts/verify-database.js

# 方式 2：运行 Schema 测试
npm test tests/integration/database-schema.test.ts

# 方式 3：运行集成测试（需要 Supabase 连接）
npm test tests/integration/database.test.ts
```

## 设计原则

1. **演示优先**：数据设计围绕演示流程，不追求生产级复杂度
2. **类型安全**：完整的 TypeScript 类型定义，编译时检查
3. **可追溯性**：所有操作记录在 operation_logs
4. **扩展性**：支持个人信贷和企业信贷两种类型
5. **JSON 灵活性**：使用 JSONB 存储结构化数据（OCR 结果、校验详情）
6. **索引优化**：为常见查询场景建立索引
7. **级联删除**：删除申请时自动清理相关数据
8. **自动时间戳**：创建时间和更新时间自动维护

## 注意事项

- 所有 UUID 使用固定值（便于演示数据引用）
- 时间戳使用 `+08` 时区（北京时间）
- 金额使用 DECIMAL(15,2) 确保精度
- 文件路径为演示路径，实际使用需要替换为 Supabase Storage URL
- 预定义打回原因可扩展为模板系统
