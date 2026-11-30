# Go 判题脚本示例

> Go 是编译型语言，判题可用 `go run`（编译+运行一步）或先 `go build` 再运行。

## 1. go run + 匹配输出
```sh
go run /workspace/main.go | grep -q "even: 3" && echo PASS || (echo FAIL; exit 1)
```

## 2. go build + 运行 + 精确比对
```sh
go build -o /tmp/main /workspace/main.go || { echo FAIL; exit 1; }
expected="even: 3"
actual=$(/tmp/main)
[ "$actual" = "$expected" ] && echo PASS || (echo FAIL; exit 1)
```

## 3. 仅检查能否编译通过
```sh
go build -o /tmp/main /workspace/main.go && echo PASS || (echo FAIL; exit 1)
```

## 4. 检查源文件是否存在
```sh
test -f /workspace/main.go && echo PASS || (echo FAIL; exit 1)
```