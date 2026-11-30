# 离线合成夹具

本目录包含9张UTF-8 CSV，共102条完全合成记录：

当前1.0.0共118个映射字段，包含采购用途和原因、交付准备类别、质检主测量值及标准快照、执行偏差说明。部分现场事实与登记时间不同，查询须保留各自的可见性边界。

| 文件 | 对象 | 记录数 |
| --- | --- | ---: |
| `change_order.csv` | 工程变更 | 1 |
| `design_line.csv` | 变更条目 | 3 |
| `product.csv` | 产品 | 6 |
| `product_material.csv` | 产品变更用料 | 13 |
| `purchase_order.csv` | 采购订单 | 7 |
| `material_lot.csv` | 物料批次 | 8 |
| `material_event.csv` | 物料流水 | 44 |
| `task.csv` | 作业任务 | 14 |
| `quality_event.csv` | 质量记录 | 6 |

数据、名称、编号、时间和金额均为独立构造，仅用于教学和回归验证。字段顺序以`mappings/object-data-mappings.json`为唯一契约；不要把CSV当作生产数据源或静态答案文件读取。
