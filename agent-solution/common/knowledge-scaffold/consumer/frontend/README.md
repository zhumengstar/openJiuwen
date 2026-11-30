# Knowledge Scaffold Consumer Frontend

Knowledge Scaffold Consumer 的唯一生产前端。应用使用 React 19 + Vite，统一承载认证、聊天运行、知识包、Evolution、配置管理和可观测性。

## 能力范围

- JWT 登录和账号安全
- 多会话聊天、后台流式运行、SSE 游标续传、等待用户输入和取消
- 专业化消息、完整 Trace、复制与反馈
- 运行观测：总览、运行列表、运行详情
- 知识包文件、版本、导入、数据源、静态本体结构图
- Operation / Skill Evolution 生命周期、Diff、漂移与审批
- 全局、Workspace、个人三级配置
- 系统配置导入/模板/连接测试、模型引用保护
- Workspace、用户和 MCP 管理
- 浅色、深色、跟随系统和主题色

## 目录

```text
src/
├── main.jsx                 # 唯一 React 挂载入口
├── app/
│   ├── App.jsx              # Provider 与应用入口
│   ├── AppShell.jsx         # 导航、路由编排与 Workspace 外壳
│   ├── onboarding/
│   └── providers/
├── features/
│   ├── auth/
│   ├── chat/
│   ├── evolution/
│   ├── knowledge/
│   ├── observability/
│   └── settings/
└── shared/
    ├── api/
    ├── lib/
    ├── styles/
    └── ui/
```

生产代码不保留第二套入口，也不使用 `redesign`、`legacy`、`old` 或 `v1` 目录。

## 本地运行

```bash
cd consumer/frontend
npm install
npm run dev
```

开发地址为 `http://localhost:6600`。Vite 将同源的 `/auth`、`/agentic`、`/api` 和 `/health` 代理到 `http://127.0.0.1:5055`。

前端本地开发不要求 `.env`。可选设置见 [`.env.example`](.env.example)。

## 验证

```bash
npm run lint
npm test
npm run build
npm run check:architecture
npm run check:entry
```

`npm test` 会执行全部 `node:test` 用例和架构门禁。架构门禁包括：

- feature 不反向依赖 app
- shared 不依赖 app 或具体 feature
- 跨 feature 只能使用目标 feature 的公开 `index`
- `shared/lib` 不引入 React，`shared/ui` 不调用业务 API
- 扫描 `src` 全部文件和 `public` 资源的历史目录，禁止根级生产文件
- 仅 `main.jsx` 可引入 `react-dom/client` 或创建 React root
- 检查 CSS 相对 `@import` 的可解析性、分层边界和跨 feature 引用
- 检查潜在孤儿 CSS class 及同元素 compound class 组合
- 检查 JS、JSX、CSS 全部由 `main.jsx` 可达，批准孤儿列表必须为空

GitCode workflow [consumer-frontend-ci.yml](../../.gitcode/workflows/consumer-frontend-ci.yml) 会在 `develop`、`frontend-unify`、`codex/frontend-*` 分支 push 和目标为 `develop` 的 PR 上执行安装、lint、测试、架构门禁和 production build。

## 运行边界

### 认证

`features/auth` 负责登录态、capability、Workspace 切换和改密。认证请求集中在 `shared/api/auth.js`。

### 聊天

`features/chat` 负责会话状态、SSE 协议、运行恢复、智能滚动、消息展示和 Trace。服务端 session metadata 是会话级模型、知识包和 Agent 模式的权威来源。

模型与知识包列表加载完成前、加载失败或所选模型不可用时，发送入口会禁用并说明原因。无模型时，管理员可进入模型配置，普通成员可重新检查模型；新会话会跳过已经失效的本地模型偏好，历史会话保留服务端锁定的模型。未配置业务数据源仍可进行知识问答。

运行轨迹默认收起，可按需展开并通过拖拽或键盘调整宽度。本体图谱的代码和样式在首次展开运行轨迹时按需加载，加载期间仅图谱区域显示占位。辅助文字与主要操作按钮使用统一的主题色语义，兼顾浅色、深色和主题切换。

展开右侧运行轨迹后，可切换“本体图谱”和“运行轨迹”。图谱汇总当前会话各轮的真实工具调用，动态高亮实际访问的对象和操作。已访问节点之间的本体关系显示为带方向箭头的橙色实线，箭头沿本体关系指向目标节点，连接当前访问节点的关系进一步加粗；其余关系保持灰色，未访问的推断关系保留虚线。关系变橙表示两端节点均已访问，悬停提示保留这一含义。查询、读取动作标在实际目标节点上，不会扩散到相邻关系；只有工具记录明确给出起点、终点，且能按方向和关系类型匹配到图中关系时，才在该链路上显示动作标签和定向流动效果。新一轮沿用已有图谱与访问记录，追加新的推理动作，并保留缩放、选中节点和暂停的回放快照；刷新或重新打开会话时从历史工具记录恢复。

节点显示“读取实体”“读取操作”“查询数据”“执行计算”等实际工具动作；链路悬停提示保留本体关系定义。已访问对象的名称持续显示，当前步骤的动作标签持续清晰显示到下一步，暂停或停留时也保留；仅历史动作和操作名称弱化，悬停时恢复清晰显示。当前动作只标在实际动作目标或有明确工具记录的关系上。支持暂停联动、从头回放、按步骤定位、缩放、平移、全屏及节点详情，步骤标明所属轮次。自动选包时从会话历史工具的结构化信息识别知识包，显式选包时使用会话锁定的版本；切换工作空间、会话或知识包版本会隔离图谱与回放状态。

### 知识与 Evolution

`features/knowledge` 负责知识包浏览、导入、版本、数据源和本体图；`features/evolution` 通过公开入口向知识工作台提供进化能力。大型页面保持按需加载。

业务数据源按知识包隔离，前端使用 `GET/PUT/DELETE /agentic/ontologies/:id/data-source`、`POST /agentic/ontologies/:id/data-source/test` 和 `GET /agentic/business-data/provider-schemas`，配置入口位于知识包的数据源页签。

知识包默认展示概览，提供所选版本、文件数量、数据源状态和浏览入口；下载、启停及版本管理集中在“管理知识包”。文件与本体图使用所选版本，数据源使用当前工作空间的知识包配置。

知识包工作台的“本体图”只展示所选版本的静态结构，与对话中的动态图谱共用圆环布局：业务对象在外圈，操作在内圈，所有本体关系用灰色虚线连接。节点、连线和标注使用固定布局，名称保持正向。节点悬停可查看完整名称和说明；点击或按 Enter、空格选择节点，会高亮直接关联的节点和蓝色虚线，在线上显示关系名称，保留关系方向并弱化其余部分，同时显示关联节点数和关系数。同向平行关系的标注错开放置。再次选择同一节点、点击空白处或取消按钮可恢复完整图谱并隐藏标注。节点点击不跳转文件，底部不展示关系列表。支持缩放、平移、重置视图和全屏。这里不接收聊天 Trace，不展示运行命中、调用动作或回放状态。

图谱优先显示明确命名的关系，例如合成示例中的“审核依据”。操作 frontmatter 的 `uses.objects`（也支持 `use`）是明确的对象依赖，生成“使用对象”关系，并替换同一对节点间重复的正文或链接关联；其他明确命名的关系仍保留。自动生成的连线按依据标注：“正文涉及”表示正文出现目标节点名称；“文档链接”表示来源文档链接到目标节点。这两者不代表输入、输出、运行调用或其他业务角色，悬停连线或标注可查看解释。图接口的 `origin` 字段区分 `text_match`、`document_link` 和 `ontology_definition`；显式本体定义保留声明的关系语义。缺少明确来源的通用关系显示“关联”，不根据 `type` 或 `confidence` 推断来源或业务含义。

Markdown 渲染隐藏开头的 frontmatter（支持 LF、CRLF 和 BOM），源码与编辑内容保持完整。相对文件链接在当前知识包版本中打开，缺失或不能预览的目标显示提示；外部链接仍在新窗口打开。知识包、配置与进化页签支持左右方向键、Home/End、单一 Tab 焦点及关联内容面板。

运行图只消费规范化的聊天 `turns`，直接读取模型中的 `input` 对象和 `parsedOutput`，数据解码由聊天适配层负责。图谱按当前工具契约读取 `ontology_context` 的 `resource/key`、`business_data_search` 的 `entity`、`execute_script` 的 `operation_key` 及明确的图谱引用，不识别旧工具名、旧字段别名或字符串输入，不递归匹配业务参数或普通结果记录。节点标识精确匹配，存在歧义时不标记访问；节点类型来自图谱定义，动作名称由工具契约统一生成。知识包选择与回放共用一次转换后的工具序列，并行调用优先按统一事件顺序排列，缺失时使用调用开始时间和原始顺序。不同版本的调用分别匹配对应快照，同轮混用版本时，未声明版本的调用不推定归属。

切换运行轨迹与本体图谱页签会保留缩放、节点选择和回放状态。图谱隐藏时暂停回放计时与动画，重新显示后从原进度继续；手动暂停的回放保持暂停。

### 配置与观测

`features/settings` 负责三级配置、系统/模型/Workspace/用户/MCP 管理；`features/observability` 负责运行观测的总览、运行列表、运行详情，以及配置中心「运行观测」配置区。

无运行样本时，成功率和耗时分位数显示“—”，避免将缺失观测误读为 0% 或 0 ms；存在样本的真实零值正常显示。

## Docker

- 前端 Compose：[docker-compose.yml](docker-compose.yml)
- Consumer 全栈 Compose：[../docker-compose.yml](../docker-compose.yml)

生产镜像由 nginx 提供静态资源，并代理 `/auth`、`/agentic`、`/api` 和 `/health`。

迁移阶段和验收证据见 [前端收敛方案](../docs/migration/frontend-convergence-and-enhancement-plan.md)。
