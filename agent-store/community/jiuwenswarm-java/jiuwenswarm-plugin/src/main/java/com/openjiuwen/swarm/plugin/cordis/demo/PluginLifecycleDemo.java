package com.openjiuwen.swarm.plugin.cordis.demo;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Fiber;
import com.openjiuwen.swarm.plugin.cordis.core.Plugin;
import com.openjiuwen.swarm.plugin.cordis.core.Service;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * cordis-java 插件生命周期 demo —— 演示四大核心能力：
 * <p>
 * 场景 1  依赖注入：消费者先注册（PENDING 等待），服务就绪后自动激活；
 * 卸载服务提供者，消费者随之自动停机。
 * 场景 2  加载 / 卸载：apply 里 collect 的清理回调在卸载时反序执行。
 * 场景 3  按配置变更重启：fiber.update() → 停旧实例 → 以新配置重新 apply。
 * 场景 4  Loader 配置树：批量加载、配置热更、禁用、移除、批量失败整批回滚。
 * <p>
 * 运行：mvn compile && java -cp target/classes com.openjiuwen.swarm.plugin.cordis.demo.PluginLifecycleDemo
 */
public class PluginLifecycleDemo {

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
//        scene1Inject();
//        scene2LoadUnload();
//        scene3ConfigRestart();
        scene4LoaderTree();
    }

    // ─────────────────────────────────────────────────────────────────
    // 场景 1: 依赖注入
    // 插件通过 inject() 声明依赖；Fiber 构造后依赖未就绪则停在 PENDING，
    // 服务被 provide 时 ReflectService.notify() 会自动唤醒它。
    // ─────────────────────────────────────────────────────────────────
    static void scene1Inject() throws Exception {
        banner("场景 1: 依赖注入 —— 消费者先注册，等依赖就绪后自动激活");

        Context root = new Context();

        // 消费者：声明 inject {"clock": null}。clock 尚无人提供 → fiber PENDING。
        Plugin consumer = new Plugin() {
            @Override
            public String name() {
                return "consumer";
            }

            @Override
            public Map<String, Object> inject() {
                Map<String, Object> inject = new LinkedHashMap<>();
                inject.put("clock", null);
                return inject;
            }

            @Override
            public void apply(Context ctx, Object config) {
                ClockService clock = (ClockService) ctx.get("clock");
                System.out.println("  [consumer] 已激活, 注入的 clock.now() = " + clock.now());
                ctx.fiber().collect(() -> System.out.println("  [consumer] 卸载清理"));
            }
        };
        Fiber consumerFiber = root.plugin(consumer, null);
        System.out.println("  注册 consumer 后状态 = " + consumerFiber.state + " (在等 clock)");

        // 提供者：Service 子类在构造时自动 provide("clock", this)。
        Plugin provider = Plugin.of((Context ctx) -> {
            new ClockService(ctx);
            return null;
        });
        Fiber providerFiber = root.plugin(provider, null);
        providerFiber.await().join();
        consumerFiber.await().join();
        System.out.println("  clock 就绪后 consumer 状态 = " + consumerFiber.state);

        // 反向联动：卸载提供者 → 服务消失 → 消费者自动 unload。
        root.registry().delete(provider);
        System.out.println("  卸载 provider 后 consumer 状态 = " + consumerFiber.state);
    }

    // ─────────────────────────────────────────────────────────────────
    // 场景 2: 加载 / 卸载
    // apply 期间通过 ctx.fiber().collect(...) 登记清理回调；
    // registry().delete 卸载 fiber，所有回调按登记的反序执行。
    // ─────────────────────────────────────────────────────────────────
    static void scene2LoadUnload() throws Exception {
        banner("场景 2: 加载 / 卸载 —— 卸载时反序执行 collect 的清理回调");

        Context root = new Context();

        Plugin db = new Plugin() {
            @Override
            public String name() {
                return "db";
            }

            @Override
            public void apply(Context ctx, Object config) {
                System.out.println("  [db] 打开连接池");
                ctx.fiber().collect(() -> System.out.println("  [db] 关闭连接池"));
                System.out.println("  [db] 打开缓存");
                ctx.fiber().collect(() -> System.out.println("  [db] 清空缓存"));
            }
        };
        Fiber dbFiber = root.plugin(db, null);
        dbFiber.await().join();
        System.out.println("  db 状态 = " + dbFiber.state);

        root.registry().delete(db);   // 卸载：注意清理输出是反序的
        System.out.println("  db 卸载后状态 = " + dbFiber.state
                + ", registry 大小 = " + root.registry().size());
    }

    // ─────────────────────────────────────────────────────────────────
    // 场景 3: 按配置变更重启
    // fiber.update(newConfig) 走 internal/update waterfall → 停掉旧实例
    // （反序跑清理）→ 用新配置重新 apply。同类、新配置，无需重建对象。
    // ─────────────────────────────────────────────────────────────────
    static void scene3ConfigRestart() throws Exception {
        banner("场景 3: 按配置变更重启 —— update() = 停旧 + 以新配置重启");

        Context root = new Context();
        Fiber fiber = root.plugin(new Greeting(),
                Map.of("greeting", "你好", "target", "world"));
        fiber.await().join();

        fiber.update(Map.of("greeting", "Hello", "target", "cordis"), false).join();
        System.out.println("  重启完成, 当前 config = " + fiber.config + ", 状态 = " + fiber.state);
    }

    // ─────────────────────────────────────────────────────────────────
    // 场景 4: Loader 配置树（生产推荐的插件编排入口）
    // 插件按名字注册进 loader.builtins，配置树里一行 EntryOptions = 一个
    // 插件实例。增删改查配置树即可热插拔；批量更新失败时整批回滚。
    // ─────────────────────────────────────────────────────────────────
    static void scene4LoaderTree() throws Exception {
        banner("场景 4: Loader 配置树 —— 批量加载 / 热更 / 禁用 / 移除 / 失败回滚");

        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await().join();
        loader.builtins.put("greet", new Greeting());   // 名字 → 插件 的解析表

        // 1) 批量加载：两行配置 = 两个独立 fiber
        loader.read(List.of(
                entry("g1", "greet", Map.of("greeting", "Bonjour", "target", "monde")),
                entry("g2", "greet", Map.of("greeting", "Hallo", "target", "Welt")))).join();
        System.out.println("  批量加载后 entries = " + loader.store.keySet());
//
        // 2) 配置热更：配置树 diff → fiber.update → 重启
        EntryOptions patch = new EntryOptions();
        patch.config = Map.of("greeting", "Salut", "target", "le monde");
        loader.update("g1", patch).join();
        loader.await().join();
        System.out.println("  g1 热更后 options.config = " + loader.resolve("g1").options.config);
//
        // 3) 禁用 → 该 entry 的 fiber 被 dispose
        EntryOptions off = new EntryOptions();
        off.disabled = true;
        loader.update("g1", off).join();
        System.out.println("  g1 禁用后 fiber.state = " + loader.resolve("g1").fiber.state);
//
//        // 4) 移除
        loader.remove("g2");
        System.out.println("  移除 g2 后 entries = " + loader.store.keySet());
//
//        // 5) 批量插入含一个解析不到的插件名 → 整批回滚，ok1 也不留
//        try {
//            loader.read(List.of(
//                    entry("ok1", "greet", Map.of("greeting", "Hi", "target", "there")),
//                    entry("bad1", "no-such-plugin", null))).join();
//        } catch (Throwable err) {
//            System.out.println("  批量插入失败(预期): " + rootCause(err));
//        }
//        System.out.println("  回滚后 entries = " + loader.store.keySet() + " (ok1 已随整批回滚)");
    }

    private static EntryOptions entry(String id, String name, Object config) {
        EntryOptions o = new EntryOptions(id, name);
        o.config = config;
        return o;
    }

    private static void banner(String title) {
        System.out.println();
        System.out.println("══ " + title);
    }

    private static String rootCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        return cur.getMessage() != null ? cur.getMessage() : cur.toString();
    }

    /**
     * Service 子类：构造即注册为名为 "clock" 的服务。
     */
    static class ClockService extends Service {
        ClockService(Context ctx) {
            super(ctx, "clock");
        }

        String now() {
            return LocalTime.now().withNano(0).toString();
        }
    }

    /**
     * 可复用的示例插件：apply 时打印配置，并登记清理回调。
     */
    static class Greeting implements Plugin {
        @Override
        public String name() {
            return "greeting";
        }

        @Override
        public void apply(Context ctx, Object config) {
            Map<?, ?> cfg = (Map<?, ?>) config;
            System.out.println("  [greeting] 启动: greeting=" + (cfg == null ? null : cfg.get("greeting"))
                    + ", target=" + (cfg == null ? null : cfg.get("target")));
            ctx.fiber().collect(() -> System.out.println("  [greeting] 停止旧实例" + "===" + config));
        }
    }
}
