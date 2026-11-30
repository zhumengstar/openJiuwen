---
name: alternative-asset-data-quality
description: 识别陈旧NAV、缺失现金流、权利/条款不完整等数据质量问题。
version: '1.0'
owner: PBA开发方
metadata:
  skill_id: S07
  agent: SA05
requires:
  tools:
    - run_valuation
  engines:
    - name: valuation
      version: valuation-2
---

# alternative-asset-data-quality（S07）

## 适用/不适用场景
- 适用：识别陈旧NAV、缺失现金流、权利/条款不完整等数据质量问题。
- 不适用：超出本 Skill 输入合同或需要人工法定流程的场景（见"典型不得做"）。

## 必需输入及缺失处理
- 输入：资产NAV日期、财报、现金流、条款文件
- 缺失处理：显式标记缺失并要求补充；缺失不是0，不以默认值伪装完整。

## 输出
- 质量flags（nav_stale/cashflow_missing/…）、数据完整度、需补充清单

## 允许工具和权限
- run_valuation（确定性引擎 valuation-2，质量检查先行）
- 只读优先；无写权限；Skill 文本不授予超出认证主体的权限。

## 证据要求
- 输出引用引擎版本/参数/种子与来源事件；数值可追溯到输入。

## 步骤和退出条件
1) 调用 run_valuation（质量检查先行） 2) 输出flags 3) 按缺失项给补充要求
- 退出条件：输出完整或显式转人工/澄清；异常不静默成功。

## 异常/人工升级
- 输入缺失 → 返回补充清单；方法不适用 → 标注原因并升级专家；
- 合规阻断 → 停止发布并升级人工。

## 正反示例
- 正例：NAV超90天 → flag nav_stale
- 反例（不得做）：不得把缺失当零；缺输入时方法标记不适用而非默认值伪装

## 版本/责任人
- version 1.0（FEAT-20261016-04）；责任人：PBA开发方；变更走需求修订流程。
