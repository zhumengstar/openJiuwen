/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ALFWorld 桥进程（Java 侧）——spawn python bridge，行式 JSON 双工。
 *
 * <p>协议见 alfworld_bridge.py：list/reset(i)/step(action)/admissible。
 * 生命周期单进程——一个桥实例串行服务多 episode（reset(i) 切换任务），
 * 进程级隔离使 Java 侧零 Python 依赖。
 *
 * @since 2026-09
 */
public final class AlfworldBridge implements AutoCloseable {
    private final Process proc;
    private final BufferedReader in;
    private final OutputStream out;
    private final List<String> games = new ArrayList<>();
    private volatile String lastGame = "?";

    /**
     * 启动桥进程并读取游戏清单。
     *
     * @param pythonBin python 可执行（须已装 alfworld）
     * @param bridgeScript 桥脚本路径
     * @param gameDir 预注册任务目录（只含选中任务的 tw-pddl）
     * @throws IOException 进程启动/握手失败
     */
    public AlfworldBridge(final Path pythonBin, final Path bridgeScript,
            final Path gameDir) throws IOException {
        proc = new ProcessBuilder(pythonBin.toString(), bridgeScript.toString(),
                gameDir.toString())
                .redirectErrorStream(false)
                .start();
        in = new BufferedReader(new InputStreamReader(
                proc.getInputStream(), StandardCharsets.UTF_8));
        out = proc.getOutputStream();
        // 握手 v4：python 启动即无条件推 games 行——直读之，不发请求
        // （v3 的 list 请求无对应分发分支，其 error 回执会顶掉首条
        // reset 的回复——每桥必炸一次的错位根因）
        Map<?, ?> hello = (Map<?, ?>) parse(readProtocolLine());
        for (Object g : (List<?>) hello.get("games")) {
            games.add(String.valueOf(g));
        }
        if (games.isEmpty()) {
            throw new IOException("bridge handshake: no games in " + gameDir);
        }
    }

    /**
     * 重置到指定任务。
     *
     * @param idx 游戏序号（清单序）
     * @return 初始观测
     * @throws IOException IO 失败
     */
    public String reset(final int idx) throws IOException {
        Map<?, ?> r = speak(Map.of("cmd", "reset", "i", idx));
        require(r, "obs");
        Object game = r.get("game");
        lastGame = game == null ? "?" : String.valueOf(game);
        return String.valueOf(r.get("obs"));
    }

    /**
     * 最近一次 reset 的游戏路径（配对审计真源——桥重启后以实际
     * 游戏路径对齐两格，不依赖 episode 序号假设）。
     *
     * @return 游戏 tw-pddl 路径
     */
    public String lastGame() {
        return lastGame;
    }

    /**
     * 桥进程是否存活。
     *
     * @return true=存活
     */
    public boolean isAlive() {
        return proc.isAlive();
    }

    /**
     * 执行动作。
     *
     * @param action 动作文本（如 "go to cabinet 1"）
     * @return 步结果（obs/done/won）
     * @throws IOException IO 失败
     */
    public StepResult step(final String action) throws IOException {
        Map<?, ?> r = speak(Map.of("cmd", "step", "action", action));
        require(r, "obs");
        return new StepResult(String.valueOf(r.get("obs")),
                Boolean.TRUE.equals(r.get("done")),
                Boolean.TRUE.equals(r.get("won")));
    }

    /** 一步结果。 */
    public record StepResult(String obs, boolean done, boolean won) {
    }

    /**
     * 游戏清单（握手时读取的不可变副本）。
     *
     * @return tw-pddl 路径列表
     */
    public List<String> games() {
        return List.copyOf(games);
    }

    private synchronized Map<?, ?> speak(final Map<String, Object> req)
            throws IOException {
        out.write((json(req) + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        Map<?, ?> reply = parse(readProtocolLine());
        if (reply.containsKey("error")) {
            throw new IOException("bridge error: " + reply.get("error"));
        }
        return reply;
    }

    /**
     * 读下一协议行（跳过非 JSON 的 banner/进度残留——契约由 python
     * 侧保证，此处双保险）。
     *
     * @return 协议行
     * @throws IOException 桥关闭
     */
    private String readProtocolLine() throws IOException {
        String line = in.readLine();
        while (line != null && !line.startsWith("{")) {
            line = in.readLine();
        }
        if (line == null) {
            throw new IOException("bridge closed (alive="
                    + proc.isAlive() + ")");
        }
        return line;
    }

    private static Map<?, ?> parse(final String line) throws IOException {
        try {
            return (Map<?, ?>) new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(line, Object.class);
        } catch (ClassCastException e) {
            throw new IOException("bridge non-object reply: " + line, e);
        }
    }

    private static String json(final Map<String, Object> req) {
        StringBuilder sb = new StringBuilder("{");
        req.forEach((k, v) -> sb.append('"').append(k).append("\":")
                .append(v instanceof Number || v instanceof Boolean
                        ? String.valueOf(v) : '"' + escape(String.valueOf(v))
                        + '"')
                .append(','));
        sb.setLength(sb.length() - 1);
        return sb.append('}').toString();
    }

    private static String escape(final String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static void require(final Map<?, ?> r, final String key)
            throws IOException {
        if (!r.containsKey(key)) {
            throw new IOException("bridge reply missing " + key + ": " + r);
        }
    }

    @Override
    public void close() {
        proc.destroyForcibly();
    }
}