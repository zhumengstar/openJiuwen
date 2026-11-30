# 示例实训指导（C · 数组与指针）

## 第 1 步：运行示例代码

保存为 `main.c`，编译并运行。

```c
#include <stdio.h>
int main() {
    int arr[5] = {1, 2, 3, 4, 5};
    for (int i = 0; i < 5; i++) {
        printf("%d ", arr[i]);
    }
    printf("\n");
    return 0;
}
```

```sh
gcc main.c -o main && ./main
```

**验证点**：输出 `1 2 3 4 5`（每数后跟一个空格）。

## 第 2 步：用指针求和

写函数 `sum`，接受指针和长度，返回数组元素和。

```c
#include <stdio.h>
int sum(int *arr, int n) {
    int s = 0;
    for (int i = 0; i < n; i++) s += arr[i];
    return s;
}
int main() {
    int arr[5] = {1, 2, 3, 4, 5};
    printf("%d\n", sum(arr, 5));
    return 0;
}
```

**验证点**：输出 `15`。

## 第 3 步：求最大值

写函数 `max_of`，用指针返回数组最大值。

```c
#include <stdio.h>
int max_of(int *arr, int n) {
    int m = arr[0];
    for (int i = 1; i < n; i++) if (arr[i] > m) m = arr[i];
    return m;
}
int main() {
    int arr[5] = {3, 7, 2, 9, 5};
    printf("%d\n", max_of(arr, 5));
    return 0;
}
```

**验证点**：输出 `9`。

## 完成目标

掌握 C 的数组、指针传参与 `gcc` 编译运行流程。