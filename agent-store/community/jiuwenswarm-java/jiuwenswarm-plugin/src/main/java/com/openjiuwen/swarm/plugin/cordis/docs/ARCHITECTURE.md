# cordis-java 项目架构总览

> 生成时间:2026-09-03
> 项目根:`D:\jiuwen_projects\cordis-java`
> 源码基线:`@deepseek-ai/cordis` v4.0.1(单包 + 子包 loader/include)+ `bin.js`
> 测试状态:**101 个测试全部通过**,0 失败 0 错误
> 构建:Maven 单模块,Java 17

---

## 1. 模块层次

cordis-java 翻译自一个 TS "Meta-Framework"(插件容器 + 依赖注入 + 事件总线 + 配置加载),
按职责切成三层:核心运行时 → 加载器插件 → 配置引入插件。

```
io.cordis                        ── 入口(bin.js 等价)
  ├─ CordisMain                  ── 启动流程

io.cordis.core                   ── 核心运行时(单包 cordis 主体)
  ├─ Context / Fiber / Plugin    ── DI + 生命周期
  ├─ EventsService / Listener    ── 事件总线
  ├─ ReflectService / Service    ── 服务反射 + 基类
  ├─ Logger / LoggerService      ── 日志
  ├─ Scheduler / FakeScheduler   ── 计时与时间抽象
  ├─ AsyncIterator / Effect      ── 异步生成器与 effect 形状
  └─ DisposableList / Tracker / Hook / Listener / Impl / ...

io.cordis.utils                  ── 移植自 @deepseek-ai/cosmokit
  ├─ Dict / Awaitable / DeepEqual / Time / Jsons
  └─ List(JS 风格 effect-tracked collection)

io.cordis.plugin.loader          ── @deepseek-ai/cordis-plugin-loader 翻译
  ├─ Loader / EntryTree / EntryGroup / Entry / EntryOptions
  ├─ Group(子组服务)
  └─ ModuleLoader(Node ESM 桩)

io.cordis.plugin.include         ── @deepseek-ai/cordis-plugin-include 翻译
  ├─ Include(YAML/JSON 配置树)
  └─ EntryPatches(patch 语义)
```

---

## 2. 包结构文件树

```
D:\jiuwen_projects\cordis-java\
├── pom.xml                            父 POM(Java 17 / JUnit 5 / SnakeYAML / Jackson)
├── STATUS.md                           翻译状态报告
├── PROGRESS.md                         翻译进度勾选清单
├── DIVERGENCES.md                      与 TS 的差异条目
│
├── src\main\java\io\cordis\
│   ├── CordisMain.java                 启动入口(bin.js 的 Java 等价)
│   │
│   ├── core\                           ── 核心运行时(单包 cordis 主体)
│   │   ├── Context.java                ── 容器(parent 链 + filterable thisArg)
│   │   ├── Fiber.java                  ── 插件生命周期(inertia / epoch / effect)
│   │   ├── FiberState.java            ── PENDING/LOADING/ACTIVE/FAILED/UNLOADING/DISPOSED
│   │   ├── CordisError.java            ── 错误码(INACTIVE_EFFECT)
│   │   ├── ValidationError.java        ── 插件 config schema 校验失败
│   │   │
│   │   ├── EventsService.java          ── 事件总线(emit/parallel/serial/bail/waterfall)
│   │   ├── Listener.java               ── TS 风格的 (...args) => any
│   │   ├── Hook.java                   ── 已注册监听记录(ctx + options + callback)
│   │   ├── EventOptions.java           ── prepend / global 选项
│   │   │
│   │   ├── ReflectService.java         ── 服务读写 + accessors + mixins
│   │   ├── Property.java               ── Service / Accessor(sealed)
│   │   ├── Impl.java                   ── 服务实现记录(name/fiber/value/check)
│   │   ├── ConfigSchema.java           ── 标准 schema 协议接口(Result/Issue)
│   │   │
│   │   ├── RegistryService.java        ── 插件注册表(Map<Plugin, Runtime>)
│   │   ├── Plugin.java                 ── 统一插件接口
│   │   ├── PluginInit.java             ── 非 Service class 插件的 init 钩子
│   │   ├── Inject.java                 ── inject 解析 + mergeInto
│   │   ├── Service.java                ── 服务基类(provide / init / check / filter)
│   │   ├── FunctionalService.java     ── 可调用服务
│   │   │
│   │   ├── Logger.java                 ── 日志消息记录 + 格式化
│   │   ├── LoggerLevel.java            ── ERROR/INFO/WARN/DEBUG
│   │   ├── LoggerService.java         ── 可调用 logger(ctx.logger(name))
│   │   │
│   │   ├── Scheduler.java             ── setTimeout / setInterval / delay / now
│   │   ├── FakeScheduler.java         ── 测试用虚拟时钟
│   │   │
│   │   ├── Invocation.java            ── TS shadow/caller 的 ThreadLocal 重设计
│   │   ├── AsyncIterator.java         ── JDK 17 的 async iterator 实现(§4.3.1)
│   │   ├── Effect.java                ── sealed: Sync / Generator / Async / AsyncGenerator
│   │   ├── AsyncDisposable.java      ── PromiseLike 的 disposer
│   │   ├── Disposable.java            ── 不可等待的 disposer
│   │   ├── DisposableList.java        ── TS DisposableList 的 Java 移植
│   │   ├── AggregateException.java   ── TS AggregateError
│   │   ├── Tracker.java               ── Service 的 associate/property/noShadow
│   │   ├── Symbols.java               ── TS Symbol.for → 字符串常量
│   │   └── package-info.java
│   │
│   ├── utils\                          ── 移植自 @deepseek-ai/cosmokit
│   │   ├── Dict.java                   ── Map 工厂
│   │   ├── Awaitable.java             ── Awaitable<T> = T | CompletableFuture<T>
│   │   ├── DeepEqual.java             ── JS deepEqual(含 undefined = absent)
│   │   ├── Time.java                   ── Time.template / Time.format
│   │   ├── Jsons.java                  ── JSON 解析/序列化(Jackson)
│   │   ├── Hyphenate.java             ── camelCase → kebab-case
│   │   ├── List.java                   ── effect-tracked 集合(TS List)
│   │   └── package-info.java
│   │
│   └── plugin\
│       ├── loader\                     ── @deepseek-ai/cordis-plugin-loader
│       │   ├── Loader.java             ── ctx.loader + 4 个 ctx.on hook
│       │   ├── EntryTree.java          ── 抽象配置树
│       │   ├── EntryGroup.java         ── data list + CRUD
│       │   ├── Group.java              ── Service 形式的嵌套组
│       │   ├── Entry.java              ── 单个 entry 实例 + init
│       │   ├── EntryOptions.java       ── 配置序列化载体
│       │   └── ModuleLoader.java       ── Node ESM 加载器桩
│       │
│       └── include\                    ── @deepseek-ai/cordis-plugin-include
│           ├── Include.java            ── YAML/JSON 配置树 + 写回
│           └── EntryPatches.java       ── applyEntryPatches 语义
│
└── src\test\java\io\cordis\
    ├── core\                          ── 核心测试(19 个文件)
    │   ├── ContextBootstrapTest       ── Context/filter/inspect
    │   ├── AssociateSpecTest          ── foo.bar 关联解析
    │   ├── DispatchSemanticsTest      ── once/veto/reentrant(本项目新增)
    │   ├── EventsSpecTest             ── 7 个 events it-blocks
    │   ├── ReflectSpecTest            ── 4 个 reflect it-blocks
    │   ├── PluginSpecTest             ── 8 个 plugin it-blocks
    │   ├── ServiceSpecTest            ── pendingInject(简化版)
    │   ├── IsolateSpecTest            ── isolated/shared label/event
    │   ├── ShadowSpecTest            ── caller/shadow 链路
    │   ├── InvokeSpecTest             ── callable service
    │   ├── DecoratorSpecTest          ── @Inject on method
    │   ├── LoggerSpecTest             ── 5 个 logger it-blocks
    │   ├── DisposeSpecTest            ── 错误路由四象限 + 幂等
    │   ├── FiberSpecTest              ── non-timer fiber 部分
    │   ├── FiberInertiaLockTest        ── inertia-lock 1/2/3(FakeScheduler)
    │   ├── FiberUnloadOrderTest       ── 反序卸载回归
    │   └── ServiceInitCollectTest     ── Service.init disposable 收集
    │
    ├── plugin\
    │   ├── loader\
    │   │   ├── LoaderBasicSpecTest    ── 4 个 loader index.spec 用例
    │   │   ├── LoaderDebugTest        ── 调试探针(本项目新增)
    │   │   └── MockLoader.java        ── Test 辅助(plugin mock + NoopPlugin)
    │   │
    │   └── include\
    │       ├── IncludeSpecTest         ── YAML 引导/刷新/写回
    │       ├── IncludePatchSpecTest    ── 8 个 patch 语义用例
    │       └── IncludeClassLoadTest   ── Class 形态加载回归
    │
    └── utils\
        └── UtilsSmokeTest             ── cosmokit 7 测试
```

---

## 3. 核心运行时数据流

### 3.1 插件生命周期(Fiber 状态机)

```
PENDING ── inject 就绪 ──▶ LOADING ── _reload 完成 ──▶ ACTIVE
                                        │                      │
                                       失败                    dispose
                                        ▼                      ▼
                                      FAILED                 UNLOADING ──▶ DISPOSED
```

```
Fiber.effect(execute, label)        ── 注册一个可清理资源
Fiber.dispose.get().join()          ── 卸载(反序执行 collected disposables)
Fiber.await()                       ── 等待当前 LOADING/UNLOADING 完成
Fiber.update(config)                ── 校验 + waterfall + restart
Fiber.restart()                     ── 重置 epoch 并重新走 LOADING
```

### 3.2 事件分发链

```
ctx.on(name, listener, options)
  └─ EventsService.register / registerInternal
       └─ Hook(ctx, listener, options) 存到 _hooks[name]

ctx.emit(name, ...args)
  └─ EventsService.emit
       └─ dispatch → resolve → callbacks = filtered list
            └─ cb(args) (each)

ctx.parallel/serial/bail/waterfall(name, ...args)
  └─ 所有 listener 并发或依序执行,值可参与 bail/next 链
```

### 3.3 服务读写(reflect)

```
ctx.get("name")
  │
  ├─ builtin service 直读(events/logger/reflect/registry)
  ├─ accessor: handler.get → accessor.get()(mixin 等价)
  └─ service slot: events.waterfall("internal/get", ...)
       └─ 内置 fiber 链解析:fiber.store / parent.fiber

ctx.set("name", value)
  ├─ accessor: accessor.set(...)
  └─ service slot: events.waterfall("internal/set", ...) → rawSet
```

### 3.4 Loader → Include 协作流

```
ctx.plugin(Loader, ...)
  └─ Loader 注册 4 个 internal/update hook + internal/plugin hook
       └─ ctx.fiber.effect(remove=...) 在 root fiber 注册 dispose

ctx.loader.create(entryOpts)
  └─ EntryGroup.create → EntryTree.ensureId → new Entry(ctx) + Entry.update
       └─ Entry.init() → resolve plugin + patchContext + registry.plugin(plugin, config)

ctx.loader.builtins.put("name", PluginClass)
  └─ plugin import 兜底路径(替代 Node ESM)

Include extends EntryTree,implements PluginInit
  └─ registry.plugin(Include.class, cfg, ctx) → new Include(ctx, cfg)
       └─ PluginInit.init() → initTree() → apply(parsedData)
            └─ root.update(patched) → 触发 internal/update 写回 hook
```

---

## 4. 设计决策与有意取舍

| 模块 | 决策 | 替代方案 |
|---|---|---|
| `Context.foo` 字段访问 | 用 `ctx.get("foo")` 或显式 accessor `ctx.foo()` | TS Proxy 不可能,这是最大 API 差异 |
| `symbols.caller`/`shadow` | `Invocation` ThreadLocal,`currentThis()` 提供 dispatch thisArg | 无 Proxy trap,改用 ThreadLocal |
| `Proxy[Symbol.toPrimitive]` 等 | `isSpecialProperty` 列表(symbol/reserved/numeric/`_*`) | 字段访问用 `Reflect.has` 等 |
| Node ESM 动态 import | `ModuleLoader` 桩 + `Loader.builtins` + `EntryTree.doImport` | JVM 无 ESM |
| `config/isolate.ts` Realm | **未移植** | JVM 无 Context 原型交换 |
| `!!js` YAML 表达式 | **未移植** | 改为纯数据配置 |
| `composeError` 长栈拼接 | `addSuppressed` 简化 | JVM 栈语义不同 |

---

## 5. 测试分布

| 类别 | 数量 |
|---|---|
| 核心 18 个 spec(对应 TS 同名 spec) | 88 |
| 调度/反序/Service.init 收集(本项目新增) | 4 |
| 派发语义回归(本项目新增) | 4 |
| inertia-lock 1/2/3(FakeScheduler) | 3 |
| loader index.spec 基础组 | 5 |
| include spec 8 + 4 + 1 | 13 |
| utils cosmokit | 7 |
| **合计** | **101** |

---

## 6. 依赖矩阵

```
core ─────┬─ Jackson databind / dataformat-yaml   (Jsons, FunctionalService)
          ├─ JUnit 5 + AssertJ + Mockito + Awaitility   (测试)
          └─ 无外部运行时依赖

plugin.loader ──── core(Fiber / Context / Plugin / Service 等)

plugin.include ─── core + plugin.loader(EntryTree / Entry / EntryOptions)
                  + Jackson(Jsons)
                  + SnakeYAML(YAML 解析)

utils ──────────── Jackson(Jsons)
```

---

## 7. 关键设计映射表(TS → Java)

| TypeScript 概念 | Java 实现 |
|---|---|
| `Proxy` 拦截 field get/set | `Context.get/set` + accessor + `internal/get/set` waterfall |
| `Symbol.for('cordis.X')` | `Symbols.X` 常量(`String`) |
| `getTraceable` 隐式 caller/shadow | `Invocation.currentThis()` / `currentCaller()` / `currentShadow()` |
| `async function*` + `for await...of` | `AsyncIterator<T>` + 队列 + aborted future + pull hook |
| `async` 函数返回 `Promise<T>` | `CompletableFuture<T>` |
| `Disposable<T> = () => T` | `Disposable<T> extends Supplier<T>` |
| `DisposableList<T>` (sn + weak map) | `LinkedHashMap<Integer,T>` + `WeakHashMap<T,Integer>` |
| `function*` 同步生成器 | `Iterator<T>` 或 sealed `Effect.Generator` |
| `effect(() => disposer)` 注册 | `Fiber.effect(execute, label)` |
| `Promise.allSettled` | `CompletableFuture.allOf` + 收集 throwable |
| `AggregateError(errors)` | `AggregateException(members, message)` |
| `Date.now()` | `System.currentTimeMillis()` 通过 `Clock`/`Scheduler.now()` |
| `setTimeout/clearTimeout` | `Scheduler.setTimeout` / `Cancellable.cancel` |
| `vi.useFakeTimers()` | `Scheduler.FakeScheduler` + `advance(ms)` / `runAllTimers()` |
| TS class plugin `(Context, Config)` 构造 | `Plugin.applyEffect(ctx, cfg)` |
| TS `[Service.init]()` generator | `PluginInit.init()` 或 `Service.initAsync()` |
| `effectInertia` 多 caller 共享清理 | disposer 持有 in-flight future,后到 caller join |

---

## 8. 增量翻译记录

| 轮次 | 修复内容 |
|---|---|
| 第 1 轮 | 8 处行为偏差(events 返回值 / internal/get-set / mixin / has / await 聚合 / 事务回滚 / 共享清理 / isSpecialProperty) |
| 第 2 轮 | 异步 return 错误路由(吞掉记日志)、waterfall next shift 语义、内置回调递归 |
| 第 3 轮 | child context 内建服务继承、Include 类加载(PluginInit)、Entry 导入错误传播、Logger stack |
| 第 4 轮 | `Fiber.update` 返回可等待的 waterfall result,patchContext 等待重启 |
| 第 5 轮 | Fiber.inertia-lock 1/2/3 用 FakeScheduler 全链路接通,async effect 四象限补全 |

---

## 9. 后续可改进

- **fake-timers 时序用例扩展**:更多 inertia-lock 边界场景、abort 的不同位点
- **`loader/config/isolate.ts`** 的 JVM 等价物:可考虑用 `ThreadLocal` + 子 Context 拦截,但工作量较大且非测试断言覆盖的路径
- **更多配置 schema 支持**:目前 plugin 用手写 `ConfigSchema`,可考虑引入标准库

---

## 10. 关键入口文件

| 路径 | 说明 |
|---|---|
| `D:\jiuwen_projects\cordis-java\pom.xml` | Maven 构建 |
| `D:\jiuwen_projects\cordis-java\src\main\java\io\cordis\CordisMain.java` | 启动入口(bin.js 等价) |
| `D:\jiuwen_projects\cordis-java\src\main\java\io\cordis\core\Fiber.java` | 核心生命周期(inertia / epoch / effect) |
| `D:\jiuwen_projects\cordis-java\src\main\java\io\cordis\core\EventsService.java` | 事件总线(5 种分发模式) |
| `D:\jiuwen_projects\cordis-java\src\main\java\io\cordis\core\ReflectService.java` | 服务解析 + mixins + waterfall |
| `D:\jiuwen_projects\cordis-java\src\main\java\io\cordis\plugin\loader\Loader.java` | 加载器插件入口 |
| `D:\jiuwen_projects\cordis-java\src\main\java\io\cordis\plugin\include\Include.java` | 配置引入插件 |
| `D:\jiuwen_projects\cordis-java\STATUS.md` | 翻译状态与对照表 |
| `D:\jiuwen_projects\cordis-java\PROGRESS.md` | 翻译进度勾选 |
| `D:\jiuwen_projects\cordis-java\DIVERGENCES.md` | 与 TS 的差异条目 |
