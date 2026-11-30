---
name: liquidity-alert-triage
description: 流动性预警分级、根因、负责人建议、期限与处置建议。
version: '1.0'
owner: PBA开发方
metadata:
  skill_id: S10
  agent: SA06
requires:
  tools:
    - alert_triage
    - run_liquidity
  engines:
    - name: liquidity
      version: liquidity-2
---

# liquidity-alert-triage（S10）

## 适用/不适用场景
- 适用：流动性预警分级、根因、负责人建议、期限与处置建议。
- 不适用：超出本 Skill 输入合同或需要人工法定流程的场景（见"典型不得做"）。

## 必需输入及缺失处理
- 输入：缺口月数据、预警状态机当前状态、责任人信息
- 缺失处理：显式标记缺失并要求补充；缺失不是0，不以默认值伪装完整。

## 输出
- 严重度分级、根因分析、建议负责人、处置选项、状态迁移请求

## 允许工具和权限
- alert_triage（告警分级/根因/处置）, run_liquidity（确定性引擎 liquidity-2）
- 只读优先；无写权限；Skill 文本不授予超出认证主体的权限。

## 随附文件
- `assets/reference-alerts.json`：reference 模式固定参考告警（`alert-ref-001` liquidity_gap/high/open）。

## 证据要求
- 输出引用引擎版本/参数/种子与来源事件；数值可追溯到输入。

## 步骤和退出条件
1) 按缺口金额/时点分级 2) 定位根因事件 3) 建议处置路径 4) 走状态机迁移（非法跳跃拒绝）
- 退出条件：输出完整或显式转人工/澄清；异常不静默成功。

## 异常/人工升级
- 输入缺失 → 返回补充清单；方法不适用 → 标注原因并升级专家；
- 合规阻断 → 停止发布并升级人工。

## 正反示例
- 正例：第2月缺口40 → open→acknowledged
- 反例（不得做）：不得未核实即关闭风险；无理由/无责任人不得变更状态

## 版本/责任人
- version 1.0（FEAT-20261016-04）；责任人：PBA开发方；变更走需求修订流程。
