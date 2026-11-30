# Java 判题脚本示例

> **编译型语言**：判题必须「先 `javac` 编译、再 `java` 运行」，编译失败也判 FAIL。
> 主类约定为 `Main`（源文件 `Main.java`，类名 `Main`）。

## 1. 编译 + 运行 + 匹配输出
```sh
javac /workspace/Main.java -d /tmp && java -cp /tmp Main | grep -q "false" && echo PASS || (echo FAIL; exit 1)
```

## 2. 编译 + 精确比对
```sh
javac /workspace/Main.java -d /tmp || { echo FAIL; exit 1; }
expected="90"
actual=$(java -cp /tmp Main)
[ "$actual" = "$expected" ] && echo PASS || (echo FAIL; exit 1)
```

## 3. 仅检查是否编译通过
```sh
javac /workspace/Main.java -d /tmp && echo PASS || (echo FAIL; exit 1)
```

## 4. 检查源文件是否存在
```sh
test -f /workspace/Main.java && echo PASS || (echo FAIL; exit 1)
```