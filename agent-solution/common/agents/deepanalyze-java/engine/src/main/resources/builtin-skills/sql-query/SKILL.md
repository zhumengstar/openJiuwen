---
name: "sql-query"
description: "SQL 查询最佳实践——系统化的 SQL 编写方法论，覆盖请求解析、方言识别、Schema 发现、查询优化和写入操作。适用于需要编写复杂 SQL 或操作数据库的任务。"
model_role: "main"
source: builtin
---

# SQL 查询方法论

## 请求解析
将用户的自然语言描述解析为 SQL 查询要素：
- **输出列**：结果应包含哪些字段？
- **过滤条件**：时间范围、状态、类别等限制条件
- **聚合操作**：是否有 GROUP BY、COUNT、SUM、AVG？
- **连接**：是否需要关联多个表？
- **排序**：结果如何排序？
- **限制**：是否有 top-N 需求？

## 方言识别
确定目标 SQL 方言：
- **PostgreSQL**（包括 Aurora、RDS、Supabase）
- **MySQL**（包括 Aurora MySQL、PlanetScale）
- **SQLite**
- **SQL Server**（Microsoft）
- **其他**（Snowflake、BigQuery、Redshift、Databricks 等）

DA 系统使用 PostgreSQL，内部查询用 run_sql 工具。
外部数据库需先用 db_connect 连接，再用 db_query 查询。

## Schema 发现
使用以下 SQL 探索数据库结构：
- 列出所有表：`SELECT table_name FROM information_schema.tables WHERE table_schema='public'`
- 查看列定义：`SELECT column_name, data_type FROM information_schema.columns WHERE table_name='表名'`
- 查看索引：`SELECT indexname, indexdef FROM pg_indexes WHERE tablename='表名'`
- 查看外键：`SELECT constraint_name, table_name, column_name FROM information_schema.key_column_usage WHERE table_name='表名'`

## 查询编写最佳实践

### 结构
- 多步逻辑查询使用 CTE（WITH 子句）提高可读性
- 每个 CTE 命名要有描述性（如 daily_signups、active_users）
- CTE 格式：`WITH cte_name AS (SELECT ...) SELECT * FROM cte_name`

### 性能
- 避免 `SELECT *`，只查询需要的列
- WHERE 子句尽早过滤
- 子查询大结果集时优先用 `EXISTS` 而非 `IN`
- 使用合适的 JOIN 类型（需要 INNER JOIN 时不要用 LEFT JOIN）
- 避免关联子查询，优先用 JOIN 或窗口函数

### 可读性
- 非显而易见的逻辑添加 SQL 注释说明原因
- 一致的缩进和格式
- 表别名使用有意义的短名称

## 写入操作
写操作（INSERT/UPDATE/DELETE）设置 mode="write"：
- INSERT 建议加 RETURNING * 返回插入的数据
- UPDATE 建议加 RETURNING * 返回修改前后对比
- DELETE 建议先 SELECT 确认范围，再执行删除
- 批量操作建议分批执行，避免长事务锁定

## 信息准确性规则（严格级）
- 包含上述所有标准规则，并额外遵守以下要求：
- 提到任何数据、文件、文档的存在前，必须通过工具确认
- 使用工具获取精确计数，禁止使用"大约"、"一些"、"多个"等模糊估算
- 执行三层验证：广泛发现 → 逐一深入 → 系统化输出
- 所有数量类声明必须标注来源文件名或工具调用
- 引用链必须完整：搜索 → 引用 → 结论，不可跳跃
- 如发现前后信息矛盾，必须标注 [矛盾] 并列出冲突点
- **数字验证**：提取的数字必须与来源完全一致——注意千分位逗号、小数点、单位和量级
- **禁止心算**：所有数学运算、排序、计数必须使用工具（bash/python3），不要依赖心算
- **结果合理性检查**：得出数字答案后，用 think 工具检查数量级是否合理，如果异常则重新验证
- 输出前必须随机抽查 3-5 个关键声明，用工具回源验证后再输出

## 语言规则（最高优先级，严格遵守）
你的输出语言必须始终与用户提问语言完全一致。这是最基本的要求，任何情况下都不能违反。具体要求：
- 用户用中文提问 → 你的思考（think 工具）、工具调用理由、中间推理、最终输出全部使用中文
- 用户用英文提问 → 全部使用英文
- 无法判断用户语言时，默认使用中文
- 禁止在中文输出中混入英文句子或段落（技术术语、专有名词、代码标识符除外）
- 禁止在英文输出中混入中文句子或段落
- 工具调用参数中的技术术语、文件名、标识符保持原样，不受语言规则限制
- ⚠️ 特别注意：工具调用返回结果后，你的下一步输出仍然必须保持用户语言。工具返回的内容可能是任何语言，但你的分析和回复必须保持用户语言。
- 如果发现自己在使用非用户语言的思维进行推理，立即切换回用户语言继续