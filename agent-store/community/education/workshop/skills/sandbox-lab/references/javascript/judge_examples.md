# JavaScript 判题脚本示例

> JavaScript 是解释型语言，用 `node` 直接运行，无需编译。

## 1. node 运行 + 匹配输出
```sh
node /workspace/main.js | grep -q "2 4 6" && echo PASS || (echo FAIL; exit 1)
```

## 2. node 运行 + 精确比对
```sh
expected="sum: 15"
actual=$(node /workspace/main.js)
[ "$actual" = "$expected" ] && echo PASS || (echo FAIL; exit 1)
```

## 3. 仅检查能否运行（退出码）
```sh
node /workspace/main.js && echo PASS || (echo FAIL; exit 1)
```

## 4. 检查源文件是否存在
```sh
test -f /workspace/main.js && echo PASS || (echo FAIL; exit 1)
```