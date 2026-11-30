/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Frontier 投影器——v6-F 的感知层（AutoSnake space_ratio 的离散同构）。
 *
 * <p><b>视野定律</b>（三系统统一：AutoSnake Flood Fill / AlphaGo 价值
 * 网络 / 本投影器）：决策 = f(决策时可见的状态空间)。窗口 8 步裁除
 * 历史 → 模型感知截肢 → 游荡。signature 备忘治后视（去过哪），
 * 本类治前视（还能去哪）。
 *
 * <p><b>感知物定义</b>（GEPA 六物种收敛）：可达自由度——从初始观测
 * 枚举的全部容器中，减去已访问观测中出现的容器，差集即未探索空间。
 * 按方向组织（"drawer 4-7" 式聚合）供 LLM 自行推理（有推理能力的
 * 决策器只需离散清单——AutoSnake 贪心才需连续 space_ratio）。
 *
 * @since 2026-09
 */
final class FrontierProjector {
    private static final Pattern RECEPTACLE_PAT = Pattern.compile(
            "\\b([a-z]+ \\d+)\\b");

    /**
     * ALFWorld 容器白名单（R1 B1 修复：黑名单挡不住物件名——cellphone/
     * desklamp/bowl 等会混入 frontier 造成假信息"还可探索: cellphone"，
     * 模型无法 go to 物件）。容器=可前往的可数地点，物件=容器内物品。
     */
    private static final Set<String> RECEPTACLES = Set.of(
            "cabinet", "countertop", "drawer", "fridge", "microwave",
            "shelf", "sinkbasin", "safe", "dresser", "garbagecan",
            "sidetable", "desk", "toilet", "bathtubbasin", "diningtable",
            "sofa", "armchair", "bed", "coffeetable", "towelholder",
            "handtowelholder", "cart", "tvstand");

    private final Set<String> allReceptacles;

    // R4-M2: parallel tool dispatch (20-27% measured) races on add.
    private final Set<String> visitedReceptacles =
            java.util.Collections.synchronizedSet(new LinkedHashSet<>());

    /**
     * Constructs a projector from the initial observation's receptacle list.
     *
     * @param initialObs reset 返回的初始观测（枚举全部容器）
     */
    FrontierProjector(final String initialObs) {
        allReceptacles = receptaclesOf(initialObs);
    }

    /**
     * 记录一步观测（更新已访问容器集）。
     *
     * @param obs 工具结果观测
     */
    void recordObs(final String obs) {
        synchronized (visitedReceptacles) {
            visitedReceptacles.addAll(receptaclesOf(obs));
        }
    }

    /**
     * Frontier 视图（自由度的离散投影——剩余未访问容器清单）。
     *
     * @return 未访问容器名列表（空=全覆盖）
     */
    List<String> frontier() {
        List<String> out = new ArrayList<>();
        synchronized (visitedReceptacles) {
            for (String r : allReceptacles) {
                if (!visitedReceptacles.contains(r)) {
                    out.add(r);
                }
            }
        }
        return out;
    }

    /**
     * 自由度比率（AutoSnake space_ratio 同构——连续量，供指标面）。
     *
     * @return 未访问容器数 / 全部容器数（0.0~1.0）
     */
    double spaceRatio() {
        if (allReceptacles.isEmpty()) {
            return 0.0;
        }
        return (double) frontier().size() / allReceptacles.size();
    }

    /**
     * 备忘注入文本（自由度视图——给 LLM 的离散呈现）。
     *
     * @return 注入文本（frontier 为空时返回空串——全覆盖无需注入）
     */
    String memoView() {
        List<String> f = frontier();
        if (f.isEmpty()) {
            return "";
        }
        return "还可探索: " + String.join(", ", f) + "。";
    }

    /**
     * 从观测文本提取容器名（纯函数，供单测锁定）。
     *
     * @param obs 观测文本
     * @return 容器名集合（保序去重）
     */
    static Set<String> receptaclesOf(final String obs) {
        Set<String> out = new LinkedHashSet<>();
        if (obs == null) {
            return out;
        }
        Matcher m = RECEPTACLE_PAT.matcher(obs);
        while (m.find()) {
            String instance = m.group(1);
            String type = instance.substring(0, instance.lastIndexOf(' '));
            if (RECEPTACLES.contains(type)) {
                out.add(instance);
            }
        }
        return out;
    }
}