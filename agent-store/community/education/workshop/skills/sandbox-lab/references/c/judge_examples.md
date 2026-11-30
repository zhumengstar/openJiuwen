# C 判题脚本示例

> **编译型语言**：判题必须「先 `gcc` 编译、再运行」，且要把编译失败也判为 FAIL。
> 判题脚本对应指导文档"第 N 步"的验证点。

## 1. 编译 + 运行 + 匹配输出
```sh
gcc /workspace/main.c -o /tmp/main && /tmp/main | grep -q "15" && echo PASS || (echo FAIL; exit 1)
```

## 2. 编译 + 精确比对输出
```sh
gcc /workspace/main.c -o /tmp/main || { echo FAIL; exit 1; }
expected="9"
actual=$(/tmp/main)
[ "$actual" = "$expected" ] && echo PASS || (echo FAIL; exit 1)
```

## 3. 仅检查是否编译通过
```sh
gcc /workspace/main.c -o /tmp/main && echo PASS || (echo FAIL; exit 1)
```

## 4. 检查源文件是否存在
```sh
test -f /workspace/main.c && echo PASS || (echo FAIL; exit 1)
```