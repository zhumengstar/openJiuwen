# 示例实训指导（JavaScript · 数组方法）

## 第 1 步：运行示例代码

把下面代码保存为 `main.js` 并运行。

```javascript
const nums = [1, 2, 3, 4, 5];
const doubled = nums.map((n) => n * 2);
console.log(doubled.join(' '));
```

```sh
node main.js
```

**验证点**：输出 `2 4 6 8 10`。

## 第 2 步：用 filter 筛选偶数

用 `filter` 保留偶数并输出。

```javascript
const nums = [1, 2, 3, 4, 5, 6];
const evens = nums.filter((n) => n % 2 === 0);
console.log(evens.join(' '));
```

**验证点**：输出 `2 4 6`。

## 第 3 步：完成求和

用 `reduce` 求数组总和并输出。

```javascript
const nums = [1, 2, 3, 4, 5];
const total = nums.reduce((acc, n) => acc + n, 0);
console.log('sum:', total);
```

**验证点**：输出 `sum: 15`。

## 完成目标

掌握 JavaScript 的 `map` / `filter` / `reduce`，以及 `node` 运行流程。