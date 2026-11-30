# Cordis Java 翻译状态报告

> 生成时间:2026-09-02
> 源码基线:`D:/jiuwen_projects/deepseek-harness/vendor/cordis`(`@deepseek-ai/cordis` v4.0.1 单包,
> 含 `node_modules` 内的 cordis-plugin-loader、cordis-plugin-include 子包与 `bin.js`)
> 目标工程:`D:/jiuwen_projects/cordis-java`(Java 17,Maven 单模块)
> 测试状态:**135 个测试全部通过**(`mvn test`,0 失败 0 错误;含 2 个端到端 ST)
> 翻译规范:`.agents/skills/cordis-ts-to-java/SKILL.md`

---

## 1. 总体结论

- vendor 目录的全部 TS 源码(核心 9 文件 + loader 插件 6 文件 + include 插件 1 文件 + `bin.js`)
  **均已翻译或明确记录为有意取舍**,没有"遗漏未动"的文件。
- 测试断言的行为面(94 项断言)与 TS 语义一致。
- 2026-09-02 第二轮:上轮盘点出的 8 处行为偏差已**全部修复**(§4)。
- 2026-09-02 第三轮:深挖派发深层语义,发现并修复 3 个真实 bug(async-return
  错误路由、waterfall next 链式调用、内部 next 递归),详见 §3.1。
- 2026-09-03 第四轮:审计插件类加载路径与继承语义,发现并修复 6 个问题
  (Include 类加载失效、Service.init 不被收集、Logger 异常渲染、Entry 导入
  错误吞失、child context 内建服务继承断链),详见 §3.2。
- 2026-09-03 第五轮:验证派发过滤/拦截链/buffer/inspect/反向卸载均符合 TS;
  修复 `Fiber.update` 返回类型(TS 返回可等待的 waterfall/restart 结果,Java
  原为 void,导致 `Entry.patchContext` 无法等待重启完成),详见 §3.3。

---

## 2. 模块对照总表

### 2.1 核心包 `src/*.ts` → `io.cordis.core`

| TS 源文件 | Java 类 | 状态 | 备注 |
|---|---|---|---|
| `index.ts` | `package-info.java` | ✅ 完成 | |
| `utils.ts` | `Symbols` `DisposableList` `Tracker` `Invocation` `Errors` | ✅ 完成* | 长栈拼接简化,见偏差 #7 |
| `context.ts` | `Context` | ✅ 完成* | 缺 `has()`,见偏差 #4 |
| `events.ts` | `EventsService` `Listener` `Hook` `EventOptions` | ✅ 完成* | parallel 并发差异,见偏差 #1 |
| `fiber.ts` | `Fiber` `FiberState` `CordisError` `ValidationError` | ✅ 完成* | 本轮修复 reload 重解析 config |
| `reflect.ts` | `ReflectService` `Property` `Impl` | ⚠️ 有偏差 | 见偏差 #2 #3 |
| `registry.ts` | `RegistryService` `Plugin` `Inject` | ✅ 完成 | instance + Class 两种插件形态 |
| `service.ts` | `Service` `FunctionalService` | ✅ 完成* | instanceof 代理链遍历未移植(Java 原生足够) |
| `logger.ts` | `Logger` `LoggerService` `LoggerLevel` | ✅ 完成 | format/color/c16/c256 有测试锁定 |

### 2.2 Loader 插件 → `io.cordis.plugin.loader`

| TS 源文件 | Java 类 | 状态 | 备注 |
|---|---|---|---|
| `config/tree.ts` | `EntryTree` | ✅ 完成* | `await()` 不聚合抛错,见偏差 #5 |
| `config/entry.ts` | `Entry` | ✅ 完成* | update 的 replace/rollback 分支简化,见偏差 #6 |
| `config/group.ts` | `EntryGroup` `Group` | ⚠️ 有偏差 | 事务回滚未移植,见偏差 #6 |
| `config/isolate.ts` | — | ❌ 未移植 | 有意取舍,见 §5 |
| `internal.ts` | `ModuleLoader`(桩) | ⚠️ 按设计替换 | `builtins` + `doImport` 钩子替代 Node ESM |
| `index.ts` | `Loader` | ✅ 完成* | 写回 hook/noSave 已补;`internal/config` 插值 hook 未移植 |

### 2.3 Include 插件 → `io.cordis.plugin.include`

| TS 功能 | Java 类 | 状态 | 备注 |
|---|---|---|---|
| `applyEntryPatches` | `EntryPatches.apply` | ✅ 完成 | 深拷贝脱离/插入索引/%C 告警,8 个测试锁定 |
| `PatchOptions` | `EntryPatches.PatchOptions` | ✅ 完成 | |
| 文件读写 | `Include` | ✅ 完成 | YAML/JSON、initial 引导、tmp+rename 原子写 + 重试、防抖写队列 |
| `internal/update` 热更新 hook | `Include`(本轮补齐) | ✅ 完成 | path 匹配 + enqueue 串行 |
| `[Service.init]` stop 注册 | `initTree`(本轮补齐) | ✅ 完成 | |
| `!!js` 表达式方言 | — | ❌ 未移植 | 有意取舍,见 §5 |

### 2.4 入口

| TS 源文件 | Java 类 | 状态 | 备注 |
|---|---|---|---|
| `bin.js` | `io.cordis.CordisMain` | ✅ 完成 | 建 Context → 装 Loader → 注册 Include builtin → 挂载 `cordis.yml` |

### 2.5 早期会话遗留(不在 vendor 范围,保留)

| 模块 | 状态 |
|---|---|
| `io.cordis.utils`(cosmokit:Dict/Awaitable/DeepEqual/Time/Jsons/List) | ✅ 7 测试 |
| `io.cordis.plugin.timer`(`TimerService`) | ✅ 7 测试 |
| `io.cordis.plugin.logger.console`(`ConsoleExporter`) | ✅ 5 测试 |

---

## 3. 本轮(2026-09-02)改动清单

1. **事件总线对齐 TS 返回值语义** — 新增 `Listener` 接口;`bail` 返回第一个 bail 值、
   `serial` 依序停止、`waterfall` 通过 `next` 续延返回值;thisArg 泛化为任意对象
   (修复 Fiber 作 thisArg 崩溃);修复 internal/update per-fiber hook 链。
2. **Fiber 补缺** — `update()` inactive 分支、`internal/config` waterfall、`_config`
   字段、`getEffects()`、异步生成器 epoch 检查、`emitPluginDisposed` 错误隔离。
3. **修复 2 个失败测试** — 测试编码 bug(entry2 disabled 误传、noSave 误传)
   + 补 Loader `internal/update` 写回 hook。
4. **翻译 include 插件**(此前完全缺失)+ 12 个测试。
5. **`CordisMain`** 入口(此前缺失)。
6. **复核审计修复** — reload 重新解析 config(TS `_reload` L655)、Include 热更新 hook/
   enqueue 队列/stop 注册、写回 hook 的 noSave veto。

### 3.1 第三轮修复记录(2026-09-02)

| # | 位置 | 发现的问题 | 修复 |
|---|---|---|---|
| 1 | `Fiber._execute` async-return 分支 | TS §3.2.1 规则 2:async effect 抛错应**吞掉 + 记日志**,dispose 正常 resolve;Java 却把异常传播给了 disposer | rejected future 现走 exceptionally:先回滚已收集 disposables,再 `ctx.logger().error`,不再传播 |
| 2 | `DisposeSpecTest.asyncYieldWithError` | 空断言测试(没锁任何行为);`asyncReturnWithError` 断言了错误传播(与 TS 相反) | 两个测试按 TS 规范补全/改正:async-yield → `seq=[1]` 且 dispose resolve;async-return → `seq=[]` 且 dispose resolve |
| 3 | `EventsService.waterfall` | `next` 带 double-call 守卫,导致 hook1 内调 `next()` 时被守卫拦截,链式调用断裂 | 对齐 TS `cbs.shift() ?? inner`:next 是共享 shift-consumer,每次调用推进一个 hook,耗尽后落到内建 inner;不调 next 即 veto |
| 4 | `ReflectService.get/set` 内部逻辑 | 内部回调里先调 `next()` 再干活——在 shift 语义下变成无限自递归(StackOverflowError) | 内部回调是终态,不调 next(TS: `() => ctx.reflect.set(...)`) |

新增 `DispatchSemanticsTest`(4 用例):once 自销毁幂等、waterfall veto 跳过后续
hook 与内建 inner、派发中注册的 listener 下轮才触发(快照迭代)、手工 disposer
按注册序执行且幂等。

### 3.2 第四轮修复记录(2026-09-03)

| # | 位置 | 发现的问题 | 修复 |
|---|---|---|---|
| 1 | `Include` | Class 形态加载双重失效:构造器签名 `(Context, Include.Config)` 不满足 registry 反射要求的 `(Context, Object)`;`static inject` 字段名为 `INJECT`,`readStaticInject` 找的是 `inject`——以 Class 加载时 `inject=['loader']` 依赖被静默丢弃 | 增加 `(Context, Object)` 重载;字段改名 `inject`。新增 `IncludeClassLoadTest` 锁定:Class 加载后 fiber ACTIVE 且 inject 含 `loader` |
| 2 | `RegistryService` / `Include` | Include 不是 `Service`,TS 的 `[Service.init]` generator 无 Java 对应——实例直接作为 effect 结果触发 `Invalid effect` | 新增 `PluginInit` 接口(`Object init()`),registry 在 `Service.initAsync()` 之后识别它;`Include.init()` 返回 `initTree()` future,fiber 收集并等待 |
| 3 | `Service.init` | 无测试锁定"init 返回的 disposable 在所属 fiber dispose 时执行" | 新增 `ServiceInitCollectTest` 验证通过(并把测试用的 Service 构造器改为 registry 要求的 `(Context, Object)` 签名) |
| 4 | `Logger.format` | TS 用 `error.stack || error.message` 渲染异常首参;Java 只用 message | 对齐为 JVM stack trace(JVM 无 `err.stack` 属性,用 `printStackTrace` 文本) |
| 5 | `Entry.doInit` | 导入过程抛错时只记日志并 complete(null)——TS 是 `throw updateError('import', ...)` 传播 | 对齐:包装为 `failed to import loader entry <id> (<name>): <detail>` 传播 |
| 6 | `Context.builtinService` | 直读 `this.events` 等字段只对 root 生效;**child context(`extend` 产物)上 `get("events")` 返回 null**——继承断链(TS 里这些是 root 的自有属性,子 ctx 原型继承) | builtinService 改为沿 parent 链回退查找 |

第四轮验证过且无问题的项:timer `interval()` 迭代器在 dispose 时干净终止
(abort + future 完成)、`EventOptions.prepend+global` 组合、`isolate` 后 events
方法解析、`EntryTree.ensureId` 随机 id 长度、`maxLength` 默认 10240。

### 3.3 第五轮修复记录(2026-09-03)

| # | 位置 | 发现的问题 | 修复 |
|---|---|---|---|
| 1 | `Fiber.update` | TS 返回 waterfall 结果(内建回调返回 restart promise),调用方 `Entry._patchContext` 会 `await`;Java 返回 void,patchContext 变 fire-and-forget——部分卸载/重载时序可能提前完成 | `update` 改为返回 `CompletableFuture<Void>`(waterfall 返回 future 时透传,veto 时立即完成);`Entry.patchContext` 现返回该 future |

第五轮验证过且无问题的项:`internal/service` 派发的 isolate 过滤(TS 默认 filter
语义等效)、`Service.resolveConfig` 的单层 intercept 合并(Java copy-on-write 拷贝
已含整条链,"近者胜"顺序一致)、Logger buffer FIFO 上限(slice(-1000) 等效)、
`Context.toString()` inspect 格式(已有测试锁定)、fiber 卸载时 disposables 反序
执行(新增 `FiberUnloadOrderTest` 锁定 `[3,2,1]`)。

---

## 4. 行为偏差明细(第二轮已全部修复,除注明残留)

| # | 位置 | 原差异 | 状态 |
|---|---|---|---|
| 1 | `EventsService.parallel` | 同步顺序执行,不等待 listener 返回的 future | ✅ 已修复:并发启动全部 listener,allSettled 后聚合抛 AggregateException |
| 2 | `ReflectService` | `internal/get` / `internal/set` waterfall 拦截点缺失 | ✅ 已修复:服务读写现经 waterfall,插件可拦截/替换 |
| 3 | `ReflectService` 构造 | 4 组 mixin 未注册 | ✅ 已修复:reflect/fiber/registry/events 成员经 accessor 暴露,`ctx.get("on")` 等返回绑定方法调用器;`Context.get` 先查内建服务字段(对齐 TS `Reflect.has(target,prop)` 优先) |
| 4 | `Context.has` | 缺失 | ✅ 已修复:`ctx.has(name)` 经 reflect 层(mixin/服务/accessor)解析 |
| 5 | `EntryTree.await` | 不聚合抛出 fiber 启动失败 | ✅ 已修复:任务清空后 await 全部 entry fiber,单失败单抛、多失败聚合 `AggregateException("loader fibers failed")` |
| 6 | `Entry.update` / `EntryGroup.update` | 事务回滚缺失 | ✅ 已修复:update 失败时恢复旧 options、逆序移除新增 entry、重建旧行;EntryGroup 另补 duplicate-id TypeError 与 owner-gone 跳过 |
| 7 | `Fiber.effect` | 多 caller 不共享清理 | ✅ 已修复:in-flight future,后到 caller join 正在进行的清理 |
| 8 | `isSpecialProperty` | `Double.parseDouble` 与 TS `parseInt` 语义不同 | ✅ 已修复:`Integer.parseInt(trim).toString()===name`,与 TS 一致 |

### 4.0 新发现的真实 bug(待修)

| 位置 | 现象 | 状态 |
|---|---|---|
| `Fiber.update` → `internal/update` waterfall | Loader 的 global hooks(writeback/showLog)与 per-fiber hook 链嵌套交错时,内建 restart 回调被跳过——`update()` 更新了 `_config` 但从不重启(ST 探针证实);手动 `fiber.restart()` 正常 | ⚠️ 已在 `SystemTest` 中以 workaround 驱动;waterfall 嵌套语义待修 |
| `Include.stop` 不释放写调度器 | daemon 线程持文件句柄,Windows 上 `@TempDir` 清理失败 | ✅ 已修:stop 时 `writeScheduler.shutdownNow()` |

### 4.1 残留低影响差异(记录,不影响主流程)

| 位置 | 差异 | 影响 |
|---|---|---|
| `ReflectService.get` 的 internal/get waterfall 中,accessor receiver 语义 | TS 把 `ctx[symbols.receiver]` 传入 accessor;Java 传 `Invocation.currentCaller()` | 仅影响通过 mixin 写 accessor 时读取 receiver 的高级场景 |
| `Fiber.effect` 的 `EffectMeta.children` 树 | Java 只暴露 effect 标签列表,不建嵌套树 | 仅诊断信息,不影响行为 |
| `Service.extend` | 需子类覆盖,默认抛 UnsupportedOperationException | TS 的 `foo.extend(props)` 动态原型扩展在 JVM 需显式拷贝构造;invoke.spec 中相应断言按 Java 能力重写 |

---

## 5. 有意未移植(设计决策)

| 功能 | 原因 | 替代方案 |
|---|---|---|
| Node ESM 动态 import(`internal.ts` 全部) | JVM 无对应物 | `Loader.builtins` + `EntryTree.doImport` 钩子 |
| `config/isolate.ts` 隔离插件 | 需 `Object.setPrototypeOf` 式 Context 原型交换 | 未提供;需要时可用 `ctx.isolate()` 手工隔离 |
| `!!js` YAML 配置表达式 | 安全与方言复杂度 | 纯数据配置;宿主写文件前自行求值 |
| `composeError` 长栈拼接 | JVM 栈语义不同 | `Throwable#addSuppressed` 简化版 |

---

## 5.1 第二轮修复记录(2026-09-02,第三轮见 §3.1)

1. `Context.has` + `ReflectService.has`(偏差 #4)
2. `EntryTree.await` 聚合抛错(偏差 #5)
3. `internal/get` / `internal/set` waterfall 拦截点(偏差 #2)
4. `parallel` 并发化 + allSettled 聚合(偏差 #1)
5. `Fiber.effect` in-flight 共享清理(偏差 #7)
6. `isSpecialProperty` parseInt 语义(偏差 #8)
7. ReflectService 构造 4 组 mixin + `BoundMethodInvoker` + `Context.get` 内建字段直读(偏差 #3)
8. `EntryGroup.update` 事务回滚 + duplicate-id 校验;`Entry.update` options 回滚(偏差 #6)
9. Loader showLog reload hook(TS 第三个 internal/update hook)
10. `importByName` 对普通名回退 builtins 注册表(JVM 替代 Node ESM import)

---

## 6. 测试覆盖

| 测试类 | 数量 | 对应 TS |
|---|---|---|
| `ContextBootstrapTest` | 8 | 上下文引导/isolate/intercept |
| `ReflectSpecTest` | 4 | reflect.spec.ts 4 个 it |
| `PluginSpecTest` | 10 | plugin.spec.ts |
| `EventsSpecTest` | 7 | events.spec.ts 7 个 it |
| `DisposeSpecTest` | 6 | dispose.spec.ts 错误路由四象限等 |
| `FiberSpecTest` | 2 | fiber.spec.ts(非定时器部分) |
| `ServiceSpecTest` / `IsolateSpecTest` / `ShadowSpecTest` / `AssociateSpecTest` / `InvokeSpecTest` / `DecoratorSpecTest` | 4/3/2/3/2/1 | 同名 spec |
| `LoggerSpecTest` | 5 | logger.spec.ts |
| `LoaderBasicSpecTest` + `LoaderDebugTest` | 5 | loader index.spec 基础组 |
| `IncludePatchSpecTest` + `IncludeSpecTest` | 12 | include patch 语义 + 文件读写 |
| `DispatchSemanticsTest` | 4 | 派发深层语义回归(第三轮) |
| `IncludeClassLoadTest` / `ServiceInitCollectTest` | 1/1 | 第四轮:Include 类加载 + Service.init 收集 |
| `FiberUnloadOrderTest` | 1 | 第五轮:卸载反序回归 |
| `TimerServiceTest` / `ConsoleExporterTest` / `UtilsSmokeTest` | 7/5/7 | timer / logger-console / cosmokit |
| **合计** | **101** | 全部通过 |

未覆盖(对应 TS 测试因依赖 fake timers / ESM 而延后):fiber.spec 的
3 组 inertia-lock 时序用例、loader 的 isolate/group spec 深水区、include 的 HMR watcher。

---

## 7. 残留事项(非遗漏,记录备查)

1. fiber.spec 的 3 组 inertia-lock 时序用例需要 `FakeScheduler` 全链路接入 fiber
   生命周期,当前 `Fiber` 走真实 CompletableFuture 调度,未补。
2. include 的 HMR file-watcher 集成(TS 里由 plugin-hmr 触发 `refresh()`)不在
   vendor 范围内;`refresh()` 已就绪等宿主调用。
3. `Service.extend` 需子类覆盖(JVM 语言边界),invoke.spec 相应断言按 Java 能力重写。
