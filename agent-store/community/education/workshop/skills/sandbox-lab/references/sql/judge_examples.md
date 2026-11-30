# SQL 判题脚本示例

> SQL 是解释执行：用 `sqlite3` 执行学生写的 `query.sql`。
> 注意：判题前需**先初始化数据库**（`init.sql` 建表+插数据），否则查询无结果。数据库约定为 `/workspace/school.db`。

## 1. 执行查询 + 匹配关键字（对应第 2 步）
```sh
sqlite3 /workspace/school.db < /workspace/init.sql
sqlite3 /workspace/school.db < /workspace/query.sql | grep -q "张三" && echo PASS || (echo FAIL; exit 1)
```

## 2. 执行查询 + 精确比对（对应第 3 步）
```sh
sqlite3 /workspace/school.db < /workspace/init.sql
expected="张三|一班 李四|一班 王五|二班"
actual=$(sqlite3 /workspace/school.db < /workspace/query.sql | tr '\n' ' ')
[ "$actual" = "$expected" ] && echo PASS || (echo FAIL; exit 1)
```

## 3. 仅检查查询能成功执行
```sh
sqlite3 /workspace/school.db < /workspace/init.sql
sqlite3 /workspace/school.db < /workspace/query.sql && echo PASS || (echo FAIL; exit 1)
```

## 4. 检查 SQL 文件是否存在
```sh
test -f /workspace/query.sql && echo PASS || (echo FAIL; exit 1)
```