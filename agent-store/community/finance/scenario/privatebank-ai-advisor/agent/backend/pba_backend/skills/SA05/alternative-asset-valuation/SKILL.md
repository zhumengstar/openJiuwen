---
name: alternative-asset-valuation
description: 适配估值方法（可比/退出倍数/DCF/二级折价）、数值计算、调和区间与分歧。
version: '1.0'
owner: PBA开发方
metadata:
  skill_id: S08
  agent: SA05
requires:
  tools:
    - run_valuation
  engines:
    - name: valuation
      version: valuation-2
---

# alternative-asset-valuation（S08）

## 适用/不适用场景
- 适用：适配估值方法（可比/退出倍数/DCF/二级折价）、数值计算、调和区间与分歧。
- 不适用：超出本 Skill 输入合同或需要人工法定流程的场景（见"典型不得做"）。

## 必需输入及缺失处理
- 输入：质量结果、账面值、可比数据、现金流、折现率、折价数据
- 缺失处理：显式标记缺失并要求补充；缺失不是0，不以默认值伪装完整。

## 输出
- 各方法明细（含不适用原因）、加权中心、区间及驱动因素、专家升级标志

## 允许工具和权限
- run_valuation（确定性引擎 valuation-2）
- 只读优先；无写权限；Skill 文本不授予超出认证主体的权限。

## 随附文件
- `scripts/valuation.py`：估值引擎实现（valuation-2），宿主 `pba_backend.engines.valuation` 由此加载；
  `alternative-asset-data-quality` 复用同一实现。

## 证据要求
- 输出引用引擎版本/参数/种子与来源事件；数值可追溯到输入。

## 步骤和退出条件
1) 按质量结果判定方法适用性 2) 各方法独立计算 3) 权重归一调和 4) 区间由分歧+输入范围驱动 5) 分歧>50%升级专家
- 退出条件：输出完整或显式转人工/澄清；异常不静默成功。

## 异常/人工升级
- 输入缺失 → 返回补充清单；方法不适用 → 标注原因并升级专家；
- 合规阻断 → 停止发布并升级人工。

## 正反示例
- 正例：两法800/1400分歧55% → 区间覆盖分歧+升级专家
- 反例（不得做）：不得账面乘固定因子冒充不确定性估值；外部引用值不得冒充独立重算

## 版本/责任人
- version 1.0（FEAT-20261016-04）；责任人：PBA开发方；变更走需求修订流程。
