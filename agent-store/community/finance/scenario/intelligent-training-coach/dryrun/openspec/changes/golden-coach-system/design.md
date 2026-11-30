# 智能陪练系统设计文档

## 1. 系统架构

### 1.1 整体架构
```
┌─────────────────┐
│   前端应用层     │
│  (HTML/CSS/JS)  │
└────────┬────────┘
         │ HTTP/SSE
┌────────▼────────┐
│   后端服务层     │
│  (FastAPI)      │
└────────┬────────┘
         │
    ┌────┴────┐
    │         │
┌───▼───┐ ┌──▼────┐
│SQLite │ │AI服务 │
│ 数据库 │ │  API  │
└───────┘ └───────┘
```

### 1.2 技术栈
- **前端**：HTML5 + CSS3 + JavaScript (原生)
- **后端**：Python 3.8+ + FastAPI
- **数据库**：SQLite
- **AI服务**：外部AI API
- **部署**：Nginx + Uvicorn

## 2. 数据库设计

### 2.1 数据表设计

#### 用户表 (users)
```sql
CREATE TABLE users (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    username VARCHAR(50) NOT NULL UNIQUE,
    password VARCHAR(255) NOT NULL,
    role VARCHAR(20) DEFAULT 'user',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
```

#### 客户信息表 (customers)
```sql
CREATE TABLE customers (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name VARCHAR(50) NOT NULL,
    age VARCHAR(20),
    occupation VARCHAR(50),
    profile TEXT,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
```

#### 对话记录表 (conversations)
```sql
CREATE TABLE conversations (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    conversation_id VARCHAR(100) NOT NULL UNIQUE,
    customer_name VARCHAR(50) NOT NULL,
    stage VARCHAR(50) NOT NULL,
    is_finished BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
```

#### 消息记录表 (messages)
```sql
CREATE TABLE messages (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    conversation_id VARCHAR(100) NOT NULL,
    type VARCHAR(20) NOT NULL, -- 'saler' or 'customer'
    content TEXT NOT NULL,
    timestamp BIGINT NOT NULL,
    FOREIGN KEY (conversation_id) REFERENCES conversations(conversation_id)
);
```

#### 知识点库表 (knowledge_base)
```sql
CREATE TABLE knowledge_base (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    knowledge_id VARCHAR(100) NOT NULL UNIQUE,
    product_name VARCHAR(100) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    file_path VARCHAR(500) NOT NULL,
    upload_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
```

#### 知识点内容表 (knowledge_points)
```sql
CREATE TABLE knowledge_points (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    knowledge_id VARCHAR(100) NOT NULL,
    key_point TEXT NOT NULL,
    example TEXT,
    stage VARCHAR(50),
    stage_goal TEXT,
    FOREIGN KEY (knowledge_id) REFERENCES knowledge_base(knowledge_id)
);
```

### 2.2 索引设计
```sql
-- 对话记录索引
CREATE INDEX idx_conversation_id ON conversations(conversation_id);
CREATE INDEX idx_customer_name ON conversations(customer_name);
CREATE INDEX idx_stage ON conversations(stage);

-- 消息记录索引
CREATE INDEX idx_msg_conversation_id ON messages(conversation_id);
CREATE INDEX idx_timestamp ON messages(timestamp);

-- 知识点索引
CREATE INDEX idx_knowledge_id ON knowledge_points(knowledge_id);
CREATE INDEX idx_product_name ON knowledge_base(product_name);
```

## 3. 接口设计

### 3.1 AI对话接口

#### 请求
```http
POST /api/exam_chat?conversation_id={conversationId}
Content-Type: application/json

{
  "message": "用户消息",
  "customer": "客户姓名",
  "stage": "当前阶段",
  "stage_feedback": [],
  "diag_history": [],
  "Keypoint": "知识点JSON字符串",
  "knowledge_id": "知识库ID"
}
```

#### 响应
```json
{
  "success": true,
  "customer_reply": "客户回复",
  "next_rule": "引导话题",
  "stage": "当前阶段",
  "stage_feedback": "阶段反馈",
  "knowledge_id": "更新后的知识库ID",
  "is_finished": false
}
```

### 3.2 保存聊天记录接口

#### 请求
```http
POST /api/save_chat_history
Content-Type: application/json

{
  "customer_name": "客户姓名",
  "stage": "当前阶段",
  "conversation_id": "对话ID",
  "chat_data": [],
  "is_finished": false
}
```

#### 响应
```json
{
  "success": true,
  "message": "聊天记录保存成功"
}
```

### 3.3 获取聊天记录接口

#### 请求
```http
GET /api/get_chat_history?customer_name={name}&stage={stage}&conversation_id={id}
```

#### 响应
```json
{
  "success": true,
  "chat_data": [],
  "is_finished": false
}
```

### 3.4 话术推荐流式接口

#### 请求
```http
POST /api/recommend_chat?conversation_id={conversationId}
Content-Type: application/json

{
  "message": "请推荐话术",
  "customer": "客户姓名",
  "stage": "当前阶段",
  "stage_feedback": [],
  "diag_history": [],
  "Keypoint": "知识点JSON字符串",
  "knowledge_id": "知识库ID"
}
```

#### 响应（SSE格式）
```
data: {"text": "推荐文本片段"}
data: {"text": "推荐文本片段"}
data: {"done": true}
```

## 4. 前端设计

### 4.1 页面结构
```
┌─────────────────────────────┐
│         顶部标题栏           │
├─────────────────────────────┤
│                             │
│       对话内容区域           │
│                             │
├─────────────────────────────┤
│         输入区域             │
└─────────────────────────────┘
```

### 4.2 组件结构
```
- 页面容器
  - 顶部区域
    - 标题
    - 状态信息
  - 对话区域
    - 消息容器
      - 客户消息
        - 头像
        - 消息框
        - 引导话题
        - 话术推荐
      - 业务员消息
        - 消息框
        - 头像
  - 输入区域
    - 输入框
    - 发送按钮
```

### 4.3 状态管理
- **localStorage**：存储会话状态
  - currentConversationId：当前对话ID
  - examCustomerInfo：客户信息
  - currentRoundStage：当前阶段
  - selectedProductName：产品名称

- **全局变量**：存储运行时状态
  - conversationHistory：对话历史
  - currentKnowledgeId：知识库ID
  - currentStageFeedback：阶段反馈

### 4.4 话术推荐组件
- 实现推荐按钮
- 实现推荐内容显示
- 实现正在输入动画
- 实现采纳功能
- 实现流式显示
- 实现编辑功能（新增）
- 实现编辑状态切换（新增）
- 实现编辑后内容提交（新增）

#### 4.4.1 话术推荐编辑功能设计（新增）

**功能概述：**
用户可以在话术推荐生成后，点击编辑按钮进入编辑状态，修改推荐内容，然后选择采纳或取消。

**交互流程：**
```
话术推荐生成
  ↓
显示编辑按钮 + 采纳按钮
  ↓
用户点击编辑按钮
  ↓
进入编辑状态：
  - 推荐内容变为可编辑的 textarea
  - 编辑按钮变为取消按钮
  - 字体颜色变黑（提示编辑状态）
  ↓
用户编辑内容
  ↓
用户选择：
  ├─ 点击采纳按钮
  │   ↓
  │   退出编辑状态（显示编辑后的内容）
  │   ↓
  │   发送消息
  │
  └─ 点击取消按钮
      ↓
      退出编辑状态（恢复原始内容）
```

**状态管理：**
- `isEditing`：布尔值，标识是否处于编辑状态
- `originalText`：字符串，保存原始推荐内容
- `exitEditMode(textToShow)`：通用函数，退出编辑状态并显示指定内容

**样式设计：**
- 编辑状态：textarea 使用 `.edit-textarea` 类，字体颜色为黑色（#333）
- 只读状态：div 使用 `.recommend-text` 类，字体颜色为灰色（#999）
- 编辑/取消按钮：使用 `fa-fw` 类确保图标宽度一致，避免切换时按钮宽度变化

**关键代码：**
```javascript
// 提取通用函数，退出编辑状态
function exitEditMode(textToShow) {
    const textarea = content.querySelector('.edit-textarea');
    if (textarea) {
        // 创建新的文本div，显示指定内容
        const newTextDiv = document.createElement('div');
        newTextDiv.className = 'recommend-text';
        newTextDiv.textContent = textToShow;
        
        // 替换textarea为文本div
        textarea.replaceWith(newTextDiv);
        
        // 更改按钮文字为"编辑"
        editBtn.innerHTML = '<i class="fas fa-edit fa-fw"></i> 编辑';
        isEditing = false;
        
        // 恢复采纳按钮的功能
        adoptBtn.onclick = function() {
            const textDiv = content.querySelector('.recommend-text');
            if (textDiv) {
                adoptRecommendation(textDiv.textContent);
            }
        };
    }
}

// 采纳按钮点击事件（编辑状态）
adoptBtn.onclick = function() {
    const editedText = textarea.value.trim();
    if (editedText) {
        // 退出编辑状态，显示编辑后的内容
        exitEditMode(editedText);
        // 发送消息
        adoptRecommendation(editedText);
    }
};

// 取消按钮点击事件
exitEditMode(originalText);
```

#### 4.4.2 引导话题展示逻辑优化（新增）

**优化内容：**
1. 引导话题和话术推荐在用户输入完成后展示，避免过早展示干扰对话
2. 每个阶段对话结束后取下一阶段引入话题，最后一个考点结束后不展示
3. 基于对话轮数和用户选择场景确定当前阶段及考点索引
4. 修复第二阶段引导话题错误显示事实发现阶段内容的问题

**关键逻辑：**
```javascript
// 阶段确定逻辑
let currentStageIndex = stageOrder.indexOf(currentStage);
let currentKeypointIndex = totalRounds;
for (let i = currentStageIndex; i < stageOrder.length; i++) {
    const stageKeypointsCount = filterKeypointsByStage(keypoints, stageOrder[i]).length;
    if (currentKeypointIndex >= stageKeypointsCount) {
        currentKeypointIndex -= stageKeypointsCount;
        currentStageIndex++;
    } else {
        break;
    }
}
```

#### 4.4.3 滚动逻辑优化（新增）

**优化内容：**
话术推荐生成过程中，如果页面在底部则自动滚动，生成完成后也需滚动。

**关键逻辑：**
```javascript
// 在每次接收data.text和生成采纳按钮时，检查是否接近底部
const isNearBottom = contentArea.scrollHeight - contentArea.scrollTop - contentArea.clientHeight < 100;
if (isNearBottom) {
    contentArea.scrollTop = contentArea.scrollHeight;
}
```

### 4.5 输入区域开发

## 5. 业务流程

### 5.1 训练流程
```
开始
  ↓
选择考试科目
  ↓
加载知识点库
  ↓
配置客户信息
  ↓
开始对话
  ↓
AI生成回复
  ↓
显示引导话题
  ↓
用户可查看话术推荐
  ↓
判断阶段完成？
  ├─ 是 → 显示阶段通过 → 继续下一阶段
  └─ 否 → 继续对话
  ↓
全部完成？
  ├─ 是 → 显示总结
  └─ 否 → 继续训练
  ↓
结束
```

### 5.2 话术推荐流程
```
用户点击推荐按钮
  ↓
显示正在输入动画
  ↓
调用AI接口
  ↓
流式返回内容
  ↓
实时显示推荐
  ↓
显示采纳按钮
  ↓
用户点击采纳
  ↓
复制到输入框
```

## 6. 安全设计

### 6.1 数据安全
- 用户密码加密存储（bcrypt）
- 敏感数据加密传输（HTTPS）
- SQL注入防护（参数化查询）
- XSS攻击防护（输入过滤）

### 6.2 接口安全
- API鉴权（JWT Token）
- 请求频率限制
- 参数验证
- 错误处理

### 6.3 文件安全
- 文件类型验证
- 文件大小限制
- 文件名过滤
- 存储路径保护

## 7. 性能优化

### 7.1 前端优化
- 静态资源压缩
- 图片懒加载
- 代码分割
- 缓存策略

### 7.2 后端优化
- 数据库索引优化
- 查询优化
- 缓存机制（Redis）
- 异步处理

### 7.3 网络优化
- CDN加速
- Gzip压缩
- HTTP/2
- 连接池

## 8. 测试策略

### 8.1 单元测试
- 后端API测试
- 数据库操作测试
- 业务逻辑测试

### 8.2 集成测试
- 前后端集成测试
- AI接口集成测试
- 数据库集成测试

### 8.3 性能测试
- 并发测试
- 压力测试
- 响应时间测试

### 8.4 用户测试
- 功能测试
- 易用性测试
- 兼容性测试

## 9. 部署方案

### 9.1 开发环境
- Python 3.8+
- Node.js 14+
- SQLite
- 本地AI服务

### 9.2 生产环境
- Nginx（反向代理）
- Uvicorn（应用服务器）
- SQLite（数据库）
- 云AI服务

### 9.3 部署步骤
1. 安装依赖
2. 配置环境变量
3. 初始化数据库
4. 启动后端服务
5. 配置Nginx
6. 部署前端文件
7. 测试验证

## 10. 监控与日志

### 10.1 日志记录
- 访问日志
- 错误日志
- 业务日志
- 性能日志

### 10.2 监控指标
- 系统性能
- API响应时间
- 错误率
- 用户活跃度

### 10.3 告警机制
- 系统异常告警
- 性能告警
- 错误率告警
- 业务告警
