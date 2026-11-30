# Divergences from Cordis TypeScript

This file documents every place where `cordis-java` diverges from the
TypeScript original (`D:/jiuwen_projects/cordis`, v4.0.0-rc.8). Each entry
says what changed, why, and the user-visible impact. Per SKILL.md §3, the
goal is **functional equivalence** for every behavior the test suite
asserts; the API *shape* changes where Java has no analogue.

## 1. Service access: `ctx.foo` → `ctx.foo()` / `ctx.get("foo")`

**TS:** `Context` is a `Proxy`; reading `ctx.foo` resolves the `foo` service
through the reflect layer's `get` trap. Writing `ctx.foo = x` requires a
prior `provide()`.

**Java:** Java cannot intercept plain field access. Services are accessed
two ways:
- **By name:** `ctx.get("foo")` / `ctx.set("foo", value)` — always
  available, used by plugin authors who want dynamic access.
- **By typed accessor:** `ctx.foo()` / `ctx.foo(value)` — hand-written
  accessor methods declared on `Context` for each built-in service
  (SKILL §3.1.1 option #1, chosen for the framework hot path). Plugin
  authors either declare their own accessors on a `Context` subclass or
  fall back to `ctx.get`/`ctx.set`.

**Error messages are preserved verbatim** (they are asserted by
`reflect.spec.ts`):
- `cannot get property "X" without inject`
- `cannot set property "X" without provide`
- `service "X" has been registered at <fiber-name>`
- `cannot get required service "X" in inactive context`

**Visible impact:** plugin authors writing against `cordis-java` call
`ctx.logger().info(...)` instead of `ctx.logger.info(...)`. This is the
single biggest API shift and is unavoidable on the JVM.

## 2. Shadow / caller traceability: `Symbol`-keyed slots → `ThreadLocal<Invocation>`

**TS:** `utils.ts` `createTraceable` is a `Proxy` that injects two hidden
fields on every tracked-object access:
- `symbols.caller` — the consumer `Context`
- `symbols.shadow` — the service's own origin `Context`

**Java:** No per-access interception for concrete-class method calls. We
replace the invisible injection with an explicit `Invocation` record
carried in a `ThreadLocal`:
```java
public final class Invocation {
  public final Context caller;   // TS symbols.caller
  public final Context shadow;    // TS symbols.shadow, or null if noShadow
  public static Invocation current();
  public static void run(Invocation inv, Runnable body);
}
```
The reflect layer stashes `new Invocation(consumerCtx, serviceOriginCtx)`
before returning a service; services opt in by reading
`Invocation.current().caller()` / `.shadow()`.

**`noShadow` rule:** a service whose `Tracker.noShadow` is true gets
`Invocation` with `shadow = null`, matching the TS `to.be.undefined`
assertion in `shadow.spec.ts`.

**Shadow stripping (assertion 4):** when a service method calls
`ctx.plugin(...)` / `ctx.fiber...`, the dispatch routes through the
service's `originCtx` field (its constructor arg), **never** the caller
view. This reproduces the "no error logs" outcome of `shadow.spec.ts`
assertion 4.

**Visible impact:** TS plugins read `this.ctx[symbols.caller]` as if it
were a property; Java plugins call `Invocation.current().caller()`.
Observable behavior (the four `shadow.spec.ts` assertions) matches.

## 3. Callable services: `ctx.foo()` → `FunctionalService.invoke(...)`

**TS:** `[Service.invoke]` makes a service object itself callable —
`ctx.foo()` returns the merged config.

**Java:** Arbitrary objects can't be made callable. Callable services
implement a `FunctionalService` interface with a designated
`invoke(Object... args)` method. `invoke.spec.ts`'s
"`ctx.foo()` returns merged config" becomes `ctx.foo().invoke()`.

**Visible impact:** call sites change from `ctx.foo()` to
`ctx.foo().invoke()`. The shadow/caller traceability for callable services
(`invoke.spec.ts` "callable services receive the caller") is preserved by
threading the `caller` Context through `invoke`'s receiver via the
`Invocation` ThreadLocal.

## 4. Decorators: `@Inject('foo')` → static field or constructor call

**TS:** `@Inject('foo')` on a method registers it to run when `foo` is
provided. `decorator.spec.ts` covers this.

**Java:** No stable language-level decorators. Replace with:
- **class-level inject:** a `static List<String> inject = List.of("foo")`
  (or `static String[] inject = {"foo"}`) field on the Service/Plugin.
- **method-level inject:** call `ctx.inject(List.of("foo"), this::method)`
  from the constructor. The "block until provided, re-run on re-provide"
  semantics are preserved.

**Visible impact:** method-level `@Inject` ergonomics are lost; plugin
authors write the `ctx.inject(...)` call explicitly. Class-level inject
reads as a static field instead of a decorator. If a user writes many
method-inject plugins and wants the ergonomics back, an annotation
processor can be built later (SKILL §3.1.1 option #3, not built by
default).

## 5. Async: `Promise`/`async`/`await`/`async function*` → `CompletableFuture`

**TS:** `Promise<T>`, `async fn`, `await x`, `async function*` /
`for await...of`.

**Java (JDK 17, no virtual threads):** every async construct maps to
`java.util.concurrent.CompletableFuture` composition:
- `Promise<T>` → `CompletableFuture<T>`
- `async fn` → `CompletableFuture<T> method()`
- `await x` (inside async) → `.thenCompose(...)` (non-blocking) or
  `.join()` (blocking, only inside already-async code)
- `async function*` / `for await...of` → a small `AsyncIterator<T>`
  helper (queue + `CompletableFuture<IteratorResult<T>>` per `next`),
  with an abort signal threaded through every `await` in the producer
  body so mid-iteration cancellation works (SKILL §4.3.1).
- `await Promise.resolve()` (the microtask yield) →
  `CompletableFuture.completedFuture(null).thenComposeAsync(...)` on the
  common pool. NOT `Thread.yield()` / `Thread.sleep(0)`.

**Visible impact:** plugin authors writing async code use
`CompletableFuture` chains, not `async`/`await`. Async generators are
verbose but the ordering assertions (`dispose.spec.ts` "async yield")
hold.

## 6. Schemas: `schemastery` (`z`) → hand-written `ConfigSchema` impls

**TS:** `z.object({...}).i18n({...})` declares config schemas with
defaults, roles, and i18n of field labels.

**Java:** a small `ConfigSchema` interface (mirroring the
`@standard-schema/spec` `~standard` protocol — `validate`/`merge`/
`simplify`). Each plugin ships its own `record`-validating schema impl
(e.g. `HmrConfigSchema` validates `base: String`, `root: List<String>`).

- `.default(x)` → the schema's `validate` injects the default when the
  key is absent (load-bearing — hmr's `root`/`ignored`/`debounce` defaults
  are asserted by tests).
- `.role('table'/'ms')` → UI hints, no JVM runtime effect. Dropped.
- `.i18n({...})` → i18n of *config field labels*, not runtime messages.
  Dropped for the first cut; field labels come from Javadoc. If a user
  needs localized config UI, load the YAML locale files via SnakeYAML
  into a `ResourceBundle` later.

**Visible impact:** no `z` runtime in Java; configs are code-declared
records. Verbose but explicit and debuggable.

## 7. Fake timers: `vi.useFakeTimers` → `Scheduler` + `FakeScheduler`

**TS:** `tests/utils.ts` `withTimers` uses Vitest's fake clock;
`vi.advanceTimersByTimeAsync` flushes microtasks automatically.

**Java:** an injectable `Scheduler` interface with `RealScheduler`
(wraps `ScheduledExecutorService`) and `FakeScheduler` (advances a
virtual clock, runs due tasks on demand). Every `setTimeout`/`setInterval`
call site in `timer`, `fiber`, `include` goes through `ctx.scheduler()`,
not `java.util.Timer`. The inertia-lock fiber-state tests assert exact
`FiberState` per `FakeScheduler.advance(ms)` tick.

**Interplay with `CompletableFuture`:** `FakeScheduler.advance(ms)` runs
due tasks synchronously on the test thread, but `_reload`/`_unload` are
`CompletableFuture` chains that don't self-advance. Tests use a
same-thread executor so async callbacks run inline during `advance`, or
follow `advance` with `.join()` on the inertia future (SKILL §4.4 fix a).

**Visible impact:** test ergonomics differ; production code calls
`ctx.scheduler().delay(ms)` returning `CompletableFuture<Void>` rather
than `setTimeout`/`Promise`.

## 8. Concurrency: single-threaded event loop → common `ForkJoinPool`

**TS:** single-threaded (the event loop). The Java port runs
`CompletableFuture` callbacks on the common `ForkJoinPool`, so fibers'
`_reload`/`_unload` chains interleave.

**Java rules (SKILL §4.4, must be followed or tests flake):**
- `volatile` on `_runner.epoch`, `inertia`, `state`, `_error`.
- `synchronized(this)` (or a `ReentrantLock`) for the epoch CAS in
  `_setEpoch`, the state-transition block in `_updateState`, the
  `_disposables` push/delete during `effect()` registration.
- `EventsService._hooks` uses `CopyOnWriteArrayList<Hook>` per event name.
- No `synchronized` on `Context.get`/`set`/`extend` (would deadlock under
  the fiber lock).

**Visible impact:** none for plugin authors; internal.

## 9. `Proxy` traps → explicit delegation

**TS:** `Context` is a `Proxy` with `get`/`set`/`has` traps;
`createTraceable` is a `Proxy` with `get`/`set`/`apply` traps; the reflect
layer's `handler` is a `ProxyHandler<Context>`.

**Java:** no general equivalent of `Proxy` traps for concrete-class field
access or arbitrary method invocation. Replaced with:
- explicit `get`/`set`/`has` delegation methods on `Context` →
  `ReflectService`.
- the `Invocation` ThreadLocal for shadow/caller (divergence #2).
- `FunctionalService.invoke(...)` for callable services (divergence #3).
- `java.lang.reflect.Proxy` is NOT used in the framework hot path
  (SKILL §3.1.1 option #1 chosen over option #2). Plugin authors who want
  typed accessors may use a `Services` interface + dynamic proxy
  (option #2), but only for plugin code, never in the framework.

**Visible impact:** the access ergonomics shift (divergences #1, #2, #3).
The observable behavior the tests pin is preserved.

## 10. Node ESM internals → `ClassLoader`-based plugin registry

**TS:** `loader/internal.ts` (`ModuleLoaderV1/V2`, `ModuleJob`,
`LoadCache`) and the entire `hmr` package use Node's
`internal/modules/esm/loader`, `--expose-internals`, `import(name)`.

**Java:** no equivalent. Reworked:
- `EntryTree.import(name)` → a `PluginImporter` interface with a default
  `ClassLoaderImporter` (`Class.forName(name).getDeclaredConstructor()
  .newInstance()`) and config-file-driven importers
  (`YamlImporter`/`JsonImporter`). Full design in
  `reference/loader-hmr-jvm-design.md`.
- `internal.ts` is NOT ported verbatim; replaced by a minimal
  `PluginLoader` abstraction.
- `hmr` is **stubbed by default** (`Hmr.init()` throws
  `UnsupportedOperationException("HMR is not supported on the JVM; use a
  build-tool restart")`). The `analyzeChanges` classification algorithm
  (pure logic) ports cleanly for a future JVM class-reloading impl.
  Tests are `@Disabled` with a reason.

**Visible impact:** plugin loading is by Java class name / config file,
not by ESM module path. HMR is not available; restart the JVM instead.
Surface to the user only if they explicitly ask for real HMR.

## 11. `create-cordis` generates Java, not TS

**TS:** `create-cordis` scaffolds a TS starter (`tsconfig.json`,
`package.json`, `.ts` files).

**Java:** `cordis-create` generates a valid Java starter project: a
parent `pom.xml`, an `App.java` with `main(String[])` that constructs a
`Context` and loads a config, and a `cordis.yml` (or `cordis.json`) config
file the `Include` plugin can read.

**Visible impact:** generated artifacts are Java, not TS.

## 12. cosmokit utilities → in-tree Java helpers

**TS:** depends on `cosmokit` (`Dict`, `Awaitable`, `Promisify`,
`defineProperty`, `isNullable`, `hyphenate`, `deepEqual`, `Time`).

**Java:** small helpers in `cordis-core`'s `io.cordis.core` package:
- `Dict<T>` → `Map<String, T>` (use `LinkedHashMap` to preserve
  insertion order, mirroring TS object iteration).
- `Awaitable<T>` → `T` (sync) or `CompletableFuture<T>` (async), picked
  per method.
- `defineProperty(obj, key, value)` → direct field assignment; for the
  non-enumerable case, a private field.
- `hyphenate(name)` → a small `hyphenate()` helper (camelCase →
  kebab-case), used by `LoggerService` for default logger names.
- `deepEqual(a, b)` → a hand-written recursive `deepEquals` that treats
  `null` and absent-key identically (TS `deepEqual` does; Jackson's
  `JsonNode.equals` does too, used as a cross-check). Used by
  `loader/config/entry.ts` for config diffing.
- `Time.template(fmt)` / `Time.format(ms)` → `DateTimeFormatter` for
  `template`; for `format(ms)` (humanized duration), a small helper using
  `Duration`.

**Flag for verification:** `deepEqual`'s `undefined`-vs-missing-key
handling and `Time.format`'s exact output. Documented here if a mismatch
is found during the loader port.

## 13. Generator functions → `Stream`/`Iterator`/`AsyncIterator`

**TS:** `function*`/`yield` (sync generators) and `async function*` /
`for await...of` (async generators).

**Java:**
- sync generator → `Stream<T>` (built with `Stream.generate`/`iterate`)
  or an `Iterator<T>` impl. `mixin` and `effect(function* () {...})` use
  this.
- async generator → `AsyncIterator<T>` (divergence #5), with the abort
  signal threaded through every `await` (SKILL §4.3.1).

**Visible impact:** plugin authors writing generators use `Stream`/
`Iterator`/`AsyncIterator`, not `function*`.

## 14. `Symbol`-keyed hidden slots → `Symbols` string constants

**TS:** `Symbol.for('cordis.shadow')`, `Symbol.for('cordis.init')`, etc.

**Java:** Java has no symbols. A `Symbols` class holds `public static
final String` constants (`SHADOW = "cordis.shadow"`, etc.), used as map
keys in a dedicated namespace. The global symbol registry → shared string
constant.

**Visible impact:** internal; plugin authors use the
`Invocation`/`FunctionalService`/accessor APIs instead of symbol-keyed
slots.


## N. Event listeners: `(...) => any` → `Listener` (added 2026-09-02)

**TS:** listeners are functions returning any value; `serial`/`bail` stop at
the first bail value, `waterfall` threads return values through the `next`
continuation, and the dispatch thisArg may be any object or function.

**Java:** listeners implement `io.cordis.core.Listener`
(`Object apply(Object[] args)`). Void listeners can be adapted with
`Listener.from(consumer)`. `Context.on`/`once` accept `Listener` directly
(lambdas work). The thisArg is generalized: any non-`String` first dispatch
argument is treated as the thisArg (TS checks object/function); its
`Filterable` contract decides hook filtering, and `Invocation.currentThis()`
exposes it to hooks (used by the Loader write-back hook to find the updating
fiber). `bail` returns the first bail value; `serial` awaits each listener
in order and stops at the first bail value; `waterfall` composes listeners
around the trailing `next` listener and returns the outermost value; a
listener that never calls `next` vetoes the rest of the chain (including the
built-in behavior) exactly as in TS.

## N+1. Loader write-back hook (added 2026-09-02)

The vendor Loader registers a `global, prepend` `internal/update` hook that
writes the resolved config back to `entry.options.config` and persists via
`tree.write()`. The Java `Loader` now ports this hook verbatim (including
the noSave veto and the "child fiber of the tree owner" skip). Because Java
hooks cannot read a JS-bound `this`, the updating fiber is obtained from
`Invocation.currentThis()`.

## N+2. `!!js` YAML expression interpolation dropped (include plugin)

The vendor include dialect serializes `!!js` expression scalars into the
config file and interpolates them at entry activation (`evaluate`/`interpolate`
in loader `config/utils.ts`, the `JsExpr` YAML type in include). The Java
port keeps the config dialect plain-data: SnakeYAML parses the file, but
expression tags are not registered, and `Entry.resolveConfig` returns the
parsed value as-is. Host code needing computed config should compute it
before writing the file. Everything else in the include semantics — patch
application (`applyEntryPatches`), initial-file bootstrap, atomic
tmp+rename writes with EBUSY/EACCES retry, debounced write queue — is
ported and tested.


## N+3. 第二轮偏差修复(2026-09-02)

上轮盘点的 8 处行为偏差已全部修复,要点:

1. **Listener/parallel**:`parallel` 现并发启动全部 listener,同步抛出与返回 future
   的拒绝统一 allSettled 后聚合成 `AggregateException`(TS `Promise.allSettled` 语义)。
2. **internal/get|set waterfall**:`ReflectService.get/set` 的服务读写路径现在经过
   `internal/get` / `internal/set` waterfall,插件可拦截或替换解析(返回值替代内建逻辑;
   调用 `next()` 走内建 fiber 链解析)。
3. **mixin**:`ReflectService` 构造注册 reflect/fiber/registry/events 四组 mixin;
   mixed-out 方法经 `ReflectService.BoundMethodInvoker`(可 `run(Object...)` 调用)暴露;
   `Context.get` 先于 reflect 解析内建服务字段(events/logger/reflect/registry),
   对齐 TS `Reflect.has(target, prop)` 优先的 proxy trap 顺序。
4. **Context.has / ReflectService.has**:对齐 TS proxy has trap(内建字段 + meta + props)。
5. **EntryTree.await**:任务清空后聚合 await 全部 entry fiber;单失败单抛、多失败
   `AggregateException(failures, "loader fibers failed")`。
6. **事务回滚**:`EntryGroup.update` 失败时逆序移除新增 entry、按旧配置重建、恢复 data
   引用;duplicate id 抛 TypeError;树 owner 已销毁时跳过清理(TS 行为)。
   `Entry.update` 在 dispose/init/patch 失败时恢复 `options = legacy` 并重 patch。
7. **effect 共享清理**:`Fiber.effect` 返回的 disposer 现持有 in-flight future;
   第二个 caller(外层 effect 或结构 owner)join 正在进行的清理,不再重复执行
   (TS `effectInertia` 语义)。
8. **isSpecialProperty**:改为 `Integer.parseInt(name.trim()).toString() === name`,
   与 TS `parseInt(prop).toString() === prop` 一致("1" 特殊、"1.5"/"007" 不特殊)。
9. **Loader**:补 showLog reload hook(第三个 internal/update hook)与写回 hook 的
   noSave veto;`importByName` 对普通名回退 builtins 注册表。

## N+4. 第三轮修复(2026-09-02)

1. **effect 错误路由修正**:`_execute` 的 async-return 分支在被拒绝时不再把异常
   传播给 disposer——改为回滚已收集 disposables + `ctx.logger().error` + dispose
   正常 resolve(SKILL §3.2.1 规则 2,TS `task.catch(() => dispose()).catch(logger.error)`)。
2. **waterfall `next` 语义**:移除错误的 double-call 守卫,对齐 TS
   `next = () => { const cb = cbs.shift() ?? inner; return cb(...args) }`——
   next 可多次调用,每次推进一个 hook,耗尽后落到内建 inner;不调 next 即 veto。
3. **内部回调终态**:`internal/get` / `internal/set` 的内建回调不再调用 `next()`
   (它们是链条终点;此前会无限自递归)。
4. **dispose.spec 四象限断言补全**:async-yield-with-error 现锁定 `seq=[1]` +
   dispose resolve;async-return-with-error 锁定 `seq=[]` + dispose resolve。

## N+5. 第四轮修复(2026-09-03)

1. **Include Class 形态加载**:新增 `PluginInit` 接口(JS `[Service.init]` 的
   Java 对应,供非 `Service` 子类的 class 插件声明初始化钩子;返回值作为 effect
   结果被 fiber 收集)。registry 的 class 路径在 `Service.initAsync()` 之后识别
   `PluginInit.init()`。`Include` 实现之,并补 `(Context, Object)` 构造器重载、
   将 `INJECT` 常量更名为 `inject` 以匹配 `readStaticInject` 的查找。
2. **child context 内建服务继承**:`Context.builtinService` 沿 parent 链回退,
   修复 `extend()` 产物上 `get("events")` 返回 null 的继承断链(TS 中这些服务是
   root 的自有属性,经原型链继承)。
3. **Entry 导入错误传播**:`doInit` 的同步导入异常不再吞成日志,包装为
   `failed to import loader entry <id> (<name>): <detail>` 传播(TS `updateError('import', ...)`)。
4. **Logger 异常渲染**:`format` 对首参 Throwable 使用 JVM stack trace 文本,
   对齐 TS `error.stack || error.message`。

## N+6. 第五轮修复(2026-09-03)

- **`Fiber.update` 返回类型**:对齐 TS——返回 waterfall 结果(内建回调返回的
  restart future;hook veto 时为已完成 future)。`Entry._patchContext` 现在
  等待重启完成(TS `await this.fiber.update(...)`)。
