# 工程变更案例

本示例用一家虚构装配车间的一项工程变更，展示知识包如何回答范围、物料、作业、质量、交付和成本问题。当前版本为`synthetic-change-lifecycle` 1.0.0，全部名称、事件、数量、时间和金额均为独立合成数据。

案例以9个业务对象和102条记录描述6台候选产品中的4台适用产品，并把19题按难度1至5逐级排列。

案例给出采购用途与原因、产品交付准备类别、质检主测量值及标准快照、实际执行偏差说明。P03安装耗时2.75小时，P04安装耗时4.5小时；补登延迟单独记录，不计入工时。直接执行成本为3400.5元。

## 业务主线

```text
工程变更
  -> 变更条目
  -> 产品范围
  -> 产品变更用料
  -> 采购订单
  -> 物料批次
  -> 物料流水
  -> 作业任务
  -> 质量记录
  -> 产品交付与成本复盘
```

当前对象模型将物料名称记录在变更条目中，将供货资格记录在采购订单中，将工位费率、计划版本及计划/实际时段记录在作业任务中。采购与实收、批次与状态变化、任务完成与质量通过、质量通过与实际交付仍然分开。

## 阅读顺序

1. 阅读[业务说明指南](docs/工程变更案例业务说明指南.md)，理解变更原因、9个对象、动态过程和最终复盘。
2. 打开[知识包索引](assets/synthetic-change-lifecycle/index.md)，了解对象、操作、规则、指标和查询入口。
3. 按[问题集](assets/engineering-change-case-question-set.json)数组顺序体验（第1至19题简称`NQ01`至`NQ19`）；每题新建独立会话，只发送`question`，答题后对照`groundTruth`。难度和前置概念见[业务说明指南](docs/工程变更案例业务说明指南.md)。
4. 需要部署时阅读[部署与使用指南](docs/示例项目部署与使用指南.md)。
5. 查看[测试报告](docs/工程变更案例测试报告.md)，了解1.0.0知识包的验证范围、方法和结论。

## 文件导航

| 文件或目录 | 用途 |
| --- | --- |
| [知识包目录](assets/synthetic-change-lifecycle/) | 9个对象、5个操作、4条规则、5个指标和只读查询脚本 |
| [对象数据映射](assets/synthetic-change-lifecycle/mappings/object-data-mappings.json) | 9个对象、118个字段，以及旧物料和新物料编码的标准值域绑定 |
| [离线合成CSV](assets/synthetic-change-lifecycle/scripts/offline-fixtures/) | 9张表、102条记录 |
| [问题集](assets/engineering-change-case-question-set.json) | 19组`question`/`groundTruth`问答对；梯度说明在业务指南中 |

## 本地试读

在本目录运行：

```bash
python3 assets/synthetic-change-lifecycle/scripts/dataset_reader.py \
  --cutoff '2026-09-22 12:00' \
  --table purchase_order \
  --filter 'purchase_id=PO04'
```

返回的订单记录表示当时已知的采购计划；实际收货仍须查询`material_event`中的`receipt`。案例时间统一为UTC，数量单位为件，金额单位为元。

知识包、离线合成数据和问题集已经按同一业务口径组织。测试报告记录确定性验证范围；模型回答还受目标Consumer版本、模型配置和运行参数影响，部署后应按问题集逐题执行集成验收。

## 使用边界

为使示例知识包在未配置Provider时导入即可执行，包内提供完全合成的CSV夹具，由受控的`dataset_reader.py`只读访问。这是本地演示兼容路径，不是生产业务数据源，也不作为静态答案文件使用。标准业务接入应保留Object Mapping，由工作空间管理连接和凭据并通过`business_data_search`查询。

问题集和参考答案位于知识包之外。所有时点问题都必须按题设`cutoff`重新取证；`null`、失败查询、缺失来源和未完成分页不能解释为零或业务事实。
