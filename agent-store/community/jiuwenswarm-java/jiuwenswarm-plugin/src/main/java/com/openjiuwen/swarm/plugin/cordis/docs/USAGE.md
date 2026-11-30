# 用例索引 — 看 UT 学用法

> 目标:以"使用方式"为主线 — 读用例就能在产品代码里找到对应用法。
> 全部 133 个测试通过(`mvn test`,0 失败 0 错误)。
> 入口测试文件位于每个模块对应的 `src/test/java/io/cordis/...` 包下。

---

## 入口

### `CoreUsageTest` (13 个) — `src/test/java/io/cordis/core/CoreUsageTest.java`

| § | 用例 | 关键 API |
|---|---|---|
| 1 | `defineAndResolveAService` | `Context`, `Service` 子类, `Context.get(name)`, `Context.has(name)` |
| 1 | `serviceDependenciesAreInjectedViaInjectField` | `Service` 静态 `inject = {"counter"}` 字段声明依赖 |
| 2 | `inlinePluginViaInject` | `Context.inject(deps, BiFunction)` 直接注册一次性插件 |
| 3 | `emitSerialBailWaterfall` | `emit` / `serial` / `waterfall` / `bail` 四种事件分发 |
| 3 | `parallelCollectsAllErrors` | `parallel(...)` 聚合 `AggregateException` |
| 4 | `effectBasicAndManualDispose` | `Fiber.effect(supplier, label)` 手动 `dispose.get()` |
| 4 | `effectSyncThrowRethrowsAndRunsNothing` | 同步抛错 → 抛出 + 回滚 |
| 4 | `effectAsyncThrowLogsAndDisposesCleanly` | 异步抛错 → 吞掉 + 记日志 + dispose resolve |
| 4 | `effectAsyncGeneratorWithAbort` | `AsyncIterator` 作为 effect body |
| 5 | `serviceCanReadInterceptConfig` | `Context.intercept(name, cfg)` |
| 5 | `isolateScopeCreatesIndependentSlots` | `Context.isolate(name)` 独立作用域 |
| 6 | `loggerBuffersAndFilters` | `ctx.logger().invoke(name)` → `Logger` + `buffer` |
| 7 | `fakeSchedulerDrivesDeterministicTimers` | `Scheduler.FakeScheduler.advance(ms)` 虚拟时钟 |
| 8 | `disposableListClearsInReverse` | `DisposableList.push/clear` 反序执行 |

### `LoaderUsageTest` (7 个) — `src/test/java/io/cordis/plugin/loader/LoaderUsageTest.java`

| § | 用例 | 关键 API |
|---|---|---|
| 1 | `installLoaderAndResolveAsService` | `new Loader(ctx, Config)` + `Context.loader()` |
| 2 | `createAndResolveFlatEntries` | `Loader.read(List<EntryOptions>)` + `Entry`/`fiber` |
| 3 | `disabledRowsAreNotLoaded` | `EntryOptions.disabled = true` 不激活 |
| 4 | `groupPluginKeyAndApi` | `Group.KEY` 与 `Symbols.ENTRY_GROUP_KEY` 一致 |
| 5 | `registerPluginInstanceAndVerifyApply` | `MockLoader.mock(name, body)` + `loader.builtins` |
| 6 | `reloadReinitializesAfterConfigChange` | `Fiber.update(config, noSave)` 写回钩子 |
| 7 | `removingPluginDisposesItsFiber` | `RegistryService.delete(plugin)` 清理 fiber |

### `IncludeUsageTest` (7 个) — `src/test/java/io/cordis/plugin/include/IncludeUsageTest.java`

| § | 用例 | 关键 API |
|---|---|---|
| 1 | `bootstrapAndReadYamlConfig` | `Include(Config)` + `initTree().get()` 读 YAML |
| 2 | `missingFileSeededFromInitial` | `Config.initial` 引导文件不存在时建文件 |
| 3 | `patchesAreMergedAtApplyTime` | `Config.patches` 在加载时合并到条目 |
| 4 | `refreshPicksUpFileEdits` | `Include.refresh().get()` 热重读 |
| 5 | `supportsJsonExtension` | `.json` 文件解析(等价 `.yaml/.yml`) |
| 6 | `unsupportedExtensionRejected` | 构造时拒绝不支持的扩展名 |
| 7 | `includeTracksLatestSerializedState` | `Include.write()` + `flushWrite().get()` 写回 |

### `UtilsUsageTest` (11 个) — `src/test/java/io/cordis/utils/UtilsUsageTest.java`

| § | 用例 | 关键 API |
|---|---|---|
| 1 | `dictOfPreservesOrder` | `Dict.of(k, v)` 插入有序 LinkedHashMap |
| 1 | `dictOfHandlesEmptyAndSingleton` | `Dict.of()` / `Dict.of(k, v)` |
| 2 | `deepEqualTreatsNullAndMissingAsSame` | `DeepEqual.deepEqual(a, b)` JS 风格 |
| 2 | `deepEqualRecursesThroughListsAndMaps` | 嵌套结构递归比较 |
| 3 | `timeTemplateAndParse` | `Time.template` + `Time.parse(duration)` |
| 3 | `timeFormatHumanizesDurations` | `Time.format(Duration)` |
| 4 | `jsonsRoundtripsStringsAndMaps` | `Jsons.parse` / `Jsons.stringify` |
| 4 | `jsonsPrettyFormatsMultiline` | `Jsons.pretty` |
| 5 | `hyphenateConvertsCamelCaseToKebab` | `Hyphenate.hyphenate` |
| 5 | `nullAndObjectPredicates` | `Hyphenate.isNullable` / `isObject` |
| 6 | `dictAndJsonsRoundTripThroughServiceConfig` | 组合用法:Dict + JSON + DeepEqual |

---

## 端到端(ST)

### `SystemTest` (2 个) — `src/test/java/io/cordis/SystemTest.java` `@Tag("st")`

驱动与 `CordisMain.main`(bin.js 等价)相同的完整启动链:

| 用例 | 场景 |
|---|---|
| `bootstrapMountAndDisposeEndToEnd` | cordis.yml(扁平 + 嵌套组 + disabled 行)→ Include 挂载 → 全部 fiber ACTIVE → 插件收到 YAML config → 运行时 config 更新 + 写回 → 整树停机、registry 清空 |
| `yamlHotReloadViaIncludeRefresh` | 磁盘编辑 YAML → `Include.refresh()` → 新条目出现且原 fiber 不受影响 |

运行方式:`mvn -o test -Dtest=SystemTest`(或 `mvn test -Dgroups=st`)

---

## 关联参考(已有的语义级 spec)

> 这些是"行为对照 vendor"的 spec 套件,与"使用示例"互为补充。
> 完整列表见 `STATUS.md` §5 测试分布 + §6 测试覆盖表。

| 模块 | 测试文件 | 数量 |
|---|---|---|
| 核心 spec | `AssociateSpecTest`, `EventsSpecTest`, `ReflectSpecTest`, `PluginSpecTest`, `ServiceSpecTest`, `IsolateSpecTest`, `ShadowSpecTest`, `InvokeSpecTest`, `DecoratorSpecTest`, `LoggerSpecTest`, `ContextBootstrapTest` | 70 |
| Fiber effect / 时序 | `DisposeSpecTest`, `FiberSpecTest`, `FiberInertiaLockTest`, `FiberUnloadOrderTest`, `ServiceInitCollectTest`, `DispatchSemanticsTest`, `AsyncEffectTimersTest` | 18 |
| Loader / Include | `LoaderBasicSpecTest`, `LoaderDebugTest`, `IncludePatchSpecTest`, `IncludeSpecTest`, `IncludeClassLoadTest` | 13 |
| 已有 utils | `UtilsSmokeTest` | 7 |

---

## 如何"按使用方式"阅读

1. **先看 `CoreUsageTest`** — 这是入门:Context 创建、Service 声明与解析、事件/effect 生命周期。
2. **要看加载/启动流程 → `LoaderUsageTest`** — Loader 插件接入与 entry 管理。
3. **要写配置文件驱动的应用 → `IncludeUsageTest`** — YAML/JSON 配置加载与 patch。
4. **要用工具类 → `UtilsUsageTest`** — Dict / DeepEqual / Jsons / Time / Hyphenate。

---

## 测试统计

```
行为/使用测试:133
端到端 ST:2
  CoreUsageTest:       13
  LoaderUsageTest:      7
  IncludeUsageTest:     7
  UtilsUsageTest:      11
合计:135
```

---

## 跑测试

```bash
# 全部
mvn -o test

# 单独跑使用示例套件
mvn -o test -Dtest=CoreUsageTest
mvn -o test -Dtest=LoaderUsageTest
mvn -o test -Dtest=IncludeUsageTest
mvn -o test -Dtest=UtilsUsageTest
```
