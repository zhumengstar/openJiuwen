---
name: liquidity-cashflow-stress
description: 12个月现金流时间轴、压力与缺口计算。
version: '1.0'
owner: PBA开发方
metadata:
  skill_id: S09
  agent: SA06
requires:
  tools:
    - run_liquidity
  engines:
    - name: liquidity
      version: liquidity-2
---

# liquidity-cashflow-stress（S09）

## 适用/不适用场景
- 适用：12个月现金流时间轴、压力与缺口计算。
- 不适用：超出本 Skill 输入合同或需要人工法定流程的场景（见"典型不得做"）。

## 必需输入及缺失处理
- 输入：期初现金、现金流事件（confirmed/probable）、可变现资产
- 缺失处理：显式标记缺失并要求补充；缺失不是0，不以默认值伪装完整。

## 输出
- 月度余额（confirmed/probable分列）、缺口月定位、cashflow_12m 与 asset_haircut 覆盖率

## 允许工具和权限
- run_liquidity（确定性引擎 liquidity-2）
- 只读优先；无写权限；Skill 文本不授予超出认证主体的权限。

## 随附文件
- `scripts/liquidity.py`：现金流压力引擎实现（liquidity-2），宿主 `pba_backend.engines.liquidity` 由此加载。

## 证据要求
- 输出引用引擎版本/参数/种子与来源事件；数值可追溯到输入。

## 步骤和退出条件
1) 组装 LiquidityRequest 2) 调用 run_liquidity 3) 分口径报告覆盖率 4) 缺口月给行动建议
- 退出条件：输出完整或显式转人工/澄清；异常不静默成功。

## 异常/人工升级
- 输入缺失 → 返回补充清单；方法不适用 → 标注原因并升级专家；
- 合规阻断 → 停止发布并升级人工。

## 正反示例
- 正例：100−80−60 → 第2月缺口40（E01断言）
- 反例（不得做）：不得把可变现折扣率等同现金流覆盖率；分母0时输出不适用而非0

## 版本/责任人
- version 1.0（FEAT-20261016-04）；责任人：PBA开发方；变更走需求修订流程。
