# v0.1.3 Release Note

发布日期：2026 年 11 月 2 日

---

欢迎体验 OpenJiuwen 智能体解决方案 v0.1.3！本版本聚焦企业级多智能体协作与智能体服务稳定运行：智能体客户端新增 Node.js/TypeScript 版本；企业级多智能体支持直连模式动态注册发现，网关新增标准 A2A 协议客户端接入；智能体运行时提供过载保护、元数据双向传递、二开扩展点与动态 Skill 获取能力；核心框架扩展升级上下文压缩机制，并支持 Studio 存量智能体迁移至 Java 技术栈；通用智能体侧 DeepAnalyze 新增确定性编排与交叉验证能力，新推出 Smartresearch Alpha 深度调研智能体与具备意图识别、动态执行能力的 MOA 智能体；知识工程组件新增知识包工作台、本体图谱回放、运行观测与华为云 CCE 部署能力。

---

## 🚀 新特性

### 🔌 智能体客户端

- **TypeScript 版智能体客户端**：面向 Node.js 服务与浏览器前端提供 TypeScript 版智能体客户端，并共用同一个 npm 包交付，Node 服务无需自写协议代码或额外引入 Java 服务，接入与维护成本更低。

### 🌐 企业级多智能体

- **智能体动态注册与发现**：直连模式下支持智能体的动态注册与发现，实例上线自动感知、下线自动移除，多实例按权重路由、故障自动切换，下游扩缩容、升级或故障时调用侧无需改配置即可自动跟随。
- **标准 A2A 协议接入**：智能体网关的调用方范围扩展到标准 A2A 兼容的智能体服务，无需依赖网关私有约定即可完成流式、非流式与任务发起等调用交互，标准客户端接入企业级多智能体网络更简单。

### 🖥️ 智能体运行时

- **外部请求过载保护**：智能体服务对外部调用提供过载保护，过载时快速拒绝新请求并明确告知临时不可用，已受理任务不受影响，压力解除后自动恢复，避免服务长时间无响应或不可用。
- **任务元数据双向传递**：智能体的调用与返回结果均可携带元数据，多轮交互与任务委派全程传递正确、互不混淆，上游业务逻辑直接读取结构化结果，无需从回复文字中提取。
- **运行时智能体二开扩展**：智能体运行时提供初始化扩展点，二开方不修改原库即可为智能体扩展护栏与工具，与原库、运行时一起打包部署，全程不侵入原始智能体代码。
- **动态 Skill 获取与热加载**：支持智能体从 Skill Hub 自动获取授权的 Skill，Skill 新增、升级或下架无需重新部署即可在下一请求生效，并且进行中的任务不受干扰，Skill 的运营迭代不再阻塞智能体服务的运行。

### 🧩 核心框架扩展

- **上下文压缩**：面向企业长任务场景提供单句压缩与结构化被动压缩两条机制，用户约束与关键决策等信息不再被压丢，压缩质量更稳定，模型调用次数有界、绝不反复空耗，长任务更稳、成本更省。
- **存量智能体兼容与迁移**：存量 Studio DSL 编排的智能体应用可在 Java 版直接加载与执行，内置 21 种节点类型覆盖编排控制、模型推理、Python 脚本等常用需求，运行行为与 Studio 原版保持一致，使存量智能体能够平滑迁移至 Java 技术栈。

### 🤖 通用智能体

- **DeepAnalyze 智能体**：可信分析能力重磅升级，新增确定性编排与交叉验证体系，按图纸严格执行、多视角独立作答、审计员逐项复查，关键结论更可信；底层复用 Loop Forest 下沉到框架层的轨迹森林与子代理执行能力，开源沉淀反哺其他智能体、全程留痕可回溯；新增团队模板库，一句话即可按模板发起深度分析；完成数据权限治理，智能体与上游数据解耦，可独立交付、上游系统可替换。
- **Smartresearch Alpha 深度调研智能体**：面向深度调研场景，自动完成多源检索、内容核查与报告撰写，产出结构完整的调研报告；报告引用与真实检索来源对应、可追溯，避免调研结论无据可查，开箱即用，亦是框架应用级开发的参考案例。
- **MOA 智能体**：面向"意图识别"与"动态执行"的复合业务场景，同时提供意图识别分流与动态规划执行能力，无需分别引入、配置两套系统，统一提供任务规划、下游委派、本地 Skill 执行与用户交互能力。

### 🧱 知识工程组件

- **Knowledge Scaffold 知识工程脚手架**：新增知识包工作台、本体图谱回放、运行观测与华为云 CCE 部署能力，工作台集中呈现版本内容与依赖诊断，使用前即可确认运行环境；本体图谱可按会话实际调用回放访问路径，问答结果可导出留存；各入口运行记录统一观测，知识消费过程透明可查；求解支持声明式评估与插件化接入。

---

## ⚠️ 升级注意事项

本版本的上游依赖 agent-core-java 从 0.1.16 升级至 0.1.17，包含不兼容变更，可能同时影响基于 agent-solution 开发的应用与扩展。具体影响及适配参考建议请参阅下方“相关文档”中的 `releasenotes/ReleaseNote-v0.1.3-incompatibility.zh.md`，或 agent-core-java 社区发布的不兼容变更说明。

---

## 📚 相关文档

- `common/README.md`：目录说明与正式 / 非正式版本的编译打包流程。
- `releasenotes/ReleaseNote-v0.1.3-incompatibility.zh.md`：agent-core-java 0.1.16 → 0.1.17 升级的不兼容变更与适配参考建议。

### 🔌 智能体客户端

- `common/agent-client/README.md`：客户端组件总览与接入说明。

### 🌐 企业级多智能体

- `common/agent-bus/README.md`：智能体总线组件职责与转发关系。
- `common/agent-bus/registry-discovery-center/README.md`：注册发现中心，提供智能体注册、发现、健康探活与实例路由（PostgreSQL + RLS 多租户隔离）。

### 🖥️ 智能体运行时

- `common/agent-runtime-ext-java/README.md`：运行时扩展总览（含动态 Skill 获取与二开扩展点）。

### 🧩 核心框架扩展

- `common/agent-core-ext-java/README.md`：核心框架扩展总览（含上下文压缩、Studio DSL 承载与编排引擎）。

### 🤖 通用智能体

- `common/agents/versatile-agent-java/docs/index.md`：MOA（Versatile Agent）文档导航。
- `common/agents/deepanalyze-java/scenarios/README.md`：DeepAnalyze 场景与模板说明。
- `common/agents/loop-forest/docs/task-config-reference.md`：Loop Forest 任务配置参考（Smartresearch Alpha 的构建基座）。

### 🧱 知识工程组件

- `common/knowledge-scaffold/README.md`：模块总览、应用场景与上手资料。

---

## 🧪 构建与验证

扩展依赖 `agent-runtime-java` 0.1.4 与 `agent-core-java` 0.1.17。

```bash
# 智能体总线（按依赖顺序：注册发现中心 → 事件总线 → 网关）
mvn -f common/agent-bus/registry-discovery-center/pom.xml clean install
mvn -f common/agent-bus/event-bus/pom.xml clean install
mvn -f common/agent-bus/agent-gateway/pom.xml clean install

# 核心框架扩展（含上下文压缩、Studio DSL、编排引擎）与运行时扩展
mvn -f common/agent-core-ext-java/pom.xml clean install
mvn -f common/agent-runtime-ext-java/pom.xml clean install

# 客户端 SDK 与验证工程
mvn -pl :agent-client-sdk-for-jvm -am install
mvn -f common/example/agent-client-demo/pom.xml clean install

# 代表性示例验证
mvn -f common/example/fast-intent-versatile-routing-demo/reactor/pom.xml clean install
mvn -f common/example/edp-agent-multipart-demo/pom.xml clean install
mvn -f common/example/agentcore-ext-multi-agent-runtime/pom.xml clean install

# 通用智能体
mvn -f common/agents/edp-agent-java/pom.xml clean install
mvn -f common/agents/versatile-agent-java/pom.xml clean install
mvn -f common/agents/smartresearch-alpha/pom.xml clean install

# DeepAnalyze 智能体（独立部署，先装运行时扩展与编排引擎）
mvn -f common/agents/deepanalyze-java/pom.xml clean package
```

TypeScript 版智能体客户端与知识工程组件为非 Maven 交付物：前者以 npm 包发布，后者构建与部署方式见 `common/knowledge-scaffold/consumer/docs/02-部署运维指南/构建部署运维指南.md`。

### Maven 坐标

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-client-sdk-for-jvm</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>registry-discovery-center</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-context-compression</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-studio-dsl</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-orchestration</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>smartresearch-alpha</artifactId>
    <version>0.1.3</version>
</dependency>
```

依赖要求：`com.openjiuwen:agent-runtime-java:0.1.4`、`com.openjiuwen:agent-core-java:0.1.17`。

---

## 🙏 致谢

感谢所有为 OpenJiuwen 智能体解决方案 v0.1.3 提交需求、Issue、Pull Request、设计评审、代码开发与测试验证的贡献者！

---
