# 意图候选解析 SPI

## 1. 解析位置与职责

```text
用户请求
  ├─ 默认候选包召回或业务 IntentRecognition → 每条 RecalledIntent → IntentCandidateResolver → 按候选 ID 去重
  └─ 任务数判断（HTTP 或模型）
             ↓ 两路汇合
  SINGLE + 一个候选 → 快路径
  SINGLE + 多个候选 → 模型仲裁 → 原有快路径 / 澄清 / 慢路径
  其他任务数 → 原有慢路径
             ↓
  SKILL 候选 → 本地 LocalSkillDelegate → DeepAgent
```

SPI 位于 `com.moaagent.agent.routing.recognition`，只负责语义意图到执行候选的绑定。
不修改任务数、仲裁、条件执行、确认、执行引擎或传给远端下游服务的 `a2a_delegate.intent`。
它在召回阶段、仲裁之前运行，而不是执行时临时把 AGENT 替换成 SKILL。
显式候选 ID/细化意图的既有路由入口不经过服务召回，仍保留原行为。

输入包括：
- `RecalledIntent`：服务的 `predomain`、`intent_name`、描述，以及现有 HTTP 适配器解析出的 adapter/name。
- `CandidateResolutionContext`：本次 query、session、不可变候选目录，以及 `requireCandidate(id)`。

输出约定：
- 返回非空列表：该条召回由当前实现接管；可返回一个或多个候选。
- 返回空列表：在本次意图召回中主动过滤此条；不会自动执行默认 resolver。慢路径原有目录检索仍独立存在。
- 未接管时显式 `super.resolve(...)`，不是用 null 表示回退。
- null 列表或 null 元素：实现错误，抛异常；路由继续遵循原有召回不可用策略。
- 外层按候选 ID 保序去重；服务无结果时不调用 resolver，服务失败仍报告失败。

默认实现保持已有行为：先精确匹配目录的 adapter + intent；未匹配则构造稳定 ASCII ID、HIGH 风险的动态 AGENT 候选。
推荐自定义实现返回 `context.requireCandidate(id)`，让 kind/risk/执行目标以目录为准；ID 缺失时明确报错。
`[MOA-MATCH]` 增加 resolver 类型和 filteredIntentCount；不新增原始 query、metadata 或报文内容日志。

## 2. 业务 if/else + super 扩展

`DefaultIntentCandidateResolver` 及其 resolve 方法均可继承。业务只需提供一个 Spring Bean：

```java
public class BusinessIntentCandidateResolver extends DefaultIntentCandidateResolver {
    @Override
    public List<CandidateCard> resolve(RecalledIntent intent, CandidateResolutionContext context) {
        if ("业务领域".equals(intent.predomain()) && "组合办理".equals(intent.intentName())) {
            return List.of(context.requireCandidate("cap.skill.business"));
        }
        return super.resolve(intent, context);
    }
}

@Bean
IntentCandidateResolver businessIntentCandidateResolver() {
    return new BusinessIntentCandidateResolver();
}
```

候选默认实现由自动发现的 `IntentCandidateConfiguration` 提供，并以 `@ConditionalOnMissingBean(IntentCandidateResolver.class)` 退让给业务 Bean，
不需要 `@Primary`、同名覆盖或复杂的解析器链。业务 SPI 自动配置须 before=IntentCandidateConfiguration，
不需要手动 Import 框架配置。具体接入见 [业务二开](business-extension.md)。
业务也可单独提供 `CandidatePack` Bean，或设置 `MOA_CANDIDATE_PACK` 指向自己的 YAML；
已有候选格式足够，不要求增加 recognition 字段或改写意图服务协议。
业务 resolver 应无请求级可变成员，以支持并发会话。

## 3. 领域路由与能力目录的边界

公共实现不依赖外部意图服务，默认直接读取候选包。若业务接入外部意图服务，领域映射和 HTTP 协议应放在业务 starter 中：

```yaml
customer:
  intent-workflow:
    default-adapter: versatile-general
    domain-adapters:
      "[工作区管理]": versatile-workspace
      "[分配工时服务]": versatile-assign
      "[现场会议服务]": versatile-onsite
      "[场地服务]": versatile-venue
```

带引号的方括号是 Spring Map 绑定所需的中文键保留写法，不是 predomain 值的一部分。
未匹配或空领域走 `default-adapter`，该配置仅对业务 starter 的外部适配器生效；
自定义 adapter 不要求 `versatile-` 前缀。Java 直接构造 properties 时需显式传入领域表，未配置时为空表。
修改映射后应同步业务候选的 `versatile.adapter` 及远端服务注册名，默认 resolver 才能继续精确匹配目录。

映射属于业务 starter，而不是公共候选包，是因为它决定外部领域对应哪个部署服务。
业务应用的候选包负责能力说明、风险、执行 adapter/intent 等契约；业务 resolver 负责特殊接管，三者不相互替代。
框架默认候选目录为空；配置方式及业务资源、测试夹具的边界见 [候选目录与部署边界](candidate-catalog.md)。


业务联调配置、候选和实现不属于 SPI 发布内容，业务应通过独立配置注册自己的 Bean。
