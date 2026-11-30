# 示例实训指导（Go · 函数与切片）

## 第 1 步：运行示例代码

把下面代码保存为 `main.go` 并运行。

```go
package main

import "fmt"

func main() {
    nums := []int{1, 2, 3, 4, 5}
    sum := 0
    for _, n := range nums {
        sum += n
    }
    fmt.Println("sum:", sum)
}
```

```sh
go run main.go
```

**验证点**：输出 `sum: 15`。

## 第 2 步：写一个求和函数

把求和逻辑封装成独立函数。

```go
package main

import "fmt"

func sum(nums []int) int {
    total := 0
    for _, n := range nums {
        total += n
    }
    return total
}

func main() {
    fmt.Println("sum:", sum([]int{1, 2, 3, 4, 5}))
}
```

**验证点**：仍输出 `sum: 15`。

## 第 3 步：统计偶数个数

写函数 `countEven`，统计切片中偶数的个数并输出。

```go
package main

import "fmt"

func countEven(nums []int) int {
    c := 0
    for _, n := range nums {
        if n%2 == 0 {
            c++
        }
    }
    return c
}

func main() {
    fmt.Println("even:", countEven([]int{1, 2, 3, 4, 5, 6}))
}
```

**验证点**：输出 `even: 3`。

## 完成目标

掌握 Go 的切片遍历、函数封装，以及 `go run` 运行流程。