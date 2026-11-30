---
name: strategic-asset-allocation
description: 调用约束优化引擎并解释可行域与成本。用于战略配置建议生成。
version: '1.0'
owner: PBA开发方
metadata:
  skill_id: S05
  agent: SA04
requires:
  tools:
    - run_saa
    - constraint_snapshot
  engines:
    - name: saa
      version: saa-1
---

# strategic-asset-allocation（S05）

## 适用/不适用场景
- 适用：调用约束优化引擎并解释可行域与成本。用于战略配置建议生成。
- 不适用：超出本 Skill 输入合同或需要人工法定流程的场景（见"典型不得做"）。

## 必需输入及缺失处理
- 输入：确认后的约束、穿透后持仓、选定CMA、场景
- 缺失处理：显式标记缺失并要求补充；缺失不是0，不以默认值伪装完整。

## 输出
- 候选权重、风险/成本指标、绑定约束、不可行解释与放宽选项

## 允许工具和权限
- run_saa（确定性引擎 saa-1）, constraint_snapshot（只读约束快照）
- 只读优先；无写权限；Skill 文本不授予超出认证主体的权限。

## 随附文件
- `scripts/saa.py`：约束优化引擎实现（saa-1），宿主 `pba_backend.engines.saa` 由此加载；
  `capital-market-assumption-selection` 与 `goal-attainment-simulation` 复用同一实现。

## 证据要求
- 输出引用引擎版本/参数/种子与来源事件；数值可追溯到输入。

## 步骤和退出条件
1) 组装 SAARequest 2) 调用 run_saa 3) 解释候选差异 4) 不可行时输出冲突与放宽选项（不静默放宽）
- 退出条件：输出完整或显式转人工/澄清；异常不静默成功。

## 异常/人工升级
- 输入缺失 → 返回补充清单；方法不适用 → 标注原因并升级专家；
- 合规阻断 → 停止发布并升级人工。

## 正反示例
- 正例：现金下限10% → 候选满足且标注绑定约束
- 反例（不得做）：不得绕过约束给出保证收益；不得静默放宽硬约束

## 版本/责任人
- version 1.0（FEAT-20261016-04）；责任人：PBA开发方；变更走需求修订流程。
