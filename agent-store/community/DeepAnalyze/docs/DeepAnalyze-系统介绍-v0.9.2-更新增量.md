# DeepAnalyze v0.9.2 技术白皮书 — 更新增量

> 本文档基于 v0.8.7 技术白皮书，补充 v0.8.7 → v0.9.2 期间的所有架构演进、新功能和能力提升。
> 完整系统介绍请参考 `DeepAnalyze-系统介绍.html`（v0.8.7 基线）。

---

## 一、新增硬件平台支持：华为昇腾 NPU

### 1.1 统一设备检测框架

v0.9.0 引入了 `python_services/shared/device_utils.py`，为所有 Python 服务提供统一的 NPU/CUDA/CPU 三态设备检测：

```python
from device_utils import pick_device, resolve_torch_device
device = pick_device()  # 返回 "npu", "cuda", 或 "cpu"
```

**检测顺序**：NPU（Ascend，via `torch_npu`）→ CUDA（NVIDIA）→ CPU。`torch_npu` 导入有 try/except 保护，在非 Ascend 环境零影响。

**覆盖的 6 个 Python 服务**：
| 服务 | 检测方式 | 场景 |
|------|---------|------|
| 嵌入服务（BGE-M3） | `EMBEDDING_DEVICE` env 或自动检测 | 向量编码 |
| 语音识别（Whisper） | `WHISPER_DEVICE` env 或自动检测 | 音频转写 |
| 文档解析（Docling） | `DOCLING_DEVICE` env 或自动选空闲 GPU | PDF/DOCX 解析 |
| VLM 服务（PaddleOCR-VL） | `_detect_device()` NPU 优先 | 视觉理解 |
| OCR 服务（GLM-OCR） | `_detect_device()` NPU 优先 | OCR 识别 |
| PDF 解析（MinerU） | `MINERU_DEVICE_MODE` env + CANN 环境自动加载 | PDF 结构化解析 |

### 1.2 gpu-detector NPU 探测

TypeScript 端的 `gpu-detector.ts` 新增 `npu-smi info` 解析能力：
- 提取 NPU 名称（如 "910B3"）和 HBM 显存大小
- `GpuInfo` 接口扩展：`hasAscend`、`hbmMB`、`npuName`
- `classifyGpuTier()` 支持 HBM 分级（≥8GB = high tier）
- Worker 注册时自动上报 NPU 信息给 Hub

### 1.3 Docker Compose 多 GPU 隔离

- **docker-compose.dev.yml**：MinerU 服务移除硬编码 `driver: nvidia`，NPU/CPU 部署无需 override
- **docker-compose.nvidia.yml**：override 文件使用 `device_ids: ['${MINERU_GPU_ID:-7}']`，GPU 7 隔离避免与 vllm/embedding/ASR 冲突
- 三种部署模式一键切换：CPU / CUDA（override 文件）/ NPU（CANN bind-mount）

### 1.4 昇腾部署工具链

| 工具 | 用途 |
|------|------|
| `ascend_env.sh` | CANN 环境变量标准化，start.py 自动加载 |
| `bootstrap.sh` | 一键 NPU 部署入口 |
| `setup-mineru-npu.sh` | MinerU NPU 模型配置（自动检测路径） |
| `verify-mineru-npu.sh` | NPU 验证（含 HBM pre-loaded 判断） |
| `patch-torch-npu-compat.sh` | CANN 8.2.RC1 兼容修复（UnicodeDecodeError + NumPy 2.0） |

---

## 二、编译分发与源码保护

### 2.1 生产构建系统

v0.9.0 引入了完整的编译生产构建管道：

```bash
# 编译后端：336 个 .ts → 压缩混淆 JS
bun run build.ts

# 运行编译版
bun run dist/main.js
```

**构建配置**：
- `Bun.build()` — `minify: true`、`sourcemap: "none"`、`splitting: true`
- 外部化 native addon：`better-sqlite3`、`onnxruntime-node`
- 输出 `dist/` 目录，**零 .ts 文件**

### 2.2 路径集中化

新增 `src/core/paths.ts`，统一导出路径常量：
- `PROJECT_ROOT` — 基于 `process.cwd()`（兼容 tsx 开发模式和 bun 编译模式）
- `FRONTEND_DIST` — 前端编译产物路径
- `COMPOSE_DEV_FILE` — Docker Compose 文件路径

6 个文件从 `import.meta.url` / `__dirname` 迁移到 `paths.ts`，确保编译后路径解析正确。

### 2.3 Docker 生产镜像

`Dockerfile.prod` 三阶段构建：
1. **frontend-builder** — `oven/bun:1` 编译前端
2. **backend-builder** — `oven/bun:1` 编译后端 TypeScript → dist/
3. **runtime** — 仅含 `dist/`（编译 JS）+ `frontend/dist/` + 资源文件，**无 `src/` 目录**

```bash
docker build --network host -f Dockerfile.prod -t deepanalyze:prod .
# 验证：docker run --rm deepanalyze:prod find /app -name "*.ts" -not -path "*/node_modules/*"
# 输出：空（零源码泄露）
```

### 2.4 start.py 自动检测

```python
if (PROJECT_ROOT / "dist" / "main.js").exists():
    backend_cmd = ["bun", "run", "dist/main.js"]  # 编译模式
else:
    backend_cmd = [npx_cmd, "tsx", "src/main.ts"]  # 开发模式
```

---

## 三、知识库增量管理

### 3.1 文件夹级上传

`POST /kbs/:kbId/upload` 新增 `folderPath` 表单字段，支持上传到指定文件夹（原仅从 filename 自动推导）：

```
POST /kbs/:kbId/upload
FormData: file=<binary>, folderPath="reports/q1"
→ 文件存储到 data/original/<kbId>/reports/q1/
```

前端 DocumentTree 每个文件夹节点 hover 显示 Upload 按钮。

### 3.2 文件夹级删除

```
DELETE /kbs/:kbId/folder?path=reports
→ 前缀匹配递归删除 reports/ 和 reports/q1/、reports/q2/ 中的所有文档
→ 每个文档执行完整 7 步清理：embeddings → FTS → anchors → wiki_pages → 磁盘文件 → document 记录
→ per-doc error isolation（一个失败不阻塞其他）
```

提取 `deleteDocumentArtifacts()` 共享函数，单文档删除和文件夹删除复用同一套清理逻辑。

---

## 四、Agent 系统增强

### 4.1 @-mention 技能自动补全

聊天输入框输入 `@` 触发技能自动补全：
- 实时过滤匹配的技能（按 name + description）
- ↑↓ 键导航，Enter/Tab 确认，Esc 取消
- 选中后插入 `@技能名称 ` 到输入框
- 技能列表挂载时一次性加载，客户端过滤零延迟

### 4.2 Thinking 分离（三层）

防止模型思考过程泄露到用户回复正文：

| 层 | 机制 | 效果 |
|----|------|------|
| API 层 | `reasoning_content` / `thinking_delta` 分支 | 思考内容不混入 text chunk |
| Agent 层 | `<think/>` 标签剥离 + 自然语言工具摘要 | 断开模式匹配反馈循环 |
| 前端层 | 可折叠"过程记录"面板（默认折叠） | 用户可选择展开查看 |

### 4.3 反幻觉优化

- `Used tools: [bash(json)→output]` 压缩格式 → 自然语言摘要（断开反馈循环）
- 反幻觉规则 9（禁止文本模仿工具调用）+ 规则 10（操作声明的工具回溯）下沉到 basic 级别
- ContextManager modelId 修复 + token budget 算法改为 `(contextWindow − maxOutput − 50K) × 0.6`

### 4.4 vllm 流式兼容

vllm 的 `qwen3_xml` parser 在每个 SSE chunk 中发送相同的 `tool_call.id`。修复：仅在 `tc.id !== accumulated.id` 时才视为新 tool call，同 ID 的后续 chunk 作为 delta 累加 arguments。

### 4.5 Fallback 工具支持检查

Agent 主模型失败切换到 fallback 时，先检查 `supportsToolUse`。不支持的 provider 自动去掉 tools 定义，避免 HTTP 400。

### 4.6 9 个预制团队模板

所有 agent 统一包含 `think` + `finish`；上下游 agent 有 `write_file` / `read_file`；文档分析 agent 有 `expand`；精确检索 agent 有 `doc_grep`；移除 `push_content`（子 agent 被拦截）；Teams 3、8 新增汇总分析师。

---

## 五、模块部署生命周期

### 5.1 ModelScope 下载源

`FALLBACK_SOURCES` 改为 `["modelscope", "hf_mirror", "huggingface"]`（ModelScope 优先，适合中国网络）。URL 构建修复双斜杠 bug + ModelScope query-param 格式适配。

### 5.2 部署模式

| 模式 | 说明 | API |
|------|------|-----|
| 下载部署 | 从 ModelScope/HF 下载权重 | `POST /modules/:id/install` |
| 手动拷贝 | 用户自行放置模型文件 | `POST /modules/:id/mark-installed` |
| 远端 API | 配置远端 endpoint | `PUT /modules/:id/config {mode: "remote"}` |
| 禁用 | 不使用此模块 | `PUT /modules/:id/config {mode: "disabled"}` |

### 5.3 GPU 切换 + 错误重置

- ModuleCard GPU 切换按钮（点击在 CPU/GPU 间切换，运行中禁用）
- 错误信息旁"清除错误"按钮（`POST /modules/:id/reset-error`）
- `module_states` 表种子数据（migration 031，4 个模块默认行）
- `upsert()` NULL 透传（不传的字段保留现有值，不再被默认值覆盖）

### 5.4 env-driven 设备选择

| 环境变量 | 服务 | 说明 |
|---------|------|------|
| `EMBEDDING_DEVICE` | 嵌入服务 | cpu / cuda / cuda:N |
| `WHISPER_DEVICE` | 语音识别 | cpu / cuda / cuda:N |
| `DOCLING_DEVICE` | 文档解析 | auto / cuda:N（自动选空闲 GPU） |
| `MINERU_DEVICE_MODE` | MinerU | cpu / cuda / npu |

### 5.5 Docker Compose CLI 自适应

`composeCli()` 自动探测 `docker compose` plugin vs `docker-compose` standalone，兼容两种 Docker 安装方式。

---

## 六、Hub Server 增强

### 6.1 Join Token 管理

WorkerApproval 页新增 Join Token 管理 UI：
- "生成 Token"按钮创建 48h 有效 token
- Token 列表（值截断 + 状态徽章 + 过期时间）
- 复制到剪贴板 + 删除未使用 token

### 6.2 配置模板

ConfigTemplateEditor 新增 3 个快速模板：
- GLM 标准配置（主模型 + 本地嵌入 + Docling）
- GLM + 远端 API 模式（全部远端）
- 强制锁定模型配置（fieldLocks 防止 Worker 覆盖）

### 6.3 用户与技能管理

- `DELETE /api/v1/users/:id`（soft-delete，保护 admin/system）
- SkillSubmissions 页"提交新 Skill"按钮 + 内联表单
- 组织树"添加子节点"功能启用（后端 API 已就绪）

### 6.4 HubSync 版本去重

版本匹配时跳过 skill 更新，消除每 30s 重复 sync 导致的 Bun segfault（原 12h 后 crash）。

### 6.5 监控状态区分

migration 040 新增 `last_heartbeat_status` 列，存储三态（healthy/degraded/down）。监控 UI 区分"故障"（down）和"降级"（degraded）。

---

## 七、安全与兼容性

### 7.1 Local 模式 Auth 放行

auth 中间件在 `DA_AUTH_MODE=local` 时跳过非 `/api/` 路径，前端 SPA 静态文件和登录页可直接加载。

### 7.2 内部端点免 apiKey

`PUT /defaults` 的 `isLocalEndpoint` 扩展覆盖 RFC 1918 私有 IP 范围（10.x / 192.168.x / 172.16-31.x），内部 vLLM/Triton 部署无需 apiKey。

### 7.3 版本号单一来源

所有版本号从 `package.json` 动态读取：
- `start.py` banner
- `/api/health` version 字段
- `config.ts` DEEPANALYZE_CONFIG.version
- `mcp-client.ts` clientInfo.version

### 7.4 Scope 解析兼容

- `resolveScope` 接受 `scope.kbId`（单数）→ 自动转换为 `kbIds` 数组
- `POST /sessions` 接受 `kb_scope`（snake_case）+ bare string + 单数 `kbId`

---

## 八、版本演进时间线

| 版本 | 日期 | 核心变更 |
|------|------|---------|
| v0.8.5 | 07-08 | 反幻觉优化 + 工具调用持久化 |
| v0.8.6 | 07-09 | KB 文件夹操作 + 会话批量管理 + 模块部署 + 团队模板 + 技能分享 |
| v0.8.7 | 07-09 | 类型安全清理（37 处 CSS cast + 10 处 as any） |
| v0.8.8 | 07-10 | Issue 修复批（版本一致 + Whisper GPU + heartbeat + 前端 dist） |
| v0.8.9 | 07-10 | 编译生产构建 + Ascend NPU 支持（7 个 PR） |
| v0.9.0 | 07-13 | 模块验证修复 + MinerU 迁移 + 全模块部署增强 |
| v0.9.2 | 07-15 | @-mention 补全 + vllm 兼容 + Hub 增强 + 部署容错 |

---

## 九、截图更新清单

以下截图需要重新截取（相比 v0.8.7 有变化的功能页面）：

| 截图 | 变化点 | 截取方法 |
|------|--------|---------|
| 聊天输入框 | `@` 技能补全下拉框 | 输入 @ 后截图 |
| 知识库面板 | 文件夹 hover Upload/Delete 按钮 | hover 文件夹节点 |
| 模块设置 | GPU 切换按钮 + 手动拷贝模式 | 设置 → 模型配置 → MinerU |
| MinerU Docker | NPU/CUDA/CPU 三模式 | 模块卡片截图 |
| 技能浏览器 | 分享按钮 | 右侧面板 → 技能库 |
| 会话面板 | 批量管理模式 | 右侧面板 → 会话历史 → 批量管理 |
| 编译验证 | dist/ 无 .ts | 终端截图 |
| Hub Join Token | 生成/复制/删除 UI | Hub → Worker 审批 |
| Hub 配置模板 | 快速模板按钮 | Hub → 配置模板 |
| Hub 监控 | down/degraded 区分 | Hub → 监控 |
