---
name: portfolio-holdings-lookthrough
description: 生成可追溯底层敞口、重复敞口与集中度。用于持仓穿透分析。
version: '1.0'
owner: PBA开发方
metadata:
  skill_id: S03
  agent: SA02
requires:
  tools:
    - run_lookthrough
    - holdings_summary
  engines:
    - name: lookthrough
      version: lookthrough-1
---

# portfolio-holdings-lookthrough（S03）

## 适用/不适用场景
- 适用：生成可追溯底层敞口、重复敞口与集中度。用于持仓穿透分析。
- 不适用：超出本 Skill 输入合同或需要人工法定流程的场景（见"典型不得做"）。

## 必需输入及缺失处理
- 输入：Holding 列表（含底层关系）、underlying_map
- 缺失处理：显式标记缺失并要求补充；缺失不是0，不以默认值伪装完整。

## 输出
- 穿透后敞口、重复敞口、资产类别集中度、未知敞口金额、循环/截断标志

## 允许工具和权限
- run_lookthrough（确定性引擎 lookthrough-1）, holdings_summary（只读持仓摘要）
- 只读优先；无写权限；Skill 文本不授予超出认证主体的权限。

## 随附文件
- `scripts/lookthrough.py`：穿透引擎实现（lookthrough-1），宿主 `pba_backend.engines.lookthrough` 由此加载。
- `assets/reference-holdings.json`：reference 模式固定参考持仓（7 行，客户 A/B 组合）。

## 证据要求
- 输出引用引擎版本/参数/种子与来源事件；数值可追溯到输入。

## 步骤和退出条件
1) 调用 lookthrough 引擎 2) 汇总集中度 3) 标记未知敞口 4) 输出质量警示
- 退出条件：输出完整或显式转人工/澄清；异常不静默成功。

## 异常/人工升级
- 输入缺失 → 返回补充清单；方法不适用 → 标注原因并升级专家；
- 合规阻断 → 停止发布并升级人工。

## 正反示例
- 正例：嵌套基金两路径达同一底层 → 标记重复敞口
- 反例（不得做）：不得将未知底层资产视为零风险；不得无上限穿透（循环保护）

## 版本/责任人
- version 1.0（FEAT-20261016-04）；责任人：PBA开发方；变更走需求修订流程。
