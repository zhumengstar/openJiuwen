---
name: goal-attainment-simulation
description: 调用多期路径模拟，输出目标达成概率与假设敏感性。
version: '1.0'
owner: PBA开发方
metadata:
  skill_id: S06
  agent: SA04
requires:
  tools:
    - run_goal_simulation
  engines:
    - name: saa_multiperiod
      version: saa-multiperiod-1
---

# goal-attainment-simulation（S06）

## 适用/不适用场景
- 适用：调用多期路径模拟，输出目标达成概率与假设敏感性。
- 不适用：超出本 Skill 输入合同或需要人工法定流程的场景（见"典型不得做"）。

## 必需输入及缺失处理
- 输入：CMA、权重、期限、目标金额、月度投入
- 缺失处理：显式标记缺失并要求补充；缺失不是0，不以默认值伪装完整。

## 输出
- 达成概率（模型估计）、P5/中位终值、压力损失、假设说明

## 允许工具和权限
- run_goal_simulation（确定性引擎 saa-multiperiod-1）
- 只读优先；无写权限；Skill 文本不授予超出认证主体的权限。

## 证据要求
- 输出引用引擎版本/参数/种子与来源事件；数值可追溯到输入。

## 步骤和退出条件
1) 固定种子调用 run_goal_simulation 2) 报告概率与分位 3) 显式声明静态权重假设
- 退出条件：输出完整或显式转人工/澄清；异常不静默成功。

## 异常/人工升级
- 输入缺失 → 返回补充清单；方法不适用 → 标注原因并升级专家；
- 合规阻断 → 停止发布并升级人工。

## 正反示例
- 正例：同种子同输入重放结果一致
- 反例（不得做）：不得把模拟概率当承诺；不得称动态多阶段优化

## 版本/责任人
- version 1.0（FEAT-20261016-04）；责任人：PBA开发方；变更走需求修订流程。
