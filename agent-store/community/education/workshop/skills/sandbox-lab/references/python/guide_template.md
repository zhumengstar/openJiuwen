# 示例实训指导（Python · 函数）

> 格式范例：把主题/知识点替换成实际内容，但保持"分步 + 代码块 + 验证点 + 完成目标"结构。

## 第 1 步：运行示例函数

把下面代码保存为 `main.py` 并运行。

```python
def greet(name):
    return f"Hello, {name}!"

print(greet("同学"))
```

```sh
python3 main.py
```

**验证点**：输出 `Hello, 同学!`。

## 第 2 步：写带默认参数的函数

写一个 `power` 函数，支持默认指数为 2，并输出 3 的平方。

```python
def power(base, exp=2):
    return base ** exp

print(power(3))
```

**验证点**：输出 `9`。

## 第 3 步：完成求和函数

写函数 `sum_range(a, b)`，返回 `a` 到 `b`（含）的整数和，并输出 `sum_range(1, 10)` 的结果。

```python
def sum_range(a, b):
    return sum(range(a, b + 1))

print(sum_range(1, 10))
```

**验证点**：输出 `55`。

## 完成目标

掌握 Python 函数定义、参数（含默认参数）与返回值。