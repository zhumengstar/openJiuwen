# 工具话术回归入口

以下命令在 edp-agent-java 根目录执行。仓内测试只使用公开合成数据，不依赖模型、远端服务或业务 scenarios。

## 通用能力与实际回调

```powershell
mvn -o -pl engine '-Dtest=BusinessToolScriptsConfigTest,InjectedDescriptionLifecycleTest,EdpaToolRegistryTest' test
```

- `BusinessToolScriptsConfigTest#syntheticKeywordsUseOwnConfiguredTextWithoutCrossIntentAliases`：关键词独立文案、顺序、默认回退和 intent 隔离。
- `InjectedDescriptionLifecycleTest#cachedDescriptionDrivesStartAndResumedEndWithoutLeaking`：真实 Delegate/Event 回调、缓存注入、关键词 start、委托恢复 end、缓存变化后仍沿用原快照、原参数不变、无重复发射及相关日志不含描述原文。
- `EdpaToolRegistryTest#syntheticProviderExecutesWithCardScriptsAndNoLegacyDuplicate`：ServiceLoader Provider → allowed_tools 构建 → ToolCard.properties → Core 实际执行 → 通用话术，存量事件 Rail 不双发。

`synthetic-keywords.yaml` 是合成 fixture，不代表现场配置。旧 `wealth-migration.yaml` 与 `wealthSkillSamplesRetainConfiguredTextAfterMigration` 已废弃；其跨 intent 文案相等的假设不是解析契约。

## 外部配置兼容

业务 scenarios 为外部只读资产。不要复制、修改或提交其内容。由业务/测试在受控目录保存独立审阅的预期 JSON，格式示例如下（示例是合成数据）：

```json
[
  {
    "intent": "sample_flow",
    "description": "PRIVATE KEY_SECOND",
    "tool": "call_versatile",
    "start": "SECOND_START",
    "end": "SECOND_END"
  },
  {
    "intent": "unknown",
    "description": "KEY_SECOND",
    "tool": "call_versatile",
    "start": null,
    "end": null
  }
]
```

```powershell
mvn -o -pl engine '-Dtest=ExternalToolScriptsConfigTest' '-Dedpa.test.wealthScripts=<外部scriptconfig.yaml绝对路径>' '-Dedpa.test.toolScriptCases=<独立审阅的cases.json绝对路径>' test
```

保留旧 edpa.test.wealthScripts 参数名以兼容配置路径入口，但必须同时提供预期文件，不能继续调用废弃的测试方法。未提供配置参数时本类明确跳过；指定配置但未提供预期文件时失败。用例预期不得调用 Resolver 生成，也不得直接抄回运行结果使测试通过。失败报告只给用例索引，不回显业务话术。

此入口验证指定文件的 intent/关键词解析，不组合完整启动配置，不包含动态 ui_notice，不证明现场 Skill 已生成对应参数或客户端已展示。null 预期表示 intent Resolver 未命中，不代表 EdpaEventRail 不会继续走 general_scripts。完整场景需另验实际生效配置、调用输入、完整事件与客户端展示，并记录制品版本和外部资产哈希。

## 测试范围与交接

- issue21 原黑盒 C34 若仍无法稳定构造，保持 blocked；上述确定性测试单独记录替代覆盖，不将 C34 改为 PASS。
- SKILL.yaml#tool_scripts 自动展平未实现，也不是 FEAT-038 的入口。新工具必须有实际 Provider/Tool 和卡片 properties；allowed_tools 只控制注册。
- issue259/260 修复交付后，测试按准确 commit/制品重跑 TS038-C13/C15/C25、TS039-C18/C23。本地单测通过不等于已提交、已部署或这些黑盒用例通过。
- 本需求相关生产缺陷应修复；无关历史问题另立单。本轮不更改业务资产、恢复业务关键词硬编码或扩展通用交互编排。
- 产品需同步 FEAT-039 中“动态 description 匹配不生效”的错误限制，改为“生效描述参与配置匹配；未命中回落默认”。开发只修改 L2 和实现，不代改产品需求文档。
