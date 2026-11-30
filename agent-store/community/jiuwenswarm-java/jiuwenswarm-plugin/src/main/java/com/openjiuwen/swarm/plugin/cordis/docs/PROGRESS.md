# Translation Progress

Source of truth: `D:/jiuwen_projects/deepseek-harness/vendor/cordis` (the
`@deepseek-ai/cordis` v4.0.1 single package + its `node_modules` loader/include
plugins + `bin.js`). One line per source file. Update as work proceeds.

## Build scaffold
- [x] parent `pom.xml` (single-module layout, JUnit5/AssertJ/Jackson/SnakeYAML)
- [x] `DIVERGENCES.md`
- [x] `PROGRESS.md`

## Vendor core `src/*.ts` → `io.cordis.core` — DONE (2026-09-02), 93 tests green
- [x] `utils.ts` → `Symbols`, `DisposableList` (push/unshift/delete/clear),
      `Tracker`, `Invocation` (caller/shadow ThreadLocal redesign), `Errors`
      (composeError simplified; stack-splicing dropped)
- [x] `logger.ts` → `LoggerLevel`, `Logger` (format/color/code, c16/c256),
      `LoggerService` (callable via `FunctionalService.invoke`, buffer exporter)
- [x] `reflect.ts` → `Property` (sealed Service/Accessor), `Impl`,
      `ReflectService` (get/set/provide/notify/accessor/mixin; exact TS error
      strings)
- [x] `registry.ts` → `Plugin`, `Plugin.Runtime`, `Inject` (+`mergeInto`),
      `RegistryService` (instance/Class plugin shapes, inject resolution)
- [x] `service.ts` → `Service` (init/initAsync/check/resolveConfig/extend)
- [x] `events.ts` → `EventOptions`, `Hook`, `Listener`, `EventsService`
      (emit/parallel/serial/bail/waterfall with TS return-value semantics,
      any-object thisArg, internal/listener + internal/update chaining)
- [x] `fiber.ts` → `FiberState`, `CordisError`, `ValidationError`, `Fiber`
      (state machine, inertia lock, effect() with epoch-guarded async
      generator drain, getEffects, update() inactive branch, `_config`,
      `emitPluginDisposed` error isolation)
- [x] `context.ts` → `Context` (parent-pointer graph, extend/isolate/
      intercept, filterable thisArg)
- [x] `index.ts` → `package-info.java`

## Vendor `node_modules/@deepseek-ai/cordis-plugin-loader` → `io.cordis.plugin.loader` — DONE
- [x] `config/tree.ts` → `EntryTree` (entries/getTasks/await/ensureId/resolve/
      resolveGroup/create/remove/update/importByName)
- [x] `config/entry.ts` → `Entry` (id/disabled/update/init/patchContext;
      `!!js` interpolation dropped — plain-data config)
- [x] `config/group.ts` → `EntryGroup` + `Group` (composition over
      inheritance; initAsync registers stop + update)
- [x] `config/isolate.ts` → isolate plugin **not ported** (needs context
      prototype swap; document if ever needed)
- [x] `internal.ts` → `ModuleLoader` stub (Node ESM internals have no JVM
      analogue; `builtins` + `doImport` hook instead)
- [x] `index.ts` → `Loader` (provide('loader'), internal/update write-back
      hook, internal/plugin entry attach + self-dispose tracking)
- [x] Tests: `LoaderBasicSpecTest` (basic support suite), `LoaderDebugTest`,
      `MockLoader` (tests/utils.ts port)

## Vendor `node_modules/@deepseek-ai/cordis-plugin-include` → `io.cordis.plugin.include` — DONE
- [x] `applyEntryPatches` → `EntryPatches` (detached deep copy, insert
      indexing so later patches target earlier inserts, %C warn formatting)
- [x] `PatchOptions` → `EntryPatches.PatchOptions` (+`fromMap`)
- [x] `Include` (yaml/json by extension, initial bootstrap, initTree,
      refresh, atomic tmp+rename write with retry, debounced write queue)
- [x] `!!js` YAML tag → dropped (plain-data dialect; see DIVERGENCES.md)
- [x] Tests: `IncludePatchSpecTest` (8), `IncludeSpecTest` (4)

## `bin.js` → `io.cordis.CordisMain` — DONE
- [x] Root context + baseUrl from cwd, install Loader, register Include
      builtin, create the `cordis.yml` entry

## Other modules present from earlier sessions (kept, not in vendor scope)
- [x] `io.cordis.utils` (cosmokit helpers: Dict/Awaitable/DeepEqual/Time/Jsons)
- [x] `io.cordis.plugin.timer` (`TimerService`)
- [x] `io.cordis.plugin.logger.console` (`ConsoleExporter`)

## Test totals: 93 passing, 0 failing (mvn test)

## 2026-09-02 audit round (re-verified against vendor, 93 tests green)
- [x] FIXED: Fiber reload re-resolves `config = _resolveConfig(_config)` on
      every activation (TS `_reload` line 655) — was missing, so restart()
      kept the stale config
- [x] FIXED: Include `internal/update` hook (path-matched hot re-apply),
      `enqueue` serialization queue, stop-disposer registration in initTree
- [x] FIXED: Loader write-back hook honors `noSave` veto (TS: `if (noSave) return next()`)

## Remaining known divergences (documented, by design)
- Node ESM dynamic import → `builtins` map + `EntryTree.doImport` hook.
- `isolate.ts` loader plugin (context prototype surgery) not ported.
- `!!js` YAML expression interpolation not ported (plain data only).
- `composeError` long-stack splicing simplified (JVM stack traces differ).
