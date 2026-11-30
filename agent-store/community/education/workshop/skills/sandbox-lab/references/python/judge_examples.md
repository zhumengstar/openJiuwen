# Python 判题脚本示例

> 解释型语言，`python3` 直接运行。判题脚本对应指导文档中"第 N 步"的验证点。
> 约定：退出码 0 / 输出含 PASS 视为通过，否则 FAIL。

## 1. 检查文件是否存在（对应第 1 步）
```sh
test -f /workspace/main.py && echo PASS || (echo FAIL; exit 1)
```

## 2. 运行并匹配关键字（对应第 2 步，输出 9）
```sh
python3 /workspace/main.py | grep -q "9" && echo PASS || (echo FAIL; exit 1)
```

## 3. 精确比对完整输出（对应第 3 步，输出 55）
```sh
expected="55"
actual=$(python3 /workspace/main.py)
[ "$actual" = "$expected" ] && echo PASS || (echo FAIL; echo "期望: $expected"; echo "实际: $actual"; exit 1)
```

## 4. 仅看是否运行成功（退出码 0）
```sh
python3 /workspace/main.py && echo PASS || (echo FAIL; exit 1)
```

## 5. 用 pytest / unittest（可选）
```sh
python3 -m pytest /workspace/test_main.py -q && echo PASS || (echo FAIL; exit 1)
```