# 示例实训指导（SQL · 多表连接）

## 第 1 步：初始化数据库

创建两张表并插入示例数据（保存为 `init.sql`）。

```sql
CREATE TABLE students (id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER);
CREATE TABLE classes (id INTEGER PRIMARY KEY, name TEXT);
INSERT INTO students VALUES (1, '张三', 1), (2, '李四', 1), (3, '王五', 2);
INSERT INTO classes VALUES (1, '一班'), (2, '二班');
```

```sh
sqlite3 /workspace/school.db < /workspace/init.sql
```

**验证点**：无报错，两张表建好、数据插入成功。

## 第 2 步：查询一班的全部学生

把查询写入 `query.sql` 并执行。

```sql
SELECT name FROM students WHERE class_id = 1;
```

```sh
sqlite3 /workspace/school.db < /workspace/query.sql
```

**验证点**：输出「张三」「李四」。

## 第 3 步：用 JOIN 查出学生所在班级

用 `JOIN` 连接两张表，查出「学生姓名 + 班级名」。

```sql
SELECT s.name, c.name
FROM students s JOIN classes c ON s.class_id = c.id;
```

**验证点**：输出三行，分别把学生和班级对应起来。

## 完成目标

掌握 `JOIN` 多表连接查询，以及 `sqlite3` 执行 SQL 文件的流程。